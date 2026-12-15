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
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.Test;
import org.slf4j.LoggerFactory;

import com.iris.messages.MessageBody;
import com.iris.messages.MessageConstants;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.DeviceAdvancedCapability;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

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

      assertEquals(List.of(first, second, third), drainAll(queue, System.nanoTime()));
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

      assertEquals(List.of(recent, latest), drainAll(queue, start + HOUR + 1));
   }

   @Test
   public void drainSkipsMessagesThatExpiredWhileWaiting() {
      PlatformMessage message = valueChange("ON");
      assertTrue(queue.queueIfNeeded(message, 0));

      assertEquals(List.of(), drainAll(queue, HOUR + 1));
   }

   @Test
   public void expiresMessagesWhenTheClockWraps() {
      // System.nanoTime() has an arbitrary origin, so it can pass Long.MAX_VALUE
      long start = Long.MAX_VALUE - 10;
      PlatformMessage first = valueChange("ON");
      PlatformMessage second = valueChange("OFF");
      assertTrue(queue.queueIfNeeded(first, start));
      assertTrue(queue.queueIfNeeded(second, start + 5));
      assertEquals(List.of(first, second), drainAll(queue, start + 20));

      assertTrue(queue.queueIfNeeded(valueChange("ON"), start + 30));
      assertEquals(List.of(), drainAll(queue, start + 30 + HOUR + 1));
   }

   @Test
   public void dropsTheOldestValueChangeOnceFull() {
      PlatformMessage oldest = valueChange("ON");
      PlatformMessage second = valueChange("ON");
      assertTrue(queue.queueIfNeeded(oldest, 0));
      assertTrue(queue.queueIfNeeded(second, 1));
      for (int i = 2; i < 256; i++) {
         assertTrue(queue.queueIfNeeded(valueChange("ON"), i));
      }

      PlatformMessage newest = valueChange("OFF");
      assertTrue(queue.queueIfNeeded(newest, 256));

      List<Object> sent = drainAll(queue, 256);
      assertEquals(256, sent.size());
      assertSame(second, sent.get(0));
      assertSame(newest, sent.get(255));
   }

   @Test
   public void keepsDeviceMessagesAndDropsTheOldestValueChangeOnceFull() {
      PlatformMessage added = message(MessageConstants.MSG_ADD_DEVICE_REQUEST);
      PlatformMessage oldestValueChange = valueChange("ON");
      PlatformMessage removed = message(DeviceAdvancedCapability.RemovedDeviceEvent.NAME);
      assertTrue(queue.queueIfNeeded(added, 0));
      assertTrue(queue.queueIfNeeded(oldestValueChange, 1));
      assertTrue(queue.queueIfNeeded(removed, 2));
      for (int i = 3; i < 256; i++) {
         assertTrue(queue.queueIfNeeded(valueChange("ON"), i));
      }

      PlatformMessage newest = valueChange("OFF");
      assertTrue(queue.queueIfNeeded(newest, 256));

      List<Object> sent = drainAll(queue, 256);
      assertEquals(256, sent.size());
      assertSame(added, sent.get(0));
      assertSame(removed, sent.get(1));
      assertFalse(sent.contains(oldestValueChange));
      assertSame(newest, sent.get(255));
   }

   @Test
   public void dropsANewValueChangeRatherThanADeviceMessage() {
      List<Object> removals = new ArrayList<>();
      for (int i = 0; i < 256; i++) {
         PlatformMessage removal = message(MessageConstants.MSG_REMOVE_DEVICE_REQUEST);
         removals.add(removal);
         assertTrue(queue.queueIfNeeded(removal, i));
      }

      assertFalse(queue.queueIfNeeded(valueChange("ON"), 256));

      assertEquals(removals, drainAll(queue, 256));
   }

   @Test
   public void dropsTheOldestDeviceMessageWhenNoValueChangeIsQueued() {
      List<Object> removals = new ArrayList<>();
      for (int i = 0; i < 256; i++) {
         PlatformMessage removal = message(MessageConstants.MSG_REMOVE_DEVICE_REQUEST);
         removals.add(removal);
         assertTrue(queue.queueIfNeeded(removal, i));
      }

      PlatformMessage newest = message(MessageConstants.MSG_ADD_DEVICE_REQUEST);
      assertTrue(queue.queueIfNeeded(newest, 256));

      List<Object> expected = new ArrayList<>(removals.subList(1, 256));
      expected.add(newest);
      assertEquals(expected, drainAll(queue, 256));
   }

   @Test
   public void doesNotQueueOtherMessageTypes() {
      PlatformMessage message = PlatformMessage
            .buildBroadcast(MessageBody.buildMessage("hub:SomethingElse", Map.of()), device())
            .create();

      assertFalse(queue.queueIfNeeded(message));
      assertEquals(List.of(), drainAll(queue, System.nanoTime()));
   }

   @Test
   public void keepsTheMessageWhoseSendFailedAndEverythingAfterIt() {
      PlatformMessage first = valueChange("ON");
      PlatformMessage second = valueChange("OFF");
      PlatformMessage third = valueChange("ON");
      queue.queueIfNeeded(first);
      queue.queueIfNeeded(second);
      queue.queueIfNeeded(third);

      // the connection drops after the first send
      List<Object> sent = new ArrayList<>();
      queue.drain(System.nanoTime(), message -> sent.isEmpty() && sent.add(message));

      assertEquals(List.of(first), sent);
      assertEquals(List.of(second, third), drainAll(queue, System.nanoTime()));
   }

   @Test
   public void aSecondDrainWaitsForTheFirstToFinish() throws Exception {
      PlatformMessage first = valueChange("ON");
      PlatformMessage second = valueChange("OFF");
      PlatformMessage third = valueChange("ON");
      queue.queueIfNeeded(first);
      queue.queueIfNeeded(second);
      queue.queueIfNeeded(third);

      long now = System.nanoTime();
      List<Object> sent = Collections.synchronizedList(new ArrayList<>());
      List<Thread> other = new ArrayList<>();
      queue.drain(now, message -> {
         if (other.isEmpty()) {
            // a drain on another thread starts while this send is still in progress
            Thread thread = new Thread(() -> queue.drain(now, sent::add));
            other.add(thread);
            thread.start();
            awaitBlockedOrDone(thread);
         }

         return sent.add(message);
      });

      other.get(0).join(TimeUnit.SECONDS.toMillis(10));
      assertEquals(List.of(first, second, third), sent);
   }

   @Test
   public void logsAnOutageInTwoLines() {
      Logger logger = (Logger)LoggerFactory.getLogger(GatewayOutboundQueue.class);
      ListAppender<ILoggingEvent> appender = new ListAppender<>();
      appender.start();
      logger.addAppender(appender);
      try {
         for (int i = 0; i < 300; i++) {
            queue.queueIfNeeded(valueChange("ON"), i);
         }

         drainAll(queue, 300);
      } finally {
         logger.detachAppender(appender);
      }

      // the queue filling up, and the drain's summary; the hub logs at DEBUG by default
      assertEquals(2, appender.list.size());
   }

   static List<Object> drainAll(GatewayOutboundQueue queue, long time) {
      List<Object> sent = new ArrayList<>();
      queue.drain(time, sent::add);
      return sent;
   }

   private static void awaitBlockedOrDone(Thread thread) {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (System.nanoTime() - deadline < 0) {
         Thread.State state = thread.getState();
         if (state == Thread.State.BLOCKED || state == Thread.State.WAITING || state == Thread.State.TERMINATED) {
            return;
         }

         Thread.yield();
      }

      fail("the other drain neither blocked nor finished");
   }

   private static PlatformMessage message(String type) {
      return PlatformMessage
            .buildBroadcast(MessageBody.buildMessage(type, Map.of()), device())
            .create();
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
