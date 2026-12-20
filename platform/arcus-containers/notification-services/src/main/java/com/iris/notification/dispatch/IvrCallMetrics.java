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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.iris.metrics.IrisMetricSet;
import com.iris.metrics.IrisMetrics;
import com.iris.notification.NotificationService;
import com.iris.platform.notification.Notification;
import com.iris.platform.notification.NotificationMethod;
import com.iris.platform.notification.NotificationPriority;

/**
 * Counters for phone calls that fail, so an alert can tell that Twilio is refusing calls or that a
 * call was given up on. The critical counters count alarm calls only.
 */
public final class IvrCallMetrics {
   private static final Logger logger = LoggerFactory.getLogger(IvrCallMetrics.class);
   private static final IrisMetricSet METRICS = IrisMetrics.metrics(NotificationService.SERVICE_NAME);

   /** Call attempts that failed for any reason. */
   public static final String ERROR_COUNTER = "ivr.error.count";
   /** Call attempts that Twilio answered with an error. */
   public static final String REJECTED_COUNTER = "ivr.rejected.count";
   public static final String REJECTED_CRITICAL_COUNTER = "ivr.rejected.critical.count";
   /** Calls that ended without being placed and will not be tried again. */
   public static final String FINAL_FAILURE_COUNTER = "ivr.final.failure.count";
   public static final String FINAL_FAILURE_CRITICAL_COUNTER = "ivr.final.failure.critical.count";

   private IvrCallMetrics() {
   }

   /** Creates the counters, so they report zero before the first failure. */
   public static void register() {
      METRICS.counter(ERROR_COUNTER);
      METRICS.counter(REJECTED_COUNTER);
      METRICS.counter(REJECTED_CRITICAL_COUNTER);
      METRICS.counter(FINAL_FAILURE_COUNTER);
      METRICS.counter(FINAL_FAILURE_CRITICAL_COUNTER);
   }

   public static void attemptFailed(Notification notification, boolean rejectedByTwilio) {
      METRICS.counter(ERROR_COUNTER).inc();
      if(rejectedByTwilio) {
         count(notification, REJECTED_COUNTER, REJECTED_CRITICAL_COUNTER);
      }
   }

   /** Does nothing unless the notification is a phone call. */
   public static void finalFailure(Notification notification, String reason) {
      if(notification.getMethod() != NotificationMethod.IVR) {
         return;
      }
      count(notification, FINAL_FAILURE_COUNTER, FINAL_FAILURE_CRITICAL_COUNTER);
      logger.error("No call was placed for {} notification [{}] to person [{}] with message [{}] after {} attempt(s), and it will not be tried again: {}",
            notification.getPriority(), notification.getEventIdentifier(), notification.getPersonId(),
            notification.getMessageKey(), notification.getDeliveryAttempts(), reason);
   }

   private static void count(Notification notification, String counter, String criticalCounter) {
      METRICS.counter(counter).inc();
      if(notification.getPriority() == NotificationPriority.CRITICAL) {
         METRICS.counter(criticalCounter).inc();
      }
   }
}
