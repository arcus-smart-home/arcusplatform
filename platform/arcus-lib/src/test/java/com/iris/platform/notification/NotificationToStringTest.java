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
package com.iris.platform.notification;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.time.Instant;
import java.util.UUID;

import org.junit.Test;

import com.google.common.collect.ImmutableMap;
import com.iris.messages.type.EmailRecipient;

/** Notifications are logged whole when a delivery fails, so toString must not print their secrets. */
public class NotificationToStringTest {
   private static final String TOKEN = "reset-tok-7f3a91";
   private static final String PUSH_TOKEN = "fcm-push-token-0123456789abcdef0123456789abcdef";
   private static final String EMAIL = "owner@example.com";
   private static final String CUSTOM = "custom text 5521";

   private final String placeId = UUID.randomUUID().toString();
   private final String personId = UUID.randomUUID().toString();

   @Test
   public void testParamValuesAndEndpointsAreNotPrinted() {
      Notification notification = notification(false, null)
            .copy(NotificationMethod.GCM, PUSH_TOKEN);

      String printed = notification.toString();
      assertFalse(printed, printed.contains(TOKEN));
      assertFalse(printed, printed.contains("Front Door Lock"));
      assertFalse(printed, printed.contains(PUSH_TOKEN));
      assertFalse(printed, printed.contains(EMAIL));

      assertTrue(printed, printed.contains("GCM"));
      assertTrue(printed, printed.contains("HIGH"));
      assertTrue(printed, printed.contains(placeId));
      assertTrue(printed, printed.contains(personId));
      assertTrue(printed, printed.contains("account.password.reset"));
      assertTrue(printed, printed.contains("token"));
      assertTrue(printed, printed.contains("deviceName"));
      // the end of a push token, to match it to a mobile device
      assertTrue(printed, printed.contains("deliveryEndpoint=..." + PUSH_TOKEN.substring(PUSH_TOKEN.length() - 6)));
   }

   @Test
   public void testPhoneAndEmailEndpointsAreNotPrinted() {
      String printed = notification(false, null).copy(NotificationMethod.SMS, "+15555550123").toString();
      assertFalse(printed, printed.contains("0123"));
      assertTrue(printed, printed.contains("deliveryEndpoint=<redacted>"));

      printed = notification(false, null).copy(NotificationMethod.EMAIL, EMAIL).toString();
      assertFalse(printed, printed.contains(EMAIL));
      assertTrue(printed, printed.contains("deliveryEndpoint=<redacted>"));
   }

   @Test
   public void testCustomMessageIsNotPrinted() {
      String printed = notification(true, CUSTOM).toString();
      assertFalse(printed, printed.contains(CUSTOM));
      assertTrue(printed, printed.contains(personId));
   }

   private Notification notification(boolean custom, String customMessage) {
      EmailRecipient recipient = new EmailRecipient();
      recipient.setEmail(EMAIL);
      return new Notification(custom, false, NotificationPriority.HIGH, NotificationMethod.PUSH, placeId, personId,
            "account.password.reset", ImmutableMap.of("token", TOKEN, "deviceName", "Front Door Lock"), customMessage,
            Instant.now(), 60, recipient);
   }
}
