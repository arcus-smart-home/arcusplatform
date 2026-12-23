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
package com.iris.platform.notification.audit;

import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.inject.Inject;
import com.google.inject.name.Named;

public class NotificationAuditConfig {
   private static final Logger logger = LoggerFactory.getLogger(NotificationAuditConfig.class);

   public static final String NAME_TTL_DAYS = "notification.audit.ttl.days";
   public static final int DEFAULT_TTL_DAYS = 30;
   public static final int MAX_TTL_DAYS = 3650;

   /** How long an audit entry is kept. The notification_audit table expires rows after 30 days as well. */
   @Inject(optional = true) @Named(NAME_TTL_DAYS)
   private int ttlDays = DEFAULT_TTL_DAYS;

   public int getTtlDays() {
      return ttlDays;
   }

   public void setTtlDays(int ttlDays) {
      this.ttlDays = ttlDays;
   }

   /** The TTL for each audit write, in seconds. A value outside 1 to 3650 days falls back to 30. */
   public int getTtlSeconds() {
      int days = ttlDays;
      if(days < 1 || days > MAX_TTL_DAYS) {
         logger.warn("{} must be from 1 to {}, not {}; using {}", NAME_TTL_DAYS, MAX_TTL_DAYS, days, DEFAULT_TTL_DAYS);
         days = DEFAULT_TTL_DAYS;
      }
      return (int) TimeUnit.DAYS.toSeconds(days);
   }
}
