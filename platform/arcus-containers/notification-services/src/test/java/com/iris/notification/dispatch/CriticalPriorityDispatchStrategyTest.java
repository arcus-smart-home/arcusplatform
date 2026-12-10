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

import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.easymock.EasyMock;
import org.junit.Test;

import com.iris.notification.message.NotificationBuilder;
import com.iris.notification.provider.NotificationProviderRegistry;
import com.iris.notification.retry.RetryManager;
import com.iris.notification.retry.RetryProcessor;
import com.iris.platform.notification.Notification;
import com.iris.platform.notification.NotificationMethod;
import com.iris.platform.notification.NotificationPriority;
import com.iris.platform.notification.audit.NotificationAuditor;

public class CriticalPriorityDispatchStrategyTest {

   private static class RecordingRetryProcessor implements RetryProcessor {
      final List<NotificationMethod> split = new CopyOnWriteArrayList<>();
      final List<Notification> retried = new CopyOnWriteArrayList<>();

      @Override
      public void retry(Notification notification, Exception reason) {
         retried.add(notification);
      }

      @Override
      public void split(Notification notification, NotificationMethod method, String deviceEndpoint) {
         split.add(method);
      }
   }

   private static CriticalPriorityDispatchStrategy strategy(RecordingRetryProcessor retries, NotificationProviderRegistry providers) {
      return new CriticalPriorityDispatchStrategy(
            EasyMock.createNiceMock(NotificationAuditor.class), retries, EasyMock.createNiceMock(RetryManager.class), providers);
   }

   private static Notification alarm() {
      return new NotificationBuilder().withMethod(null).withPriority(NotificationPriority.CRITICAL).build();
   }

   // A call that hangs on Twilio, or fails and waits to be retried, must not hold up the other channels.
   @Test
   public void pushAndEmailDoNotWaitForTheCall() throws Exception {
      CountDownLatch calling = new CountDownLatch(1);
      CountDownLatch hangUp = new CountDownLatch(1);
      RecordingRetryProcessor retries = new RecordingRetryProcessor();
      CriticalPriorityDispatchStrategy strategy = strategy(retries, method -> notification -> {
         if(notification.getMethod() == NotificationMethod.IVR) {
            calling.countDown();
            try {
               hangUp.await(10, TimeUnit.SECONDS);
            }
            catch(InterruptedException e) {
               Thread.currentThread().interrupt();
            }
         }
      });

      Thread dispatcher = new Thread(() -> strategy.dispatch(alarm()), "test-dispatcher");
      dispatcher.start();
      try {
         assertTrue("the call was never attempted", calling.await(5, TimeUnit.SECONDS));
         assertTrue("sent while the call was in progress: " + retries.split,
               retries.split.containsAll(List.of(NotificationMethod.PUSH, NotificationMethod.EMAIL)));
      }
      finally {
         hangUp.countDown();
         dispatcher.join(5000);
      }
   }
}
