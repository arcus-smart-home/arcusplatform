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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import org.easymock.EasyMock;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import com.codahale.metrics.Counter;
import com.iris.metrics.IrisMetrics;
import com.iris.notification.NotificationService;
import com.iris.notification.message.NotificationBuilder;
import com.iris.notification.provider.NotificationProvider;
import com.iris.notification.retry.RetryManager;
import com.iris.notification.retry.RetryProcessor;
import com.iris.platform.notification.Notification;
import com.iris.platform.notification.NotificationMethod;
import com.iris.platform.notification.NotificationPriority;
import com.iris.platform.notification.audit.AuditEventState;
import com.iris.platform.notification.audit.NotificationAuditor;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * A phone call that will never be placed is logged at ERROR and counted, whichever way it ends.
 */
public class IvrFinalFailureTest {
   private static final String DISPATCH_EXCEPTIONS = "dispatch.ivr.dispatchexception";

   private final Logger logger = (Logger) LoggerFactory.getLogger(IvrFinalFailure.class);
   private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
   private final Logger priorityLogger = (Logger) LoggerFactory.getLogger(PriorityDispatchStrategy.class);
   private final Logger methodLogger = (Logger) LoggerFactory.getLogger(MethodDispatchStrategy.class);
   private final ListAppender<ILoggingEvent> strategyLogged = new ListAppender<>();
   private final List<Notification> retried = new CopyOnWriteArrayList<>();
   private final RetryProcessor retries = new RetryProcessor() {
      @Override
      public void retry(Notification notification, Exception reason) {
         retried.add(notification);
      }

      @Override
      public void split(Notification notification, NotificationMethod method, String deviceEndpoint) {
      }
   };
   private NotificationAuditor audit;
   private long failures;
   private long criticalFailures;
   private long dispatchExceptions;

   @Before
   public void setUp() {
      logged.start();
      logger.addAppender(logged);
      strategyLogged.start();
      priorityLogger.addAppender(strategyLogged);
      methodLogger.addAppender(strategyLogged);
      audit = EasyMock.createNiceMock(NotificationAuditor.class);
      EasyMock.replay(audit);
      failures = counter(IvrFinalFailure.COUNTER);
      criticalFailures = counter(IvrFinalFailure.CRITICAL_COUNTER);
      dispatchExceptions = counter(DISPATCH_EXCEPTIONS);
   }

   @After
   public void tearDown() {
      logger.detachAppender(logged);
      priorityLogger.detachAppender(strategyLogged);
      methodLogger.detachAppender(strategyLogged);
   }

   private static long counter(String name) {
      Counter counter = (Counter) IrisMetrics.metrics(NotificationService.SERVICE_NAME).getMetrics().get(NotificationService.SERVICE_NAME + "." + name);
      return counter == null ? 0 : counter.getCount();
   }

   private static Notification call(NotificationPriority priority) {
      return new NotificationBuilder().withMethod(NotificationMethod.IVR).withPriority(priority).withMessageKey("alarm.security.triggered").build();
   }

   private void assertRecorded(long newFailures, long newCriticalFailures) {
      assertEquals(failures + newFailures, counter(IvrFinalFailure.COUNTER));
      assertEquals(criticalFailures + newCriticalFailures, counter(IvrFinalFailure.CRITICAL_COUNTER));
      List<ILoggingEvent> errors = logged.list.stream().filter(e -> e.getLevel() == Level.ERROR).collect(Collectors.toList());
      assertEquals(String.valueOf(logged.list), newFailures, errors.size());
   }

   // the provider has already logged an unclear call at ERROR, so the strategy only notes it, and it is not a
   // failed dispatch
   private void assertNotedAtWarnOnly() {
      assertEquals(dispatchExceptions, counter(DISPATCH_EXCEPTIONS));
      assertEquals(String.valueOf(strategyLogged.list), 1, strategyLogged.list.size());
      assertEquals(Level.WARN, strategyLogged.list.get(0).getLevel());
      assertNull("no stack trace", strategyLogged.list.get(0).getThrowableProxy());
   }

   private CriticalPriorityDispatchStrategy critical(NotificationProvider provider) {
      return new CriticalPriorityDispatchStrategy(audit, retries, EasyMock.createNiceMock(RetryManager.class), method -> provider);
   }

   // a bad caller ID used to be retried ten times before anyone could know
   @Test
   public void aMisconfiguredAlarmCallFailsAtOnceAndIsCounted() {
      critical(n -> { throw DispatchException.permanent(new Exception("Twilio answered HTTP 400, error 21212")); })
            .dispatch(call(NotificationPriority.CRITICAL));

      assertEquals(0, retried.size());
      assertRecorded(1, 1);
      assertTrue(logged.list.get(0).getFormattedMessage(), logged.list.get(0).getFormattedMessage().contains("alarm.security.triggered"));
   }

