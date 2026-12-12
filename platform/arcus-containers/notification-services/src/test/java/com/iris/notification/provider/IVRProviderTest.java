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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.MockitoJUnitRunner;

import com.codahale.metrics.Counter;
import com.google.inject.Guice;
import com.google.inject.name.Names;
import com.iris.core.dao.PersonDAO;
import com.iris.core.dao.PlaceDAO;
import com.iris.messages.model.Person;
import com.iris.messages.model.Place;
import com.iris.metrics.IrisMetrics;
import com.iris.notification.NotificationService;
import com.iris.notification.dispatch.DispatchException;
import com.iris.notification.dispatch.DispatchUnsupportedByUserException;
import com.iris.notification.dispatch.UnconfirmedDispatchException;
import com.iris.notification.message.NotificationBuilder;
import com.iris.notification.message.NotificationMessageRenderer;
import com.iris.notification.provider.twilio.TwilioCallException;
import com.iris.notification.provider.twilio.TwilioCallOutcome;
import com.iris.notification.provider.twilio.TwilioHttpConfig;
import com.iris.notification.provider.twilio.TwilioSender;
import com.iris.notification.upstream.UpstreamNotificationResponder;
import com.iris.platform.notification.Notification;
import com.iris.platform.notification.NotificationMethod;
import com.iris.platform.notification.NotificationPriority;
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
          assertTrue(expected.isRetryable());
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

    // a refused credential or an inactive account during a Twilio incident can clear, and a missed alarm call is worse than a late one
    @Test
    public void aRejectedAlarmCallIsRetriedAndCounted() throws Exception {
       Notification alarm = notification(NotificationPriority.CRITICAL);
       long rejected = counter(IVRProvider.REJECTED_COUNTER);
       long rejectedCritical = counter(IVRProvider.REJECTED_CRITICAL_COUNTER);
       Mockito.when(twilioSender.sendIVR(alarm, person)).thenThrow(new TwilioCallException(TwilioCallOutcome.REJECTED, "Twilio answered HTTP 401, error 20003", null));
       try {
          ivr.notifyCustomer(alarm);
          fail("expected a DispatchException");
       }
       catch (DispatchException e) {
          assertTrue("an alarm call is tried again", e.isRetryable());
       }
       assertEquals(rejected + 1, counter(IVRProvider.REJECTED_COUNTER));
       assertEquals(rejectedCritical + 1, counter(IVRProvider.REJECTED_CRITICAL_COUNTER));
    }

    @Test
    public void aRejectedOrdinaryCallIsNotRetried() throws Exception {
       Notification call = notification(NotificationPriority.HIGH);
       long rejected = counter(IVRProvider.REJECTED_COUNTER);
       long rejectedCritical = counter(IVRProvider.REJECTED_CRITICAL_COUNTER);
       Mockito.when(twilioSender.sendIVR(call, person)).thenThrow(new TwilioCallException(TwilioCallOutcome.REJECTED, "Twilio answered HTTP 401, error 20003", null));
       try {
          ivr.notifyCustomer(call);
          fail("expected a DispatchException");
       }
       catch (DispatchException e) {
          assertFalse("the priority strategy falls back to the next channel instead", e.isRetryable());
       }
       assertEquals(rejected + 1, counter(IVRProvider.REJECTED_COUNTER));
       assertEquals(rejectedCritical, counter(IVRProvider.REJECTED_CRITICAL_COUNTER));
    }

    // one person's number that Twilio can't reach for now can clear, so an alarm call is tried again
    @Test
    public void anUnreachableNumberIsRetriedForAnAlarmCall() throws Exception {
       Notification alarm = notification(NotificationPriority.CRITICAL);
       long rejected = counter(IVRProvider.REJECTED_COUNTER);
       long rejectedCritical = counter(IVRProvider.REJECTED_CRITICAL_COUNTER);
       Mockito.when(twilioSender.sendIVR(alarm, person)).thenThrow(new TwilioCallException(TwilioCallOutcome.NUMBER_UNREACHABLE, "Twilio answered HTTP 400, error 21214", null));
       try {
          ivr.notifyCustomer(alarm);
          fail("expected a DispatchException");
       }
       catch (DispatchException e) {
          assertTrue("an alarm call is tried again", e.isRetryable());
       }
       assertEquals(rejected + 1, counter(IVRProvider.REJECTED_COUNTER));
       assertEquals(rejectedCritical + 1, counter(IVRProvider.REJECTED_CRITICAL_COUNTER));
    }

    // any other call ends as for a rejected number: the method strategy audits it as ERROR, the priority strategy
    // falls back, and it is not counted as a refusal that needs the Twilio account checked
    @Test
    public void anUnreachableNumberEndsAnOrdinaryCallAsARejectedNumber() throws Exception {
       for (NotificationPriority priority : new NotificationPriority[] { NotificationPriority.HIGH, null }) {
          Notification call = notification(priority);
          long rejected = counter(IVRProvider.REJECTED_COUNTER);
          Mockito.when(twilioSender.sendIVR(call, person)).thenThrow(new TwilioCallException(TwilioCallOutcome.NUMBER_UNREACHABLE, "Twilio answered HTTP 400, error 21216", null));
          try {
             ivr.notifyCustomer(call);
             fail("expected a DispatchUnsupportedByUserException for " + priority);
          }
          catch (DispatchUnsupportedByUserException expected) {
          }
          assertEquals(String.valueOf(priority), rejected, counter(IVRProvider.REJECTED_COUNTER));
       }
    }

    // a bad caller ID, callback URL or application SID is sent with every call, so retrying cannot help even an alarm
    @Test
    public void aMisconfiguredAlarmCallIsNotRetried() throws Exception {
       Notification alarm = notification(NotificationPriority.CRITICAL);
       Mockito.when(twilioSender.sendIVR(alarm, person)).thenThrow(new TwilioCallException(TwilioCallOutcome.MISCONFIGURED, "Twilio answered HTTP 400, error 21212", null));
       try {
          ivr.notifyCustomer(alarm);
          fail("expected a DispatchException");
       }
       catch (DispatchException e) {
          assertFalse(e.isRetryable());
       }
    }

    private Notification notification(NotificationPriority priority) {
       Notification n = new NotificationBuilder()
          .withPersonId(notification.getPersonId())
          .withPlaceId(notification.getPlaceId())
          .withMethod(NotificationMethod.IVR)
          .withPriority(priority)
          .build();
       return n;
    }

    // Twilio may have a call that is not an alarm call, so it is recorded as an error and not placed again,
    // but the priority strategy can still move on to push and email
    @Test
    public void anAmbiguousOrdinaryCallIsNotRetriedButFallsBack() throws Exception {
       Notification call = notification(NotificationPriority.HIGH);
       long before = counter(IVRProvider.AMBIGUOUS_COUNTER);
       long critical = counter(IVRProvider.AMBIGUOUS_CRITICAL_COUNTER);
       Mockito.when(twilioSender.sendIVR(call, person)).thenThrow(new TwilioCallException(TwilioCallOutcome.AMBIGUOUS, "Read timed out", null, SENT_AT, FAILED_AT));

       try {
          ivr.notifyCustomer(call);
          fail("expected a DispatchException so the priority strategy falls back");
       }
       catch (DispatchException e) {
          assertFalse("the phone is not tried again", e.isRetryable());
          assertTrue("and it is not a call that failed", e.isPossiblyDelivered());
       }

       Mockito.verify(responder).handleError(Mockito.eq(call), Mockito.eq(false), Mockito.anyString());
       Mockito.verify(responder, Mockito.never()).handleHandOff(call);
       Mockito.verify(twilioSender, Mockito.never()).findCall(Mockito.any(), Mockito.any(), Mockito.any());
       assertEquals(before + 1, counter(IVRProvider.AMBIGUOUS_COUNTER));
       assertEquals(critical, counter(IVRProvider.AMBIGUOUS_CRITICAL_COUNTER));
    }

    // for an alarm a missed call is worse than a second one, so it is looked for in Twilio's call log before it is placed again
    @Test
    public void anAmbiguousAlarmCallIsCheckedBeforeItIsPlacedAgain() throws Exception {
       Notification alarm = notification(NotificationPriority.CRITICAL);
       long ambiguous = counter(IVRProvider.AMBIGUOUS_COUNTER);
       long ambiguousCritical = counter(IVRProvider.AMBIGUOUS_CRITICAL_COUNTER);

       UnconfirmedDispatchException e = unconfirmed(alarm);

       assertTrue(e.isRetryable());
       assertEquals(Duration.ofMillis(TwilioHttpConfig.DEFAULT_VERIFY_DELAY_MS), e.getCheckDelay());
       assertEquals(ambiguous + 1, counter(IVRProvider.AMBIGUOUS_COUNTER));
       assertEquals(ambiguousCritical + 1, counter(IVRProvider.AMBIGUOUS_CRITICAL_COUNTER));
       // nothing is looked up or recorded until the retry processor asks
       Mockito.verify(twilioSender, Mockito.never()).findCall(Mockito.any(), Mockito.any(), Mockito.any());
       Mockito.verify(responder, Mockito.never()).handleError(Mockito.any(), Mockito.anyBoolean(), Mockito.anyString());
    }

    @Test
    public void anAlarmCallInTheCallLogIsNotPlacedAgain() throws Exception {
       Notification alarm = notification(NotificationPriority.CRITICAL);
       long placed = counter(IVRProvider.VERIFIED_PLACED_COUNTER);
       UnconfirmedDispatchException e = unconfirmed(alarm);
       Mockito.when(twilioSender.findCall(person, SENT_AT, FAILED_AT)).thenReturn("CA00000000000000000000000000000001");

       assertTrue(e.wasDelivered());

       Mockito.verify(responder).handleHandOff(alarm);
       assertEquals(placed + 1, counter(IVRProvider.VERIFIED_PLACED_COUNTER));
    }

    @Test
    public void anAlarmCallMissingFromTheCallLogIsPlacedAgain() throws Exception {
       Notification alarm = notification(NotificationPriority.CRITICAL);
       long notPlaced = counter(IVRProvider.VERIFIED_NOT_PLACED_COUNTER);
       UnconfirmedDispatchException e = unconfirmed(alarm);
       Mockito.when(twilioSender.findCall(person, SENT_AT, FAILED_AT)).thenReturn(null);

       assertFalse(e.wasDelivered());

       Mockito.verify(responder, Mockito.never()).handleHandOff(alarm);
       assertEquals(notPlaced + 1, counter(IVRProvider.VERIFIED_NOT_PLACED_COUNTER));
    }

    @Test
    public void anAlarmCallIsPlacedAgainWhenTheCallLogCannotBeChecked() throws Exception {
       Notification alarm = notification(NotificationPriority.CRITICAL);
       long failed = counter(IVRProvider.VERIFY_FAILED_COUNTER);
       UnconfirmedDispatchException e = unconfirmed(alarm);
       Mockito.when(twilioSender.findCall(person, SENT_AT, FAILED_AT)).thenThrow(new ApiException("Service Unavailable", 20503, null, 503, 503, null, null, null));

       assertFalse(e.wasDelivered());

       assertEquals(failed + 1, counter(IVRProvider.VERIFY_FAILED_COUNTER));
    }

    // the same setting TwilioSender sizes its known calls from
    @Test
    public void theCheckWaitsAsConfigured() throws Exception {
       ivr.setTwilioConfig(Guice.createInjector(binder -> binder.bindConstant().annotatedWith(Names.named("twilio.verifyDelayMs")).to("20000"))
             .getInstance(TwilioHttpConfig.class));
       assertEquals(Duration.ofSeconds(20), unconfirmed(notification(NotificationPriority.CRITICAL)).getCheckDelay());
    }

    private static final Instant SENT_AT = Instant.parse("2026-12-11T10:00:00Z");
    private static final Instant FAILED_AT = Instant.parse("2026-12-11T10:00:15Z");

    private UnconfirmedDispatchException unconfirmed(Notification alarm) throws Exception {
       Mockito.when(twilioSender.sendIVR(alarm, person)).thenThrow(new TwilioCallException(TwilioCallOutcome.AMBIGUOUS, "Read timed out", null, SENT_AT, FAILED_AT));
       try {
          ivr.notifyCustomer(alarm);
          fail("expected an UnconfirmedDispatchException");
          return null;
       }
       catch (UnconfirmedDispatchException e) {
          return e;
       }
    }

    // ivr-callback-server cannot play a call without a place, so it is refused like a person with no number,
    // and the priority strategy moves on to the next channel
    @Test
    public void aCallWithNoPlaceIsNotPlaced() throws Exception {
       Notification noPlace = new NotificationBuilder()
          .withPersonId(notification.getPersonId())
          .withPlaceId(null)
          .withMethod(NotificationMethod.IVR)
          .withPriority(NotificationPriority.HIGH)
          .withMessageKey("care.alarm.rule-triggered")
          .build();
       try {
          ivr.notifyCustomer(noPlace);
          fail("expected a DispatchUnsupportedByUserException");
       }
       catch (DispatchUnsupportedByUserException expected) {
       }
       Mockito.verifyNoInteractions(twilioSender);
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

