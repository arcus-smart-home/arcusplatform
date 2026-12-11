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
import static org.junit.Assert.assertTrue;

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
   private static final long MINUTE_MS = TimeUnit.MINUTES.toMillis(1);
   private static final long HOUR_MS = TimeUnit.HOURS.toMillis(1);
   private static final long DAY_MS = TimeUnit.DAYS.toMillis(1);
   // Receiver on when idle
   private static final int LISTENS = 0x08;

   // The monotonic clock, starting where ZBNode's is, since a new node reads it
   private long now = ZBNode.monotonicMillis();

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
      passes(2 * HOUR_MS);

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
      passes(2 * HOUR_MS);
      reportFails.add(6L);

      runScheduled();

      assertEquals(Arrays.asList(5L, 6L, 7L), reportedOffline);
      assertFalse(first.isOnline());
      assertTrue(failing.isOnline());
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
      passes(2 * HOUR_MS);
      reportFails.add(6L);

      // Queued on the first check, then a strike on each check after it,
      // until there are more than two
      for (int i = 0; i < 4; i++) {
         runScheduled();
      }

      assertEquals(Arrays.asList(5L, 6L, 7L), reportedOffline);
      assertFalse(first.isOnline());
      assertTrue(failing.isOnline());
      assertFalse(last.isOnline());
      assertEquals(1, scheduled.size());
   }

   @Test
   public void aDevicePairedAfterTheChecksStartIsTimedFromWhenItWasPaired() {
      List<ZBNode> nodes = new ArrayList<>();
      ZBOfflineService offline = service(() -> nodes);
      offline.start();
      // Paired after start() set every node's last heard, and not heard
      // from since its node was made
      ZBNode sensor = sleepyNode(5);
      nodes.add(sensor);
      passes(MINUTE_MS);

      runScheduled();

      assertTrue(sensor.isOnline());
      assertTrue(reportedOffline.isEmpty());
   }

   @Test
   public void aDeviceThatFailsToGoOfflineIsTriedAgainOnTheNextCheck() {
      ZBNode sensor = sleepyNode(5);
      ZBOfflineService offline = service(() -> Arrays.asList(sensor));
      offline.start();
      passes(2 * HOUR_MS);
      reportFails.add(5L);

      runScheduled();

      assertEquals(Arrays.asList(5L), reportedOffline);
      assertTrue(sensor.isOnline());

      reportFails.clear();
      runScheduled();

      assertEquals(Arrays.asList(5L, 5L), reportedOffline);
      assertFalse(sensor.isOnline());
   }

   @Test
   public void aStepForwardOfTheHubsClockTakesNothingOffline() {
      ZBNode sensor = sleepyNode(5);
      ZBNode plug = listeningNode(6);
      ZBOfflineService offline = service(() -> Arrays.asList(sensor, plug));
      offline.start();
      passes(MINUTE_MS);
      // NTP steps the clock forward a day: to the check, that is the same as each
      // device's wall-clock last call being a day older
      wallClockSteps(DAY_MS, sensor, plug);

      for (int i = 0; i < 4; i++) {
         runScheduled();
      }

      assertTrue(sensor.isOnline());
      assertTrue(plug.isOnline());
      assertTrue(reportedOffline.isEmpty());
   }

   @Test
   public void aStepBackOfTheHubsClockDoesNotHideASilentDevice() {
      ZBNode sensor = sleepyNode(5);
      ZBOfflineService offline = service(() -> Arrays.asList(sensor));
      offline.start();
      passes(2 * HOUR_MS);
      wallClockSteps(-2 * HOUR_MS, sensor);

      runScheduled();

      assertFalse(sensor.isOnline());
      assertEquals(Arrays.asList(5L), reportedOffline);
   }

   private ZBOfflineService service(Supplier<Collection<ZBNode>> nodes) {
      return new ZBOfflineService(nodes, (task, delayMs) -> {
         scheduled.add(task);
         delays.add(delayMs);
      }, () -> now);
   }

   // Runs the one task waiting, as the scheduler would once its delay passed
   private void runScheduled() {
      assertEquals(1, scheduled.size());
      Runnable task = scheduled.remove(0);
      delays.remove(0);
      task.run();
   }

   private void passes(long ms) {
      now += ms;
   }

   private static void wallClockSteps(long ms, ZBNode... nodes) {
      for (ZBNode n : nodes) {
         n.setLastCall(n.getLastCall() - ms);
      }
   }

   private static ZBNode sleepyNode(long ieeeAddr) {
      return ZBNode.builder(ieeeAddr).setOnline(true).build();
   }

   private static ZBNode listeningNode(long ieeeAddr) {
      return ZBNode.builder(ieeeAddr).setOnline(true).setMacCapabilityFlags(LISTENS).build();
   }
}
