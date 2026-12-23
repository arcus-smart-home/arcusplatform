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
package com.iris.agent.zwave;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.iris.agent.test.SystemTestCase;
import com.iris.agent.zwave.db.ZWDao;
import com.iris.agent.zwave.events.ZWEventDispatcher;
import com.iris.agent.zwave.events.ZWNodeAddedEvent;
import com.iris.agent.zwave.events.ZWNodeHeardFromEvent;
import com.iris.agent.zwave.node.ZWNode;

/**
 * The offline check times a node's silence from its last heard, so hearing
 * from a node has to move it, or the node goes offline however often it
 * talks.
 */
public class ZWNetworkHeardFromTest extends SystemTestCase {
   private static final long HOME_ID = 0x12345678L;
   private static final int NODE_ID = 5;
   private static final long HOUR_MS = TimeUnit.HOURS.toMillis(1);

   private ZWNetwork network;

   @BeforeClass
   public static void startDao() {
      ZWDao.start();
   }

   @AfterClass
   public static void stopDao() {
      ZWDao.shutdown();
   }

   @Before
   public void createNetwork() {
      network = new ZWNetwork();
   }

   @After
   public void removeNetwork() {
      ZWEventDispatcher.INSTANCE.unregister(network);
   }

   @Test
   public void hearingFromANodeRestartsItsSilence() {
      ZWNode node = addNode(true);
      node.setLastHeard(ZWNode.monotonicMillis() - HOUR_MS);
      node.setStrikes(2);
      long before = ZWNode.monotonicMillis();

      ZWEventDispatcher.INSTANCE.dispatch(new ZWNodeHeardFromEvent(NODE_ID));

      assertTrue(node.getLastHeard() >= before);
      assertEquals(0, node.getStrikes());
      assertTrue(node.isOnline());
   }

   @Test
   public void hearingFromAnOfflineNodeBringsItBackOnline() {
      ZWNode node = addNode(false);
      node.setLastHeard(0);
      long before = ZWNode.monotonicMillis();

      ZWEventDispatcher.INSTANCE.dispatch(new ZWNodeHeardFromEvent(NODE_ID));

      assertTrue(node.getLastHeard() >= before);
      assertTrue(node.isOnline());
   }

   private ZWNode addNode(boolean online) {
      ZWNode node = ZWNode.builder(NODE_ID).setHomeId(HOME_ID).setOnline(online).build();
      network.onZWEvent(new ZWNodeAddedEvent(node));
      return node;
   }
}
