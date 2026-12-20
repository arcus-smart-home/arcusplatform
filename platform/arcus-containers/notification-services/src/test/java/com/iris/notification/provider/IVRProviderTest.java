/*
 * Copyright 2019 Arcus Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.iris.notification.provider;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import java.util.UUID;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.MockitoJUnitRunner;

import com.iris.core.dao.PersonDAO;
import com.iris.core.dao.PlaceDAO;
import com.iris.messages.model.Person;
import com.iris.messages.model.Place;
import com.iris.notification.dispatch.CriticalPriorityDispatchStrategy;
import com.iris.notification.dispatch.DispatchException;
import com.iris.metrics.IrisMetrics;
import com.iris.notification.NotificationService;
import com.iris.notification.dispatch.DispatchUnsupportedByUserException;
import com.iris.notification.dispatch.IvrCallMetrics;
import com.iris.notification.message.NotificationBuilder;
import com.iris.notification.message.NotificationMessageRenderer;
import com.iris.notification.provider.twilio.TwilioSender;
import com.iris.notification.retry.RetryManager;
import com.iris.notification.retry.RetryProcessor;
import com.iris.notification.upstream.UpstreamNotificationResponder;
import com.iris.platform.notification.Notification;
import com.iris.platform.notification.NotificationMethod;
import com.iris.platform.notification.NotificationPriority;
import com.iris.platform.notification.audit.AuditEventState;
import com.iris.platform.notification.audit.NotificationAuditor;
import com.twilio.exception.ApiConnectionException;
import com.twilio.exception.ApiException;

@RunWith(MockitoJUnitRunner.class)
public class IVRProviderTest {

    protected Notification notification;

    @Mock
    protected PersonDAO personDao;

    @Mock
    protected Person person;

    @Mock
    protected NotificationMessageRenderer messageRenderer;

    @Mock
    protected TwilioSender twilioSender;

    @Mock
    protected UpstreamNotificationResponder responder;
    
    @Mock private PlaceDAO placeDao;   
    @Mock private Place place;

    @InjectMocks
    protected IVRProvider ivr;

    @Before
    public void initializeIVRMock() throws Exception {

       notification = new NotificationBuilder()
          .withPersonId(UUID.randomUUID())
          .withPlaceId(UUID.randomUUID())
          .build();

       Mockito.when(personDao.findById(notification.getPersonId())).thenReturn(person);
       Mockito.when(placeDao.findById(notification.getPlaceId())).thenReturn(place);
       Mockito.when(person.getMobileNumber()).thenReturn("5555555555");
    }

    @Test
    public void shouldTriggerCall() throws DispatchException, DispatchUnsupportedByUserException {
       ivr.notifyCustomer(notification);
       Mockito.verify(twilioSender).sendIVR(notification, person);
    }

    @Test
    public void shouldAskForARetryWhenThePersonLookupFails() throws Exception {
       Mockito.when(personDao.findById(notification.getPersonId())).thenThrow(new IllegalStateException("read timed out"));

       assertThrows(DispatchException.class, () -> ivr.notifyCustomer(notification));

       Mockito.verify(twilioSender, Mockito.never()).sendIVR(Mockito.any(), Mockito.any());
    }

    @Test
    public void shouldRetryAnAlarmCallWhenThePersonLookupFails() throws Exception {
       notification = new NotificationBuilder().withMethod(NotificationMethod.IVR).withPriority(NotificationPriority.CRITICAL).build();
       Mockito.when(personDao.findById(notification.getPersonId())).thenThrow(new IllegalStateException("read timed out"));
       NotificationAuditor audit = Mockito.mock(NotificationAuditor.class);
       RetryProcessor retryProcessor = Mockito.mock(RetryProcessor.class);
       NotificationProviderRegistry registry = Mockito.mock(NotificationProviderRegistry.class);
       Mockito.when(registry.getInstanceForProvider(NotificationMethod.IVR)).thenReturn(ivr);

       new CriticalPriorityDispatchStrategy(audit, retryProcessor, Mockito.mock(RetryManager.class), registry).dispatch(notification);

       Mockito.verify(retryProcessor).retry(Mockito.eq(notification), Mockito.any(DispatchException.class));
       Mockito.verify(audit, Mockito.never()).log(Mockito.any(Notification.class), Mockito.eq(AuditEventState.FAILED), Mockito.any(Exception.class));
    }

    @Test
    public void shouldCountAnAlarmCallTwilioRefuses() throws Exception {
       notification = new NotificationBuilder().withPriority(NotificationPriority.CRITICAL).build();
       Mockito.when(personDao.findById(notification.getPersonId())).thenReturn(person);
       Mockito.when(twilioSender.sendIVR(notification, person))
          .thenThrow(new RuntimeException("unknown twilio exception", new ApiException("Authenticate", 20003)));
       long errors = count(IvrCallMetrics.ERROR_COUNTER);
       long rejected = count(IvrCallMetrics.REJECTED_COUNTER);
       long rejectedCritical = count(IvrCallMetrics.REJECTED_CRITICAL_COUNTER);

       assertThrows(DispatchException.class, () -> ivr.notifyCustomer(notification));

       assertEquals(errors + 1, count(IvrCallMetrics.ERROR_COUNTER));
       assertEquals(rejected + 1, count(IvrCallMetrics.REJECTED_COUNTER));
       assertEquals(rejectedCritical + 1, count(IvrCallMetrics.REJECTED_CRITICAL_COUNTER));
    }

    @Test
    public void shouldCountAFailedCallTwilioNeverAnsweredAsAnErrorOnly() throws Exception {
       Mockito.when(twilioSender.sendIVR(notification, person))
          .thenThrow(new RuntimeException(new ApiConnectionException("connect timed out")));
       long errors = count(IvrCallMetrics.ERROR_COUNTER);
       long rejected = count(IvrCallMetrics.REJECTED_COUNTER);
       long rejectedCritical = count(IvrCallMetrics.REJECTED_CRITICAL_COUNTER);

       assertThrows(DispatchException.class, () -> ivr.notifyCustomer(notification));

       assertEquals(errors + 1, count(IvrCallMetrics.ERROR_COUNTER));
       assertEquals(rejected, count(IvrCallMetrics.REJECTED_COUNTER));
       assertEquals(rejectedCritical, count(IvrCallMetrics.REJECTED_CRITICAL_COUNTER));
    }

    private static long count(String name) {
       return IrisMetrics.metrics(NotificationService.SERVICE_NAME).counter(name).getCount();
    }


}

