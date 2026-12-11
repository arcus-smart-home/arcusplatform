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
package com.iris.agent.zigbee.node;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.TimeUnit;

import org.junit.Test;

public class ZBNodeTest {
   private static final long HOUR_MS = TimeUnit.HOURS.toMillis(1);

   @Test
   public void itsLastCallIsWhenItWasLastHeardOnTheClockAsItReadsNow() {
      ZBNode node = ZBNode.builder(5).build();
      node.setLastHeard(ZBNode.monotonicMillis() - HOUR_MS);

      long expected = System.currentTimeMillis() - HOUR_MS;

      assertTrue(Math.abs(node.getLastCall() - expected) < 1000);
   }

   @Test
   public void hearingFromItClearsItsStrikes() {
      ZBNode node = ZBNode.builder(5).build();
      node.setStrikes(3);

      node.setLastHeard(ZBNode.monotonicMillis());

      assertEquals(0, node.getStrikes());
   }
}
