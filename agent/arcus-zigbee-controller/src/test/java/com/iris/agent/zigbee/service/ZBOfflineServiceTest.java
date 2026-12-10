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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.iris.agent.zigbee.events.ZBEvent;
import com.iris.agent.zigbee.events.ZBEventDispatcher;
import com.iris.agent.zigbee.events.ZBEventListener;
import com.iris.agent.zigbee.events.ZBNodeGoneOfflineEvent;
import com.iris.agent.zigbee.node.ZBNode;

public class ZBOfflineServiceTest {
   private static final long BASE_PERIOD_MS = TimeUnit.SECONDS.toMillis(60);
   private static final long HOUR_MS = TimeUnit.HOURS.toMillis(1);
   // Receiver on when idle
   private static final int LISTENS = 0x08;

   private final List<Runnable> scheduled = new ArrayList<>();
   private final List<Long> delays = new ArrayList<>();
   private final List<Long> reportedOffline = new ArrayList<>();
   private final Set<Long> reportFails = new HashSet<>();

   // Stands in for ZigbeeController, which reports a device offline on the
   // offline check's thread and can throw doing it
   private final ZBEventListener controller = new ZBEventListener() {
      @Override
      public void onZBEvent(ZBEvent event) {
         if (event.getType() == ZBEvent.ZBEventType.GONE_OFFLINE) {
            long ieeeAddr = ((ZBNodeGoneOfflineEvent) event).getIeeeAddr();
            reportedOffline.add(ieeeAddr);
            if (reportFails.contains(ieeeAddr)) {
               throw new IllegalStateException("port closed");
            }
         }
      }
   };

   @Before
   public void registerController() {
      ZBEventDispatcher.INSTANCE.register(controller);
   }

   @After
   public void unregisterController() {
      ZBEventDispatcher.INSTANCE.unregister(controller);
   }

   @Test
   public void aCheckThatFailsStillSchedulesTheNextOne() {
      ZBNode sensor = sleepyNode(5);
      AtomicBoolean networkMissing = new AtomicBoolean();
      ZBOfflineService offline = service(() -> {
         if (networkMissing.get()) {
            throw new IllegalStateException("network not ready");
         }
         return Arrays.asList(sensor);
      });
      offline.start();
      quiet(sensor);

      networkMissing.set(true);
      runScheduled();

      assertEquals(1, scheduled.size());
      assertEquals(Long.valueOf(BASE_PERIOD_MS), delays.get(0));

      networkMissing.set(false);
      runScheduled();

      assertFalse(sensor.isOnline());
      assertEquals(Arrays.asList(5L), reportedOffline);
      assertEquals(1, scheduled.size());
   }

   @Test
   public void aSleepyDeviceThatFailsToGoOfflineDoesNotStopTheOthers() {
      ZBNode first = sleepyNode(5);
      ZBNode failing = sleepyNode(6);
      ZBNode last = sleepyNode(7);
      ZBOfflineService offline = service(() -> Arrays.asList(first, failing, last));
      offline.start();
      quiet(first, failing, last);
      reportFails.add(6L);

      runScheduled();

      assertEquals(Arrays.asList(5L, 6L, 7L), reportedOffline);
      assertFalse(first.isOnline());
      assertFalse(last.isOnline());
      assertEquals(1, scheduled.size());
   }

   @Test
   public void aListeningDeviceThatFailsToGoOfflineDoesNotStopTheOthers() {
      ZBNode first = listeningNode(5);
      ZBNode failing = listeningNode(6);
      ZBNode last = listeningNode(7);
      ZBOfflineService offline = service(() -> Arrays.asList(first, failing, last));
      offline.start();
      quiet(first, failing, last);
      reportFails.add(6L);

      // Queued on the first check, then a strike on each check after it,
      // until there are more than two
      for (int i = 0; i < 4; i++) {
         runScheduled();
      }

      assertEquals(Arrays.asList(5L, 6L, 7L), reportedOffline);
      assertFalse(first.isOnline());
      assertFalse(last.isOnline());
      assertEquals(1, scheduled.size());
   }

   private ZBOfflineService service(Supplier<Collection<ZBNode>> nodes) {
      return new ZBOfflineService(nodes, (task, delayMs) -> {
         scheduled.add(task);
         delays.add(delayMs);
      });
   }

   // Runs the one task waiting, as the scheduler would once its delay passed
   private void runScheduled() {
      assertEquals(1, scheduled.size());
      Runnable task = scheduled.remove(0);
      delays.remove(0);
      task.run();
   }

   private static void quiet(ZBNode... nodes) {
      for (ZBNode n : nodes) {
         n.setLastCall(System.currentTimeMillis() - 2 * HOUR_MS);
      }
   }

   private static ZBNode sleepyNode(long ieeeAddr) {
      return ZBNode.builder(ieeeAddr).setOnline(true).build();
   }

   private static ZBNode listeningNode(long ieeeAddr) {
      return ZBNode.builder(ieeeAddr).setOnline(true).setMacCapabilityFlags(LISTENS).build();
   }
}
