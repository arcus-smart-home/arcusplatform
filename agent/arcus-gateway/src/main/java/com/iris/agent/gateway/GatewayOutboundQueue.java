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

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.iris.messages.MessageConstants;
import com.iris.messages.PlatformMessage;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.DeviceAdvancedCapability;
import com.iris.messages.capability.HubWiFiCapability;
import com.iris.protocol.ProtocolMessage;

class GatewayOutboundQueue {
   private static final Logger log = LoggerFactory.getLogger(GatewayOutboundQueue.class);
   private static final int MAX_QUEUE_SIZE = 256;
   private static final long RETENTION_TIME = TimeUnit.NANOSECONDS.convert(1, TimeUnit.HOURS);

   // Oldest first. Every access holds this object's lock, so a drain never interleaves with
   // another drain or with queueing.
   private final Deque<Entry> queue = new ArrayDeque<>(MAX_QUEUE_SIZE);

   boolean queueIfNeeded(PlatformMessage message) {
      return queueIfNeeded(message, System.nanoTime());
   }

   boolean queueIfNeeded(PlatformMessage message, long currentTime) {
      switch (message.getMessageType()) {
      case Capability.EVENT_VALUE_CHANGE:
         // a later value change, or the device state in the reflex sync after
         // reconnect, reports the attribute again
         return queue(message, currentTime, true);

      case MessageConstants.MSG_ADD_DEVICE_REQUEST:
      case MessageConstants.MSG_REMOVE_DEVICE_REQUEST:
      case HubWiFiCapability.WiFiConnectResultEvent.NAME:
      case DeviceAdvancedCapability.RemovedDeviceEvent.NAME:
         return queue(message, currentTime, false);

      default:
         // not important enough to keep
         return false;
      }
   }

   boolean queueIfNeeded(ProtocolMessage message) {
      // no messages are important enough to queue
      return false;
   }

   boolean queueIfNeeded(Object message) {
      // no messages are important enough to queue
      return false;
   }

   /**
    * Hands the queued messages to the sender, oldest first, and drops the ones that have expired.
    * Stops at the first message the sender could not send and keeps it at the head of the queue,
    * so it and everything after it go out in order on the next drain. A message whose send throws
    * is dropped. Holds the lock throughout, so two drains never interleave.
    */
   synchronized void drain(long time, Predicate<Object> sender) {
      while (true) {
         Entry next = queue.pollFirst();
         if (next == null) {
            return;
         }

         if (next.expires < time) {
            log.info("queued message expired, dropping: {}", next.message);
         } else if (!sender.test(next.message)) {
            queue.addFirst(next);
            return;
         }
      }
   }

   private synchronized boolean queue(Object message, long currentTime, boolean valueChange) {
      Entry entry = new Entry(message, currentTime + RETENTION_TIME, valueChange);

      // Remove expired entries from the queue, the entries should
      // be in chronological order, so start at the front of the
      // queue and proceed forward until we find a non-expired
      // message in the queue.
      while (true) {
         Entry next = queue.peekFirst();
         if (next == null) {
            break;
         }

         if (next.expires < currentTime) {
            queue.pollFirst();
         } else {
            break;
         }
      }

      if (queue.size() >= MAX_QUEUE_SIZE && !makeRoom(entry)) {
         log.info("outbound queue full, dropping message: {}", message);
         return false;
      }

      queue.addLast(entry);
      log.info("queued message for later delivery: {}", message);
      return true;
   }

   /**
    * Makes room by dropping the oldest queued value change. With none queued, it drops the new
    * message instead if that is a value change, and otherwise the oldest message. Returns false
    * if the new message is the one to drop.
    */
   private boolean makeRoom(Entry entry) {
      for (Iterator<Entry> it = queue.iterator(); it.hasNext();) {
         Entry next = it.next();
         if (next.valueChange) {
            it.remove();
            log.info("outbound queue full, dropping oldest value change: {}", next.message);
            return true;
         }
      }

      if (entry.valueChange) {
         return false;
      }

      Entry oldest = queue.pollFirst();
      log.info("outbound queue full, dropping oldest message: {}", oldest.message);
      return true;
   }

   private static final class Entry {
      private final long expires;
      private final Object message;
      private final boolean valueChange;

      public Entry(Object message, long expires, boolean valueChange) {
         this.message = message;
         this.expires = expires;
         this.valueChange = valueChange;
      }
   }
}

