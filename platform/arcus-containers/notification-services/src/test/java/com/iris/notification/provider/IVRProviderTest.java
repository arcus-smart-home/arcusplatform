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
import static org.junit.Assert.fail;

import java.util.UUID;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.MockitoJUnitRunner;

import com.codahale.metrics.Counter;
import com.iris.core.dao.PersonDAO;
import com.iris.core.dao.PlaceDAO;
import com.iris.messages.model.Person;
import com.iris.messages.model.Place;
import com.iris.metrics.IrisMetrics;
import com.iris.notification.NotificationService;
import com.iris.notification.dispatch.DispatchException;
import com.iris.notification.dispatch.DispatchUnsupportedByUserException;
import com.iris.notification.message.NotificationBuilder;
import com.iris.notification.message.NotificationMessageRenderer;
import com.iris.notification.provider.twilio.TwilioCallException;
import com.iris.notification.provider.twilio.TwilioCallOutcome;
import com.iris.notification.provider.twilio.TwilioSender;
import com.iris.notification.upstream.UpstreamNotificationResponder;
import com.iris.platform.notification.Notification;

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

       Mockito.lenient().when(personDao.findById(notification.getPersonId())).thenReturn(person);
       Mockito.lenient().when(placeDao.findById(notification.getPlaceId())).thenReturn(place);
       Mockito.lenient().when(person.getMobileNumber()).thenReturn("5555555555");
    }

    @Test
    public void shouldTriggerCall() throws Exception {
       ivr.notifyCustomer(notification);
       Mockito.verify(twilioSender).sendIVR(notification, person);
    }

    // Twilio has the call once it returns a SID, so a DispatchException here would have the
    // dispatcher ring the person again on every retry.
    @Test
    public void acceptedCallIsNotRedialledWhenTheHandoffFails() throws Exception {
       Mockito.when(twilioSender.sendIVR(notification, person)).thenReturn("CA00000000000000000000000000000001");
       Mockito.doThrow(new IllegalStateException("audit table unavailable")).when(responder).handleHandOff(notification);

       ivr.notifyCustomer(notification);

       Mockito.verify(twilioSender, Mockito.times(1)).sendIVR(notification, person);
    }

    @Test
    public void aCallThatWasNotPlacedIsRetried() throws Exception {
       Mockito.when(twilioSender.sendIVR(notification, person)).thenThrow(new TwilioCallException(TwilioCallOutcome.NOT_PLACED, "Connection refused", null));
       try {
          ivr.notifyCustomer(notification);
          fail("expected a DispatchException so the dispatcher tries again");
       }
       catch (DispatchException expected) {
       }
       Mockito.verify(responder, Mockito.never()).handleHandOff(notification);
    }

    @Test
    public void aRejectedNumberIsNotRetried() throws Exception {
       Mockito.when(twilioSender.sendIVR(notification, person)).thenThrow(new TwilioCallException(TwilioCallOutcome.NUMBER_REJECTED, "Twilio answered HTTP 400, error 21211", null));
       try {
          ivr.notifyCustomer(notification);
          fail("expected a DispatchUnsupportedByUserException");
       }
       catch (DispatchUnsupportedByUserException expected) {
       }
    }

    // Twilio may have the call, so it is recorded as an error rather than handed back to be retried
    @Test
    public void anAmbiguousCallIsNotRetried() throws Exception {
       long before = counter(IVRProvider.AMBIGUOUS_COUNTER);
       Mockito.when(twilioSender.sendIVR(notification, person)).thenThrow(new TwilioCallException(TwilioCallOutcome.AMBIGUOUS, "Read timed out", null));

       ivr.notifyCustomer(notification);

       Mockito.verify(responder).handleError(Mockito.eq(notification), Mockito.eq(false), Mockito.anyString());
       Mockito.verify(responder, Mockito.never()).handleHandOff(notification);
       assertEquals(before + 1, counter(IVRProvider.AMBIGUOUS_COUNTER));
    }

    // nothing has reached Twilio, so it is safe to try again; a RuntimeException would end it for good
    @Test
    public void aFailedLookupIsRetried() throws Exception {
       Mockito.when(personDao.findById(notification.getPersonId())).thenThrow(new IllegalStateException("Cassandra timeout"));
       try {
          ivr.notifyCustomer(notification);
          fail("expected a DispatchException so the dispatcher tries again");
       }
       catch (DispatchException expected) {
       }
       Mockito.verifyNoInteractions(twilioSender);
    }

    private static long counter(String name) {
       Counter counter = (Counter) IrisMetrics.metrics(NotificationService.SERVICE_NAME).getMetrics().get(NotificationService.SERVICE_NAME + "." + name);
       return counter == null ? 0 : counter.getCount();
    }


}

