/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * Copyright 2019 Arcus Project
 *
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

package com.iris.agent.zigbee.service;

import java.util.Collection;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.iris.agent.zigbee.ZBServices;
import com.iris.agent.zigbee.node.ZBNode;
import com.iris.agent.zigbee.util.ZBConfig;
import com.iris.agent.zigbee.util.ZBScheduler;

/**
 * Marks devices offline once they've been quiet for longer than their offline
 * timeout, measured on a monotonic clock so a change of the hub's time
 * doesn't count as silence. Each check schedules the next, and nothing else
 * does, so the next is scheduled even when a check fails, and a device that
 * fails is skipped rather than ending the check.
 */
public class ZBOfflineService {
   private static final Logger logger = LoggerFactory.getLogger(ZBOfflineService.class);

   interface Scheduler {
      void schedule(Runnable task, long delayMs);
   }

   private final Queue<ZBNode> offlineCheckQueue = new ConcurrentLinkedQueue<>();
   private final Supplier<Collection<ZBNode>> nodes;
   private final Scheduler scheduler;
   // Monotonic: silences are timed on it (ZBNode.getLastHeard)
   private final LongSupplier clock;
   private long minimumOfflineTimeout = ZBConfig.getMinimumOfflineTimeoutInSecs() * 1000L;

   public ZBOfflineService() {
      this(() -> ZBServices.INSTANCE.getNetwork().getNodes(),
            (task, delayMs) -> ZBScheduler.INSTANCE.startProcess(task, delayMs, TimeUnit.MILLISECONDS),
            ZBNode::monotonicMillis);
   }

   ZBOfflineService(Supplier<Collection<ZBNode>> nodes, Scheduler scheduler, LongSupplier clock) {
      this.nodes = nodes;
      this.scheduler = scheduler;
      this.clock = clock;
   }

   public void start() {
      scheduler.schedule(new ZBOfflineTask(), ZBConfig.getBaseOfflineCheckPeriodInSecs() * 1000L);
      long currentTime = clock.getAsLong();
      long wallTime = System.currentTimeMillis();
      nodes.get().forEach(n -> {
         n.setLastHeard(n.isOnline() ? currentTime : 0L);
         n.setLastCall(n.isOnline() ? wallTime : 0L);
      });
   }

   private void addToOfflineCheckQueue(ZBNode n) {
      if (!offlineCheckQueue.contains(n)) {
         offlineCheckQueue.add(n);
      }
   }

   // Telling the platform happens on this thread, and a device removed
   // meanwhile or a failed send must not stop the others. A device that
   // fails stays online, so the next check tries it again.
   private void markOffline(ZBNode n) {
      try {
         n.setOnline(false);
      } catch (Exception ex) {
         logger.warn("Could not mark ZigBee device IEEE={} offline", String.format("%016X", n.getIeeeAddr()), ex);
      }
   }

   private class ZBOfflineTask implements Runnable {
      @Override
      public void run() {
         long nextCheckDelayInMillis = ZBConfig.getBaseOfflineCheckPeriodInSecs() * 1000L;
         try {
            nextCheckDelayInMillis = check();
         } catch (Exception ex) {
            logger.error("ZigBee offline check failed", ex);
         } finally {
            // Part 5: Schedule next check; this task is the only thing that keeps it going
            scheduler.schedule(new ZBOfflineTask(), nextCheckDelayInMillis);
         }
      }

      private long check() {
         // Part 1: Increment strikes for queued nodes
         offlineCheckQueue.forEach(n -> n.setStrikes(n.getStrikes() + 1));

         // Part 2: Scan all nodes for offline candidates
         long currentTime = clock.getAsLong();
         offlineCheckQueue.clear();

         nodes.get().forEach(n -> {
            if (n.isOnline()) {
               long offlineTimeout = Math.max(minimumOfflineTimeout, n.getOfflineTimeout() * 1000L);
               if ((currentTime - n.getLastHeard()) > offlineTimeout) {
                  if (n.isSleepyDevice()) {
                     markOffline(n);
                  } else {
                     addToOfflineCheckQueue(n);
                  }
               }
            } else {
               if (!n.isSleepyDevice()) {
                  addToOfflineCheckQueue(n);
               }
            }
         });

         // Part 3: Adapt timing based on queue size
         int queueSize = offlineCheckQueue.size();
         long nextCheckDelayInMillis = (ZBConfig.getBaseOfflineCheckPeriodInSecs() * 1000L)
               + Math.max(0, (queueSize - ZBConfig.getIncreaseFloor()) * ZBConfig.getMeteringIncreaseInMillis());
         minimumOfflineTimeout = (ZBConfig.getMinimumOfflineTimeoutInSecs() * 1000L)
               + (long)(queueSize - ZBConfig.getIncreaseFloor()) * ZBConfig.getMinimumOfflineTimeoutIncreaseInMillis();

         // Part 4: Check strikes and mark offline
         offlineCheckQueue.forEach(n -> {
            if (n.getStrikes() > ZBConfig.getNumberOfStrikesBeforeDeviceGoesOffline()) {
               markOffline(n);
            }
         });

         return nextCheckDelayInMillis;
      }
   }
}
