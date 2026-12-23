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
package com.iris.metrics;

import static org.junit.Assert.assertEquals;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import org.junit.Test;

/**
 * The names are what hubs already in the field send and what the hub bridge
 * accepts, so they are spelled out here rather than taken from the constants.
 */
public class IrisHubMetricsTest {

   @Test
   public void testFastNames() {
      assertEquals(
         setOf(
            "hub.system.mem.free",
            "hub.system.load.15min",
            "hub.system.cpu.user",
            "hub.system.cpu.system",
            "hub.system.cpu.iowait",
            "hub.system.cpu.idle"
         ),
         IrisHubMetrics.HUB_METRIC_FAST_NAMES
      );
   }

   @Test
   public void testMediumNames() {
      assertEquals(
         setOf("hub.system.net.pri.inerr", "hub.system.net.pri.outerr"),
         IrisHubMetrics.HUB_METRIC_MEDIUM_NAMES
      );
   }

   @Test
   public void testSlowNames() {
      assertEquals(setOf("hub.system.disk.data.free"), IrisHubMetrics.HUB_METRIC_SLOW_NAMES);
   }

   private static Set<String> setOf(String... names) {
      Set<String> set = new HashSet<>();
      Collections.addAll(set, names);
      return set;
   }
}
