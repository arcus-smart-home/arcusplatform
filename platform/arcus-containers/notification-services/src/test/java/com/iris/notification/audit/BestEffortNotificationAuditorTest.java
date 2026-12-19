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

import static org.junit.Assert.assertEquals;

import java.time.Instant;

import org.easymock.EasyMock;
import org.junit.Before;
import org.junit.Test;

import com.codahale.metrics.Counter;
import com.iris.metrics.IrisMetrics;
import com.iris.notification.NotificationService;
import com.iris.notification.message.NotificationBuilder;
import com.iris.platform.notification.Notification;
import com.iris.platform.notification.NotificationMethod;
import com.iris.platform.notification.audit.AuditEventState;
import com.iris.platform.notification.audit.NotificationAuditor;

public class BestEffortNotificationAuditorTest {
   private NotificationAuditor delegate;
   private BestEffortNotificationAuditor auditor;
   private Notification notification;

   @Before
   public void setUp() {
      delegate = EasyMock.createStrictMock(NotificationAuditor.class);
      auditor = new BestEffortNotificationAuditor(delegate);
      notification = new NotificationBuilder().withMethod(NotificationMethod.IVR).build();
   }

   @Test
   public void writesGoThrough() {
      Exception reason = new Exception("reason");
      Instant now = Instant.now();
      delegate.log(notification, AuditEventState.SENT);
      delegate.log(notification, AuditEventState.ERROR, "message");
      delegate.log(notification, AuditEventState.RETRY, reason);
      delegate.log("place:1", now, AuditEventState.DELIVERED, "message");
      EasyMock.replay(delegate);

      auditor.log(notification, AuditEventState.SENT);
      auditor.log(notification, AuditEventState.ERROR, "message");
      auditor.log(notification, AuditEventState.RETRY, reason);
      auditor.log("place:1", now, AuditEventState.DELIVERED, "message");

      EasyMock.verify(delegate);
   }

   @Test
   public void aFailedWriteIsCountedInsteadOfThrown() {
      long before = writeErrors();
      Exception reason = new Exception("reason");
      Instant now = Instant.now();
      RuntimeException down = new IllegalStateException("audit table unavailable");
      delegate.log(notification, AuditEventState.SENT);
      EasyMock.expectLastCall().andThrow(down);
      delegate.log(notification, AuditEventState.ERROR, "message");
      EasyMock.expectLastCall().andThrow(down);
      delegate.log(notification, AuditEventState.FAILED, reason);
      EasyMock.expectLastCall().andThrow(down);
      delegate.log("place:1", now, AuditEventState.DELIVERED, "message");
      EasyMock.expectLastCall().andThrow(down);
      EasyMock.replay(delegate);

      auditor.log(notification, AuditEventState.SENT);
      auditor.log(notification, AuditEventState.ERROR, "message");
      auditor.log(notification, AuditEventState.FAILED, reason);
      auditor.log("place:1", now, AuditEventState.DELIVERED, "message");

      EasyMock.verify(delegate);
      assertEquals(before + 4, writeErrors());
   }

   private static long writeErrors() {
      Counter counter = (Counter) IrisMetrics.metrics(NotificationService.SERVICE_NAME).getMetrics()
            .get(NotificationService.SERVICE_NAME + "." + BestEffortNotificationAuditor.WRITE_ERROR_COUNTER);
      return counter == null ? 0 : counter.getCount();
   }
}
