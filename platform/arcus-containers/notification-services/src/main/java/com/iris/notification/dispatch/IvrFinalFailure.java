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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.iris.metrics.IrisMetricSet;
import com.iris.metrics.IrisMetrics;
import com.iris.notification.NotificationService;
import com.iris.platform.notification.Notification;
import com.iris.platform.notification.NotificationMethod;
import com.iris.platform.notification.NotificationPriority;

/**
 * Logs and counts a phone call that will never be placed, so that an alert can be raised on it.
 *
 * <p>Phone calls are the one notification channel that reaches people in production, and an alarm
 * call that ran out of retries used to leave nothing behind but a FAILED row in the audit table.
 *
 * <p>The counters also count problems with one notification's details rather than with the service: a
 * person with no phone number, a number Twilio rejects or (other than for an alarm call) can't reach, or a
 * call with no place. The alarm call tree does not check the account owner's number, so an owner with none
 * is counted on every alarm. The ERROR line gives the reason.
 */
public final class IvrFinalFailure {
   private static final Logger logger = LoggerFactory.getLogger(IvrFinalFailure.class);
   private static final IrisMetricSet METRICS = IrisMetrics.metrics(NotificationService.SERVICE_NAME);

   /** Every IVR notification that ended without a call being placed. */
   public static final String COUNTER = "ivr.final.failure.count";
   /** The CRITICAL ones among them, which are alarm calls. */
   public static final String CRITICAL_COUNTER = "ivr.final.failure.critical.count";

   private IvrFinalFailure() {
   }

   /** Creates the counters at zero, so an alert has something to watch before the first failure. */
   static void registerMetrics() {
      METRICS.counter(COUNTER);
      METRICS.counter(CRITICAL_COUNTER);
   }

   /**
    * Records a notification that will not be tried again, if it was a phone call.
    */
   static void record(Notification notification, String reason) {
      if(notification.getMethod() != NotificationMethod.IVR) {
         return;
      }
      METRICS.counter(COUNTER).inc();
      if(notification.getPriority() == NotificationPriority.CRITICAL) {
         METRICS.counter(CRITICAL_COUNTER).inc();
      }
      logger.error("No call was placed for {} notification [{}] to person [{}] with message [{}] after {} attempt(s), and it will not be tried again: {}",
            notification.getPriority(), notification.getEventIdentifier(), notification.getPersonId(),
            notification.getMessageKey(), notification.getDeliveryAttempts(), reason);
   }
}
