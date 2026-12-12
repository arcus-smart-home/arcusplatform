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
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.easymock.EasyMock;
import org.junit.Before;
import org.junit.Test;

import com.google.common.util.concurrent.MoreExecutors;
import com.iris.notification.NotificationServiceConfig;
import com.iris.notification.audit.BestEffortNotificationAuditor;
import com.iris.notification.message.NotificationBuilder;
import com.iris.notification.provider.NotificationProviderRegistry;
import com.iris.notification.retry.RetryManager;
import com.iris.notification.retry.RetryProcessor;
import com.iris.notification.retry.ScheduledRetryProcessor;
import com.iris.platform.notification.Notification;
import com.iris.platform.notification.NotificationMethod;
import com.iris.platform.notification.NotificationPriority;
import com.iris.platform.notification.audit.AuditEventState;
import com.iris.platform.notification.audit.NotificationAuditor;

/**
 * With the audit table down, an alarm still goes out on every channel, and a failed call is still retried.
 */
public class AuditFailureDeliveryTest {
   private final List<NotificationMethod> attempted = new CopyOnWriteArrayList<>();
   private NotificationAuditor audit;

   @Before
   public void breakTheAuditTable() {
      NotificationAuditor cassandra = EasyMock.createMock(NotificationAuditor.class);
      RuntimeException down = new IllegalStateException("audit table unavailable");
      cassandra.log(EasyMock.anyObject(Notification.class), EasyMock.anyObject(AuditEventState.class));
      EasyMock.expectLastCall().andThrow(down).anyTimes();
      cassandra.log(EasyMock.anyObject(Notification.class), EasyMock.anyObject(AuditEventState.class), EasyMock.anyString());
      EasyMock.expectLastCall().andThrow(down).anyTimes();
      cassandra.log(EasyMock.anyObject(Notification.class), EasyMock.anyObject(AuditEventState.class), EasyMock.anyObject(Exception.class));
      EasyMock.expectLastCall().andThrow(down).anyTimes();
      EasyMock.replay(cassandra);
      audit = new BestEffortNotificationAuditor(cassandra);
   }

   // runs split notifications straight away, on this thread
   private static class InlineRetryProcessor implements RetryProcessor {
      CriticalPriorityDispatchStrategy strategy;
      final List<Notification> retried = new CopyOnWriteArrayList<>();

      @Override
      public void retry(Notification notification, Exception reason) {
         retried.add(notification);
      }

      @Override
      public void split(Notification notification, NotificationMethod method, String deviceEndpoint) {
         strategy.dispatch(notification.copy(method, deviceEndpoint));
      }
   }

   private InlineRetryProcessor strategyWith(NotificationProviderRegistry providers) {
      InlineRetryProcessor retries = new InlineRetryProcessor();
      retries.strategy = new CriticalPriorityDispatchStrategy(audit, retries, EasyMock.createNiceMock(RetryManager.class), providers);
      return retries;
   }

   private static Notification alarm() {
      return new NotificationBuilder().withMethod(null).withPriority(NotificationPriority.CRITICAL).build();
   }

   @Test
   public void anAlarmStillGoesOutOnEveryChannel() {
      InlineRetryProcessor retries = strategyWith(method -> notification -> attempted.add(notification.getMethod()));

      retries.strategy.dispatch(alarm());

      assertTrue(String.valueOf(attempted), attempted.containsAll(List.of(NotificationMethod.IVR, NotificationMethod.GCM, NotificationMethod.APNS, NotificationMethod.EMAIL)));
   }

   @Test
   public void aCallThatWasNotPlacedIsStillRetried() {
      InlineRetryProcessor retries = strategyWith(method -> notification -> {
         if(notification.getMethod() == NotificationMethod.IVR) {
            throw new DispatchException("Connection refused");
         }
      });

      retries.strategy.dispatch(alarm());

      assertEquals(1, retries.retried.size());
      assertEquals(NotificationMethod.IVR, retries.retried.get(0).getMethod());
   }

   // the retry processor writes a RETRY row before it schedules the retry
   @Test
   public void aRetryIsScheduledWhenItsAuditCannotBeWritten() throws Exception {
      RetryManager retryManager = EasyMock.createNiceMock(RetryManager.class);
      EasyMock.expect(retryManager.secondsBeforeRetry(EasyMock.anyObject(Notification.class))).andReturn(0).anyTimes();
      EasyMock.replay(retryManager);
      CountDownLatch redispatched = new CountDownLatch(1);
      ScheduledRetryProcessor processor = new ScheduledRetryProcessor(
            new NotificationServiceConfig(), retryManager, audit, notification -> redispatched.countDown(), MoreExecutors.newDirectExecutorService());

      processor.retry(new NotificationBuilder().withMethod(NotificationMethod.IVR).build(), new DispatchException("Connection refused"));

      assertTrue("the retry was never dispatched", redispatched.await(5, TimeUnit.SECONDS));
   }
}
