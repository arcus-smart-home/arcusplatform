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
package com.iris.agent.zwave.node;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.TimeUnit;

import org.junit.Test;

import com.iris.agent.test.SystemTestCase;

/**
 * setLastCall takes a time on the wall clock, which the node keeps on the
 * monotonic one.
 */
public class ZWNodeTest extends SystemTestCase {
   private static final long HOME_ID = 0x12345678L;
   private static final long HOUR_MS = TimeUnit.HOURS.toMillis(1);
   private static final long DAY_MS = TimeUnit.DAYS.toMillis(1);
   private static final long YEAR_MS = 365 * DAY_MS;

   @Test
   public void aLastCallSetIsTheOneGivenBack() throws Exception {
      ZWNode node = node();
      // Read afresh, the gap between the two clocks is a millisecond out
      // more often than not, so a few tries show whether it's held
      for (int i = 0; i < 50; i++) {
         long wallMs = System.currentTimeMillis() - i * HOUR_MS;
         node.setLastCall(wallMs);
         Thread.sleep(0, 300_000);
         assertEquals(wallMs, node.getLastCall());
      }
      // As the open Z-Wave controller's tests set it
      node.setLastCall(10 * DAY_MS);
      assertEquals(10 * DAY_MS, node.getLastCall());
   }

   @Test
   public void aLastCallSetCountsAsThatLongAgoOnTheMonotonicClock() {
      ZWNode node = node();

      node.setLastCall(System.currentTimeMillis() - HOUR_MS);

      long silence = ZWNode.monotonicMillis() - node.getLastHeard();
      assertTrue("silent for " + silence, Math.abs(silence - HOUR_MS) < 1000);
   }

   @Test
   public void settingTheLastCallClearsTheStrikes() {
      ZWNode node = node();
      node.setStrikes(3);

      node.setLastCall(System.currentTimeMillis());

      assertEquals(0, node.getStrikes());
   }

   @Test
   public void aLastCallOfZeroIsNeverHeardFrom() {
      ZWNode node = node();

      node.setLastCall(0);

      assertEquals(0, node.getLastCall());
      // Past any offline timeout, as the wall clock's 0 was
      long silence = ZWNode.monotonicMillis() - node.getLastHeard();
      assertTrue("silent for " + silence, silence > 50 * YEAR_MS);
   }

   @Test
   public void hearingFromANodeNeverHeardFromGivesItALastCall() {
      ZWNode node = node();
      node.setLastCall(0);
      long before = System.currentTimeMillis();

      node.setLastHeard(ZWNode.monotonicMillis());

      assertTrue(Math.abs(node.getLastCall() - before) < 1000);
   }

   private static ZWNode node() {
      return ZWNode.builder(5).setHomeId(HOME_ID).setOnline(true).build();
   }
}
