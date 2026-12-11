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
package com.iris.agent.gateway;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.Capability;

public class GatewayOutboundQueueTest {
   private static final long HOUR = TimeUnit.HOURS.toNanos(1);

   private final GatewayOutboundQueue queue = new GatewayOutboundQueue();

   @Test
   public void keepsEveryMessageQueuedWhileOffline() {
      PlatformMessage first = valueChange("ON");
      PlatformMessage second = valueChange("OFF");
      PlatformMessage third = valueChange("ON");

      assertTrue(queue.queueIfNeeded(first));
      assertTrue(queue.queueIfNeeded(second));
      assertTrue(queue.queueIfNeeded(third));

      long now = System.nanoTime();
      assertSame(first, queue.take(now));
      assertSame(second, queue.take(now));
      assertSame(third, queue.take(now));
      assertNull(queue.take(now));
   }

   @Test
   public void queueingPrunesOnlyExpiredMessages() {
      long start = 0;
      PlatformMessage old = valueChange("ON");
      PlatformMessage recent = valueChange("OFF");
      PlatformMessage latest = valueChange("ON");

      assertTrue(queue.queueIfNeeded(old, start));
      assertTrue(queue.queueIfNeeded(recent, start + HOUR / 2));
      // old has expired by now, recent has not
      assertTrue(queue.queueIfNeeded(latest, start + HOUR + 1));

      long now = start + HOUR + 1;
      assertSame(recent, queue.take(now));
      assertSame(latest, queue.take(now));
      assertNull(queue.take(now));
   }

   @Test
   public void takeSkipsMessagesThatExpiredWhileWaiting() {
      PlatformMessage message = valueChange("ON");
      assertTrue(queue.queueIfNeeded(message, 0));

      assertNull(queue.take(HOUR + 1));
   }

   @Test
   public void dropsTheOldestMessageOnceFull() {
      PlatformMessage oldest = valueChange("ON");
      PlatformMessage second = valueChange("ON");
      assertTrue(queue.queueIfNeeded(oldest, 0));
      assertTrue(queue.queueIfNeeded(second, 1));
      for (int i = 2; i < 256; i++) {
         assertTrue(queue.queueIfNeeded(valueChange("ON"), i));
      }

      PlatformMessage newest = valueChange("OFF");
      assertTrue(queue.queueIfNeeded(newest, 256));

      assertSame(second, queue.take(256));
      int count = 1;
      Object last = null;
      for (Object message = queue.take(256); message != null; message = queue.take(256)) {
         last = message;
         count++;
      }
      assertEquals(256, count);
      assertSame(newest, last);
   }

   @Test
   public void doesNotQueueOtherMessageTypes() {
      PlatformMessage message = PlatformMessage
            .buildBroadcast(MessageBody.buildMessage("hub:SomethingElse", Map.of()), device())
            .create();

      assertFalse(queue.queueIfNeeded(message));
      assertNull(queue.take(System.nanoTime()));
   }

   private static PlatformMessage valueChange(String state) {
      return PlatformMessage
            .buildBroadcast(MessageBody.buildMessage(Capability.EVENT_VALUE_CHANGE, Map.of("swit:state", state)), device())
            .create();
   }

   private static Address device() {
      return Address.platformDriverAddress(UUID.randomUUID());
   }
}