   @Test
   public void aCallThatWasNotPlacedIsRetriedNotCounted() {
      critical(n -> { throw new DispatchException("Connection refused"); }).dispatch(call(NotificationPriority.CRITICAL));

      assertEquals(1, retried.size());
      assertRecorded(0, 0);
   }

   @Test
   public void aPersonWithNoNumberIsCounted() {
      critical(n -> { throw new DispatchUnsupportedByUserException("Person has no phone number on file."); })
            .dispatch(call(NotificationPriority.CRITICAL));

      assertRecorded(1, 1);
   }

   @Test
   public void anUnexpectedErrorIsCounted() {
      critical(n -> { throw new IllegalStateException("bug"); }).dispatch(call(NotificationPriority.CRITICAL));

      assertRecorded(1, 1);
   }

   @Test
   public void otherChannelsAreNotCounted() {
      Notification email = new NotificationBuilder().withMethod(NotificationMethod.EMAIL).withPriority(NotificationPriority.CRITICAL).build();
      critical(n -> { throw DispatchException.permanent(new Exception("rejected")); }).dispatch(email);

      assertRecorded(0, 0);
   }

   // the expiry check is where a call that ran out of retries ends
   @Test
   public void aCallOutOfRetriesIsCounted() {
      RetryManager retryManager = EasyMock.createMock(RetryManager.class);
      EasyMock.expect(retryManager.hasExpired(EasyMock.anyObject(Notification.class))).andReturn(true);
      EasyMock.expect(retryManager.maxAllowableRetriesForNotification(EasyMock.anyObject(Notification.class))).andReturn(10);
      EasyMock.replay(retryManager);
      NotificationDispatcher dispatcher = new NotificationDispatcher();
      dispatcher.retryManager = retryManager;
      dispatcher.audit = audit;
      Notification exhausted = call(NotificationPriority.CRITICAL);
      for(int i = 0; i < 11; i++) {
         exhausted.incrementDeliveryAttempts();
      }

      dispatcher.dispatch(exhausted);

      assertRecorded(1, 1);
      assertTrue(logged.list.get(0).getFormattedMessage(), logged.list.get(0).getFormattedMessage().endsWith("out of retries"));
   }

   // a non-alarm call falls back to push, but the call itself still failed
   @Test
   public void aRejectedHighPriorityCallFallsBackAndIsCounted() {
      new PriorityDispatchStrategy(audit, retries, EasyMock.createNiceMock(RetryManager.class),
            method -> n -> { throw DispatchException.permanent(new Exception("rejected")); })
            .dispatch(call(NotificationPriority.HIGH));

      assertRecorded(1, 0);
      assertEquals(1, retried.size());
      assertEquals(NotificationMethod.PUSH, retried.get(0).getMethod());
   }

   // Twilio may have placed it, so it is not a call that failed, but push and email can still reach the person
   @Test
   public void anUnclearHighPriorityCallFallsBackUncounted() {
      new PriorityDispatchStrategy(audit, retries, EasyMock.createNiceMock(RetryManager.class),
            method -> n -> { throw DispatchException.possiblyDelivered(new Exception("Read timed out")); })
            .dispatch(call(NotificationPriority.HIGH));

      assertRecorded(0, 0);
      assertNotedAtWarnOnly();
      assertEquals(1, retried.size());
      assertEquals(NotificationMethod.PUSH, retried.get(0).getMethod());
   }

   // a custom call has no other channel, and the provider has already recorded it
   @Test
   public void anUnclearCustomCallEndsUncountedAndUnfailed() {
      NotificationAuditor sentOnly = EasyMock.createMock(NotificationAuditor.class);
      sentOnly.log(EasyMock.anyObject(Notification.class), EasyMock.eq(AuditEventState.SENT));
      EasyMock.replay(sentOnly);

      new MethodDispatchStrategy(sentOnly, retries, EasyMock.createNiceMock(RetryManager.class),
            method -> n -> { throw DispatchException.possiblyDelivered(new Exception("Read timed out")); })
            .dispatch(call(null));

      assertEquals(0, retried.size());
      assertRecorded(0, 0);
      assertNotedAtWarnOnly();
      EasyMock.verify(sentOnly);
   }

   @Test
   public void aRejectedCustomCallIsCounted() {
      new MethodDispatchStrategy(audit, retries, EasyMock.createNiceMock(RetryManager.class),
            method -> n -> { throw DispatchException.permanent(new Exception("rejected")); })
            .dispatch(call(null));

      assertEquals(0, retried.size());
      assertRecorded(1, 0);
   }

   @Test
   public void theCountersExistBeforeTheFirstFailure() {
      IvrFinalFailure.registerMetrics();
      assertTrue(IrisMetrics.metrics(NotificationService.SERVICE_NAME).getMetrics().containsKey(NotificationService.SERVICE_NAME + "." + IvrFinalFailure.COUNTER));
      assertTrue(IrisMetrics.metrics(NotificationService.SERVICE_NAME).getMetrics().containsKey(NotificationService.SERVICE_NAME + "." + IvrFinalFailure.CRITICAL_COUNTER));
   }
}
