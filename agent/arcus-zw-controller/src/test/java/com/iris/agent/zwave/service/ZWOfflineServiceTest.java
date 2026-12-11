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
package com.iris.agent.zwave.service;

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

import com.iris.agent.test.SystemTestCase;
import com.iris.agent.zwave.code.cmdclass.CmdClasses;
import com.iris.agent.zwave.events.ZWEvent;
import com.iris.agent.zwave.events.ZWEventDispatcher;
import com.iris.agent.zwave.events.ZWEventListener;
import com.iris.agent.zwave.events.ZWNodeGoneOfflineEvent;
import com.iris.agent.zwave.node.ZWNode;
import com.iris.agent.zwave.node.ZWNodeBuilder;

public class ZWOfflineServiceTest extends SystemTestCase {
   private static final long HOME_ID = 0x12345678L;
   private static final long BASE_PERIOD_MS = TimeUnit.SECONDS.toMillis(60);
   private static final long MINUTE_MS = TimeUnit.MINUTES.toMillis(1);
   private static final long HOUR_MS = TimeUnit.HOURS.toMillis(1);
   private static final long DAY_MS = TimeUnit.DAYS.toMillis(1);

   // The monotonic clock
   private long now = 7 * DAY_MS;

   private final List<Runnable> scheduled = new ArrayList<>();
   private final List<Long> delays = new ArrayList<>();
   private final List<Integer> basicGets = new ArrayList<>();
   private final Set<Integer> basicGetFails = new HashSet<>();
   private final List<Integer> reportedOffline = new ArrayList<>();
   private final Set<Integer> reportFails = new HashSet<>();

   // Stands in for ZWaveController, which reports a node offline on the
   // offline check's thread and can throw doing it
   private final ZWEventListener controller = new ZWEventListener() {
      @Override
      public void onZWEvent(ZWEvent event) {
         if (event.getType() == ZWEvent.ZWEventType.GONE_OFFLINE) {
            int nodeId = ((ZWNodeGoneOfflineEvent) event).getNodeId();
            reportedOffline.add(nodeId);
            if (reportFails.contains(nodeId)) {
               throw new NullPointerException("node " + nodeId + " was removed");
            }
         }
      }
   };

   @Before
   public void registerController() {
      ZWEventDispatcher.INSTANCE.register(controller);
   }

   @After
   public void unregisterController() {
      ZWEventDispatcher.INSTANCE.unregister(controller);
   }

