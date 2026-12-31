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
package com.iris.notification.audit;

import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.codahale.metrics.Counter;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.iris.metrics.IrisMetrics;
import com.iris.notification.NotificationService;
import com.iris.platform.notification.Notification;
import com.iris.platform.notification.audit.AuditEventState;
import com.iris.platform.notification.audit.CassandraAuditor;
import com.iris.platform.notification.audit.NotificationAuditor;

/**
 * Writes the notification audit without letting a failed write stop a delivery.
 *
 * <p>The dispatcher writes an audit row before every send, after it, before every retry and when a
 * notification fails. Each is a synchronous Cassandra write, and nothing reads the table back to decide
 * anything. When a write threw, it stopped the delivery it was recording: no call, no retry, and for an
 * alarm, no push or email either. A failed write is now logged and counted, and delivery carries on.
 */
@Singleton
public class BestEffortNotificationAuditor implements NotificationAuditor {
   private static final Logger logger = LoggerFactory.getLogger(BestEffortNotificationAuditor.class);

   /** An audit row that could not be written. */
   public static final String WRITE_ERROR_COUNTER = "audit.write.error.count";

   private final NotificationAuditor delegate;
   private final Counter writeErrors = IrisMetrics.metrics(NotificationService.SERVICE_NAME).counter(WRITE_ERROR_COUNTER);

   @Inject
   public BestEffortNotificationAuditor(CassandraAuditor delegate) {
      this((NotificationAuditor) delegate);
   }

   public BestEffortNotificationAuditor(NotificationAuditor delegate) {
      this.delegate = delegate;
   }

   @Override
   public void log(Notification notification, AuditEventState state) {
      try {
         delegate.log(notification, state);
      }
      catch(RuntimeException e) {
         failed(notification, state, e);
      }
   }

   @Override
   public void log(Notification notification, AuditEventState state, String message) {
      try {
         delegate.log(notification, state, message);
      }
      catch(RuntimeException e) {
         failed(notification, state, e);
      }
   }

   @Override
   public void log(Notification notification, AuditEventState state, Exception exception) {
      try {
         delegate.log(notification, state, exception);
      }
      catch(RuntimeException e) {
         failed(notification, state, e);
      }
   }

   @Override
   public void log(String id, Instant rxTimestamp, AuditEventState state, String message) {
      try {
         delegate.log(id, rxTimestamp, state, message);
      }
      catch(RuntimeException e) {
         writeErrors.inc();
         logger.warn("Could not write the {} audit for [{}]; carrying on without it", state, id, e);
      }
   }

   private void failed(Notification notification, AuditEventState state, RuntimeException e) {
      writeErrors.inc();
      logger.warn("Could not write the {} audit for {} notification [{}]; carrying on without it",
            state, notification.getMethod(), notification.getEventIdentifier(), e);
   }
}
