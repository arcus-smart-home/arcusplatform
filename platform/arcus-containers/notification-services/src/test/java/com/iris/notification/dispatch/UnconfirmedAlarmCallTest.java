/*
 * Copyright 2026 Arcus Project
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
package com.iris.notification.dispatch;

import static org.mockito.Mockito.after;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mockito;

import com.iris.core.dao.AccountDAO;
import com.iris.core.dao.PersonDAO;
import com.iris.core.dao.PlaceDAO;
import com.iris.messages.model.Person;
import com.iris.notification.NotificationServiceConfig;
import com.iris.notification.message.NotificationBuilder;
import com.iris.notification.message.NotificationMessageRenderer;
import com.iris.notification.provider.IVRProvider;
import com.iris.notification.provider.twilio.TwilioCallException;
import com.iris.notification.provider.twilio.TwilioCallOutcome;
import com.iris.notification.provider.twilio.TwilioSender;
import com.iris.notification.retry.BackoffRetryManager;
import com.iris.notification.retry.RetryManager;
import com.iris.notification.retry.ScheduledRetryProcessor;
import com.iris.notification.upstream.UpstreamNotificationResponder;
import com.iris.platform.notification.Notification;
import com.iris.platform.notification.NotificationMethod;
import com.iris.platform.notification.NotificationPriority;
import com.iris.platform.notification.audit.NotificationAuditor;

/**
 * An alarm call Twilio may have placed goes through the real dispatcher, critical strategy, retry processor
 * and IVR provider: it is looked for in Twilio's call log, then placed again only if it is not there.
 */
public class UnconfirmedAlarmCallTest {
   private static final Instant SENT_AT = Instant.parse("2026-12-11T10:00:00Z");
   private static final Instant FAILED_AT = Instant.parse("2026-12-11T10:00:15Z");
   private static final String SID = "CA00000000000000000000000000000001";

   private final TwilioSender twilio = mock(TwilioSender.class);
   private final PersonDAO personDao = mock(PersonDAO.class);
   private final UpstreamNotificationResponder responder = mock(UpstreamNotificationResponder.class);
   private final ExecutorService executor = Executors.newCachedThreadPool();
   private final UUID personId = UUID.randomUUID();
   private final Person person = new Person();

   @Before
   public void setUp() {
      person.setId(personId);
      person.setMobileNumber("+15555550199");
      when(personDao.findById(personId)).thenReturn(person);
   }

   @After
   public void tearDown() {
      executor.shutdownNow();
   }

   private NotificationDispatcher dispatcher(RetryManager retryManager, long verifyDelayMs) {
      IVRProvider ivr = new IVRProvider(twilio, personDao, mock(PlaceDAO.class), mock(AccountDAO.class), mock(NotificationMessageRenderer.class), responder);
      ivr.setVerifyDelayMs(verifyDelayMs);
      NotificationDispatcher dispatcher = new NotificationDispatcher();
      dispatcher.retryManager = retryManager;
      dispatcher.audit = mock(NotificationAuditor.class);
      dispatcher.providerRegistry = method -> ivr;
      dispatcher.retryProcessor = new ScheduledRetryProcessor(new NotificationServiceConfig(), retryManager, dispatcher.audit, dispatcher, executor);
      dispatcher.warmup();
      return dispatcher;
   }

   private NotificationDispatcher dispatcher() {
      return dispatcher(new BackoffRetryManager(), 50);
   }

   private Notification call(NotificationPriority priority) {
      return new NotificationBuilder()
            .withMethod(NotificationMethod.IVR)
            .withPriority(priority)
            .withPersonId(personId)
            .withMessageKey("alarm.security.triggered")
            .withTimeToLive(-1)
            .build();
   }

   private static TwilioCallException readTimedOut() {
      return new TwilioCallException(TwilioCallOutcome.AMBIGUOUS, "Read timed out", null, SENT_AT, FAILED_AT);
   }

   @Test
   public void anAlarmCallMissingFromTheCallLogIsPlacedAgain() throws Exception {
      Notification alarm = call(NotificationPriority.CRITICAL);
      when(twilio.sendIVR(alarm, person)).thenThrow(readTimedOut()).thenReturn(SID);
      when(twilio.findCall(person, SENT_AT, FAILED_AT)).thenReturn(null);

      dispatcher().dispatch(alarm);

      // the check, then the retry after the normal backoff of a second
      verify(twilio, timeout(5000).times(2)).sendIVR(alarm, person);
      verify(twilio, times(1)).findCall(person, SENT_AT, FAILED_AT);
      verify(responder, timeout(5000)).handleHandOff(alarm);
   }

   @Test
   public void anAlarmCallInTheCallLogIsNotPlacedAgain() throws Exception {
      Notification alarm = call(NotificationPriority.CRITICAL);
      when(twilio.sendIVR(alarm, person)).thenThrow(readTimedOut());
      when(twilio.findCall(person, SENT_AT, FAILED_AT)).thenReturn(SID);

      dispatcher().dispatch(alarm);

      verify(responder, timeout(5000)).handleHandOff(alarm);
      // well past the second a retry would have waited
      verify(twilio, after(2000).times(1)).sendIVR(alarm, person);
   }

   @Test
   public void anAlarmCallIsPlacedAgainWhenTheCallLogCannotBeChecked() throws Exception {
      Notification alarm = call(NotificationPriority.CRITICAL);
      when(twilio.sendIVR(alarm, person)).thenThrow(readTimedOut()).thenReturn(SID);
      when(twilio.findCall(person, SENT_AT, FAILED_AT)).thenThrow(new IllegalStateException("Twilio unavailable"));

      dispatcher().dispatch(alarm);

      verify(twilio, timeout(5000).times(2)).sendIVR(alarm, person);
      verify(responder, timeout(5000)).handleHandOff(alarm);
   }

   // checking the call log is not an attempt, so an alarm call is still tried at most 11 times
   @Test
   public void theRetriesStayBounded() throws Exception {
      Notification alarm = call(NotificationPriority.CRITICAL);
      when(twilio.sendIVR(alarm, person)).thenThrow(readTimedOut());
      when(twilio.findCall(person, SENT_AT, FAILED_AT)).thenReturn(null);
      RetryManager noBackoff = new BackoffRetryManager() {
         @Override
         public int secondsBeforeRetry(Notification notification) {
            return 0;
         }
      };

      dispatcher(noBackoff, 10).dispatch(alarm);

      verify(twilio, timeout(10000).times(11)).findCall(person, SENT_AT, FAILED_AT);
      verify(twilio, after(1000).times(11)).sendIVR(alarm, person);
      verify(responder, never()).handleHandOff(alarm);
   }

   // only alarm calls are checked; for other calls a second ring is the worse outcome
   @Test
   public void anOrdinaryCallTwilioMayHavePlacedIsNotPlacedAgain() throws Exception {
      Notification call = call(NotificationPriority.HIGH);
      when(twilio.sendIVR(call, person)).thenThrow(readTimedOut());

      dispatcher().dispatch(call);

      verify(twilio, after(2000).times(1)).sendIVR(call, person);
      verify(twilio, never()).findCall(Mockito.any(), Mockito.any(), Mockito.any());
      verify(responder).handleError(Mockito.eq(call), Mockito.eq(false), Mockito.anyString());
   }
}