   @Test
   public void aCheckThatFailsStillSchedulesTheNextOne() {
      ZWNode sensor = sleepingNode(5);
      AtomicBoolean networkMissing = new AtomicBoolean();
      ZWOfflineService offline = service(() -> {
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
      assertEquals(Arrays.asList(5), reportedOffline);
      assertEquals(1, scheduled.size());
   }

   @Test
   public void aSleepingNodeThatFailsToGoOfflineDoesNotStopTheOthers() {
      ZWNode first = sleepingNode(5);
      ZWNode failing = sleepingNode(6);
      ZWNode last = sleepingNode(7);
      ZWOfflineService offline = service(() -> Arrays.asList(first, failing, last));
      offline.start();
      passes(2 * HOUR_MS);
      reportFails.add(6);

      runScheduled();

      assertEquals(Arrays.asList(5, 6, 7), reportedOffline);
      assertFalse(first.isOnline());
      assertTrue(failing.isOnline());
      assertFalse(last.isOnline());
      assertEquals(1, scheduled.size());
   }

   @Test
   public void aListeningNodeThatFailsToGoOfflineDoesNotStopTheOthers() {
      ZWNode first = listeningNode(5);
      ZWNode failing = listeningNode(6);
      ZWNode last = listeningNode(7);
      ZWOfflineService offline = service(() -> Arrays.asList(first, failing, last));
      offline.start();
      passes(2 * HOUR_MS);
      outOfStrikes(first, failing, last);
      reportFails.add(6);

      runScheduled();

      assertEquals(Arrays.asList(5, 6, 7), reportedOffline);
      assertEquals(Arrays.asList(5, 6, 7), basicGets);
      assertFalse(first.isOnline());
      assertTrue(failing.isOnline());
      assertFalse(last.isOnline());
      assertEquals(1, scheduled.size());
   }

   @Test
   public void aBasicGetThatFailsDoesNotStopTheOthers() {
      ZWNode first = listeningNode(5);
      ZWNode failing = listeningNode(6);
      ZWNode last = listeningNode(7);
      ZWOfflineService offline = service(() -> Arrays.asList(first, failing, last));
      offline.start();
      passes(2 * HOUR_MS);
      basicGetFails.add(6);

      runScheduled();

      assertEquals(Arrays.asList(5, 6, 7), basicGets);
      assertEquals(1, scheduled.size());
   }

   @Test
   public void aNodeThatFailsToGoOfflineIsTriedAgainOnTheNextCheck() {
      ZWNode sensor = sleepingNode(5);
      ZWOfflineService offline = service(() -> Arrays.asList(sensor));
      offline.start();
      passes(2 * HOUR_MS);
      reportFails.add(5);

      runScheduled();

      assertEquals(Arrays.asList(5), reportedOffline);
      assertTrue(sensor.isOnline());

      reportFails.clear();
      runScheduled();

      assertEquals(Arrays.asList(5, 5), reportedOffline);
      assertFalse(sensor.isOnline());
   }

   @Test
   public void aStepForwardOfTheHubsClockTakesNothingOffline() {
      ZWNode sensor = sleepingNode(5);
      ZWNode plug = listeningNode(6);
      ZWOfflineService offline = service(() -> Arrays.asList(sensor, plug));
      offline.start();
      passes(MINUTE_MS);
      // NTP steps the clock forward a day: to the check, that is the same as each
      // node's wall-clock last call being a day older
      wallClockSteps(DAY_MS, sensor, plug);

      runScheduled();

      assertTrue(sensor.isOnline());
      assertTrue(plug.isOnline());
      assertTrue(reportedOffline.isEmpty());
      assertTrue(basicGets.isEmpty());
   }

   @Test
   public void aStepBackOfTheHubsClockDoesNotHideASilentNode() {
      ZWNode sensor = sleepingNode(5);
      ZWOfflineService offline = service(() -> Arrays.asList(sensor));
      offline.start();
      passes(2 * HOUR_MS);
      wallClockSteps(-2 * HOUR_MS, sensor);

      runScheduled();

      assertFalse(sensor.isOnline());
      assertEquals(Arrays.asList(5), reportedOffline);
   }

   private ZWOfflineService service(Supplier<Collection<ZWNode>> nodes) {
      return new ZWOfflineService(nodes,
            nodeId -> {
               basicGets.add(nodeId);
               if (basicGetFails.contains(nodeId)) {
                  throw new IllegalStateException("no client for node " + nodeId);
               }
            },
            (task, delayMs) -> {
               scheduled.add(task);
               delays.add(delayMs);
            },
            () -> now);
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

   private static void wallClockSteps(long ms, ZWNode... nodes) {
      for (ZWNode n : nodes) {
         n.setLastCall(n.getLastCall() - ms);
      }
   }

   private static void outOfStrikes(ZWNode... nodes) {
      for (ZWNode n : nodes) {
         n.setStrikes(3);
      }
   }

   private static ZWNode sleepingNode(int nodeId) {
      return builder(nodeId).addCmdClass(CmdClasses.WAKEUP_COMMAND_CLASS_ID).build();
   }

   private static ZWNode listeningNode(int nodeId) {
      return builder(nodeId).build();
   }

   private static ZWNodeBuilder builder(int nodeId) {
      return ZWNode.builder(nodeId).setHomeId(HOME_ID).setOnline(true);
   }
}
