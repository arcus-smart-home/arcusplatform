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
package com.iris.agent.zigbee;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.iris.agent.test.SystemTestCase;
import com.iris.agent.zigbee.db.ZBDao;
import com.iris.agent.zigbee.events.ZBEventDispatcher;
import com.iris.agent.zigbee.events.ZBNodeHeardFromEvent;
import com.iris.agent.zigbee.node.ZBNode;

/**
 * The offline check times a device's silence from its last heard, so hearing
 * from a device has to move it, or the device goes offline however often it
 * talks.
 */
public class ZBNetworkHeardFromTest extends SystemTestCase {
   private static final long IEEE = 0x00124B0001020304L;
   private static final long HOUR_MS = TimeUnit.HOURS.toMillis(1);

   private ZBNetwork network;

   @BeforeClass
   public static void startDao() {
      ZBDao.start();
   }

   @AfterClass
   public static void stopDao() {
      ZBDao.shutdown();
   }

   @Before
   public void createNetwork() {
      network = new ZBNetwork();
   }

   @After
   public void removeNetwork() {
      ZBEventDispatcher.INSTANCE.unregister(network);
   }

   @Test
   public void hearingFromADeviceRestartsItsSilence() {
      ZBNode node = addNode(true);
      node.setLastHeard(ZBNode.monotonicMillis() - HOUR_MS);
      node.setStrikes(2);
      long before = ZBNode.monotonicMillis();

      ZBEventDispatcher.INSTANCE.dispatch(new ZBNodeHeardFromEvent(IEEE));

      assertTrue(node.getLastHeard() >= before);
      assertEquals(0, node.getStrikes());
      assertTrue(node.isOnline());
   }

   @Test
   public void hearingFromAnOfflineDeviceBringsItBackOnline() {
      ZBNode node = addNode(false);
      node.setLastHeard(0);
      long before = ZBNode.monotonicMillis();

      ZBEventDispatcher.INSTANCE.dispatch(new ZBNodeHeardFromEvent(IEEE));

      assertTrue(node.getLastHeard() >= before);
      assertTrue(node.isOnline());
   }

   private ZBNode addNode(boolean online) {
      ZBNode node = ZBNode.builder(IEEE).setOnline(online).build();
      network.saveNode(node);
      return node;
   }
}
