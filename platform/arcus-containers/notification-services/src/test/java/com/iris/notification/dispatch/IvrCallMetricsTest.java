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
package com.iris.notification.dispatch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.MockitoJUnitRunner;

import com.iris.metrics.IrisMetrics;
import com.iris.notification.NotificationService;
import com.iris.notification.message.NotificationBuilder;
import com.iris.notification.provider.NotificationProvider;
import com.iris.notification.provider.NotificationProviderRegistry;
import com.iris.notification.retry.RetryManager;
import com.iris.notification.retry.RetryProcessor;
import com.iris.platform.notification.Notification;
import com.iris.platform.notification.NotificationMethod;
import com.iris.platform.notification.NotificationPriority;
import com.iris.platform.notification.audit.NotificationAuditor;

@RunWith(MockitoJUnitRunner.Silent.class)
public class IvrCallMetricsTest {

   @Mock private NotificationAuditor audit;
   @Mock private NotificationProviderRegistry providerRegistry;
   @Mock private RetryManager retryManager;
   @Mock private RetryProcessor retryProcessor;
   @Mock private NotificationProvider provider;

   private NotificationDispatcher dispatcher;
   private long finalFailures;
   private long criticalFinalFailures;

   @Before
   public void setUp() throws Exception {
      dispatcher = new NotificationDispatcher();
      dispatcher.audit = audit;
      dispatcher.providerRegistry = providerRegistry;
      dispatcher.retryManager = retryManager;
      dispatcher.retryProcessor = retryProcessor;
      dispatcher.warmup();

      Mockito.when(providerRegistry.getInstanceForProvider(Mockito.any())).thenReturn(provider);
      finalFailures = count(IvrCallMetrics.FINAL_FAILURE_COUNTER);
      criticalFinalFailures = count(IvrCallMetrics.FINAL_FAILURE_CRITICAL_COUNTER);
   }

   @Test
   public void countersAreCreatedAtStartupUnderTheNotificationsPrefix() {
      for(String name: new String[] { "ivr.error.count", "ivr.rejected.count", "ivr.rejected.critical.count", "ivr.final.failure.count", "ivr.final.failure.critical.count" }) {
         assertTrue(name, IrisMetrics.registry().getCounters().containsKey("notifications." + name));
      }
   }

   @Test
   public void alarmCallThatCannotBePlacedCountsAsACriticalFinalFailure() throws Exception {
      Mockito.doThrow(new DispatchUnsupportedByUserException("Person has no phone number on file.")).when(provider).notifyCustomer(Mockito.any());

      dispatcher.dispatch(notification(NotificationMethod.IVR, NotificationPriority.CRITICAL));

      assertEquals(finalFailures + 1, count(IvrCallMetrics.FINAL_FAILURE_COUNTER));
      assertEquals(criticalFinalFailures + 1, count(IvrCallMetrics.FINAL_FAILURE_CRITICAL_COUNTER));
      Mockito.verify(retryProcessor, Mockito.never()).retry(Mockito.any(), Mockito.any());
   }

   @Test
   public void alarmCallThatRunsOutOfRetriesCountsAsACriticalFinalFailure() throws Exception {
      Mockito.when(retryManager.hasExpired(Mockito.any())).thenReturn(true);

      dispatcher.dispatch(notification(NotificationMethod.IVR, NotificationPriority.CRITICAL));

      assertEquals(finalFailures + 1, count(IvrCallMetrics.FINAL_FAILURE_COUNTER));
      assertEquals(criticalFinalFailures + 1, count(IvrCallMetrics.FINAL_FAILURE_CRITICAL_COUNTER));
      Mockito.verify(provider, Mockito.never()).notifyCustomer(Mockito.any());
   }

   @Test
   public void otherCallThatFailsForGoodIsNotCountedAsCritical() throws Exception {
      Mockito.doThrow(new IllegalStateException("boom")).when(provider).notifyCustomer(Mockito.any());

      dispatcher.dispatch(notification(NotificationMethod.IVR, NotificationPriority.HIGH));

      assertEquals(finalFailures + 1, count(IvrCallMetrics.FINAL_FAILURE_COUNTER));
      assertEquals(criticalFinalFailures, count(IvrCallMetrics.FINAL_FAILURE_CRITICAL_COUNTER));
   }

   @Test
   public void callThatWillBeRetriedIsNotAFinalFailure() throws Exception {
      Mockito.doThrow(new DispatchException("Twilio is down")).when(provider).notifyCustomer(Mockito.any());

      Notification call = notification(NotificationMethod.IVR, NotificationPriority.CRITICAL);
      dispatcher.dispatch(call);

      assertEquals(finalFailures, count(IvrCallMetrics.FINAL_FAILURE_COUNTER));
      assertEquals(criticalFinalFailures, count(IvrCallMetrics.FINAL_FAILURE_CRITICAL_COUNTER));
      Mockito.verify(retryProcessor).retry(Mockito.eq(call), Mockito.any());
   }

   @Test
   public void failedEmailIsNotCounted() throws Exception {
      Mockito.doThrow(new IllegalStateException("boom")).when(provider).notifyCustomer(Mockito.any());

      dispatcher.dispatch(notification(NotificationMethod.EMAIL, NotificationPriority.CRITICAL));

      assertEquals(finalFailures, count(IvrCallMetrics.FINAL_FAILURE_COUNTER));
      assertEquals(criticalFinalFailures, count(IvrCallMetrics.FINAL_FAILURE_CRITICAL_COUNTER));
   }

   private static Notification notification(NotificationMethod method, NotificationPriority priority) {
      return new NotificationBuilder().withMethod(method).withPriority(priority).build();
   }

   private static long count(String name) {
      return IrisMetrics.metrics(NotificationService.SERVICE_NAME).counter(name).getCount();
   }
}
