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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.easymock.EasyMock;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.iris.core.dao.AccountDAO;
import com.iris.core.dao.PersonDAO;
import com.iris.core.dao.PlaceDAO;
import com.iris.messages.model.Person;
import com.iris.notification.NotificationServiceConfig;
import com.iris.notification.message.NotificationBuilder;
import com.iris.notification.message.NotificationMessageRenderer;
import com.iris.notification.provider.IVRProvider;
import com.iris.notification.provider.NotificationProvider;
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
 * A HIGH priority call that cannot or may not be placed goes through the real dispatcher, priority strategy,
 * retry processor and IVR provider, and falls back to push and then email without the phone being tried again.
 */
public class PhoneCallFallbackTest {
   private static final Instant SENT_AT = Instant.parse("2026-12-11T10:00:00Z");
   private static final Instant FAILED_AT = Instant.parse("2026-12-11T10:00:15Z");

   private final ExecutorService executor = Executors.newCachedThreadPool();
   private final UUID personId = UUID.randomUUID();
   private final Person person = new Person();
   private final BlockingQueue<Notification> pushOffered = new LinkedBlockingQueue<>();
   private final BlockingQueue<Notification> emailed = new LinkedBlockingQueue<>();
   private TwilioSender twilio;
   private PersonDAO personDao;
   private UpstreamNotificationResponder responder;

   @Before
   public void setUp() {
      person.setId(personId);
      person.setMobileNumber("+15555550199");
      twilio = EasyMock.createMock(TwilioSender.class);
      personDao = EasyMock.createNiceMock(PersonDAO.class);
      EasyMock.expect(personDao.findById(personId)).andReturn(person).anyTimes();
      responder = EasyMock.createNiceMock(UpstreamNotificationResponder.class);
   }

   @After
   public void tearDown() {
      executor.shutdownNow();
   }

   private NotificationDispatcher dispatcher() {
      EasyMock.replay(twilio, personDao, responder);
      PlaceDAO placeDao = EasyMock.createNiceMock(PlaceDAO.class);
      AccountDAO accountDao = EasyMock.createNiceMock(AccountDAO.class);
      NotificationMessageRenderer renderer = EasyMock.createNiceMock(NotificationMessageRenderer.class);
      NotificationAuditor audit = EasyMock.createNiceMock(NotificationAuditor.class);
      EasyMock.replay(placeDao, accountDao, renderer, audit);

      IVRProvider ivr = new IVRProvider(twilio, personDao, placeDao, accountDao, renderer, responder);
      // the person has no mobile device, so push falls back to email
      NotificationProvider push = new NotificationProvider() {
         @Override
         public void notifyCustomer(Notification notification) {
            throw new AssertionError("push is not supported by this person");
         }

         @Override
         public boolean supportedByUser(Notification notification) {
            pushOffered.add(notification);
            return false;
         }
      };
      NotificationProvider email = emailed::add;
      RetryManager noBackoff = new BackoffRetryManager() {
         @Override
         public int secondsBeforeRetry(Notification notification) {
            return 0;
         }
      };

      NotificationDispatcher dispatcher = new NotificationDispatcher();
      dispatcher.retryManager = noBackoff;
      dispatcher.audit = audit;
      dispatcher.providerRegistry = method -> method == NotificationMethod.IVR ? ivr : method == NotificationMethod.EMAIL ? email : push;
      dispatcher.retryProcessor = new ScheduledRetryProcessor(new NotificationServiceConfig(), noBackoff, audit, dispatcher, executor);
      dispatcher.warmup();
      return dispatcher;
   }

   private Notification highPriority(UUID placeId, String messageKey) {
      return new NotificationBuilder()
            .withMethod(null)
            .withPriority(NotificationPriority.HIGH)
            .withPersonId(personId)
            .withPlaceId(placeId)
            .withMessageKey(messageKey)
            .withTimeToLive(-1)
            .build();
   }

   private void assertFellBackToPushThenEmail() throws InterruptedException {
      assertNotNull("offered to push", pushOffered.poll(5, TimeUnit.SECONDS));
      Notification sent = emailed.poll(5, TimeUnit.SECONDS);
      assertNotNull("then sent by email", sent);
      assertEquals(NotificationMethod.EMAIL, sent.getMethod());
      // nothing goes back to the phone after email
      assertNull(emailed.poll(500, TimeUnit.MILLISECONDS));
   }

   // ivr-callback-server cannot play a call without a place, so the person would hear Twilio's application
   // error. No sender asks for one (a password reset always goes by email), but one that did moves on to the
   // next channel: here push, which this person has no device for, and then email.
   @Test
   public void aCallWithNoPlaceIsNotPlacedAndFallsBack() throws Exception {
      Notification noPlace = highPriority(null, "care.alarm.rule-triggered");

      dispatcher().dispatch(noPlace);

      assertFellBackToPushThenEmail();
      // no call to Twilio was expected
      EasyMock.verify(twilio);
   }

   // Twilio may have placed it, and for a call that is not an alarm a second ring is the worse outcome, so the
   // phone is not tried again; push and email cannot ring it
   @Test
   public void anUnclearCallIsNotPlacedAgainAndFallsBack() throws Exception {
      Notification call = highPriority(UUID.randomUUID(), "care.alarm.rule-triggered");
      EasyMock.expect(twilio.sendIVR(call, person))
            .andThrow(new TwilioCallException(TwilioCallOutcome.AMBIGUOUS, "Read timed out", null, SENT_AT, FAILED_AT))
            .once();
      responder.handleError(EasyMock.eq(call), EasyMock.eq(false), EasyMock.anyString());
      EasyMock.expectLastCall().once();

      dispatcher().dispatch(call);

      assertFellBackToPushThenEmail();
      // sent once, and Twilio's call log was not checked
      EasyMock.verify(twilio, responder);
   }
}
