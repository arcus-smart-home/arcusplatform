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

import static org.easymock.EasyMock.capture;
import static org.easymock.EasyMock.createMock;
import static org.easymock.EasyMock.expectLastCall;
import static org.easymock.EasyMock.newCapture;
import static org.easymock.EasyMock.replay;
import static org.easymock.EasyMock.verify;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.TimeUnit;

import org.easymock.Capture;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.iris.agent.router.Port;
import com.iris.agent.test.SystemTestCase;
import com.iris.agent.zwave.db.ZWDao;
import com.iris.agent.zwave.events.ZWEventDispatcher;
import com.iris.agent.zwave.events.ZWNodeAddedEvent;
import com.iris.agent.zwave.events.ZWNodeGoneOfflineEvent;
import com.iris.agent.zwave.events.ZWNodeGoneOnlineEvent;
import com.iris.agent.zwave.node.ZWNode;
import com.iris.messages.MessageBody;
import com.iris.protocol.ProtocolMessage;
import com.iris.protocol.control.ControlProtocol;
import com.iris.protocol.control.DeviceOfflineEvent;
import com.iris.protocol.control.DeviceOnlineEvent;

public class ZWaveControllerTest extends SystemTestCase {
   private static final long HOME_ID = 0x12345678L;
   private static final int NODE_ID = 5;
   private static final long HOUR_MS = TimeUnit.HOURS.toMillis(1);

   private ZWNetwork network;
   private Port port;
   private ZWaveController controller;

   @BeforeClass
   public static void startDao() {
      ZWDao.start();
   }

   @AfterClass
   public static void stopDao() {
      ZWDao.shutdown();
   }

   @Before
   public void createController() {
      network = new ZWNetwork();
      port = createMock(Port.class);
      controller = new ZWaveController(network, port);
   }

   @After
   public void removeNetwork() {
      ZWEventDispatcher.INSTANCE.unregister(network);
   }

   @Test
   public void aNodeRemovedBeforeItsOfflineEventIsHandledIsNotReported() {
      // Nothing is sent
      replay(port);

      controller.onZWEvent(new ZWNodeGoneOfflineEvent(NODE_ID));

      verify(port);
   }

   @Test
   public void aNodeRemovedBeforeItsOnlineEventIsHandledIsNotReported() {
      replay(port);

      controller.onZWEvent(new ZWNodeGoneOnlineEvent(NODE_ID));

      verify(port);
   }

   @Test
   public void aNodeThatGoesOfflineIsReported() {
      ZWNode node = addNode();
      Capture<ProtocolMessage> sent = expectSend();

      controller.onZWEvent(new ZWNodeGoneOfflineEvent(NODE_ID));

      verify(port);
      assertEquals(node.getProtocolAddresss(), sent.getValue().getSource());
      assertEquals(DeviceOfflineEvent.MESSAGE_TYPE, body(sent).getMessageType());
   }

   @Test
   public void anOfflineReportCarriesWhenTheNodeWasLastHeardOnTheClockAsItReadsNow() {
      ZWNode node = addNode();
      node.setLastHeard(ZWNode.monotonicMillis() - HOUR_MS);
      Capture<ProtocolMessage> sent = expectSend();

      controller.onZWEvent(new ZWNodeGoneOfflineEvent(NODE_ID));

      long lastContact = ((Number) body(sent).getAttributes().get(DeviceOfflineEvent.ATTR_LAST_CONTACT)).longValue();
      assertTrue(Math.abs(lastContact - (System.currentTimeMillis() - HOUR_MS)) < 1000);
   }

   @Test
   public void aNodeThatComesOnlineIsReported() {
      ZWNode node = addNode();
      Capture<ProtocolMessage> sent = expectSend();

      controller.onZWEvent(new ZWNodeGoneOnlineEvent(NODE_ID));

      verify(port);
      assertEquals(node.getProtocolAddresss(), sent.getValue().getSource());
      assertEquals(DeviceOnlineEvent.MESSAGE_TYPE, body(sent).getMessageType());
   }

   private ZWNode addNode() {
      ZWNode node = ZWNode.builder(NODE_ID).setHomeId(HOME_ID).setOnline(true).build();
      network.onZWEvent(new ZWNodeAddedEvent(node));
      return node;
   }

   private Capture<ProtocolMessage> expectSend() {
      Capture<ProtocolMessage> sent = newCapture();
      port.send(capture(sent));
      expectLastCall();
      replay(port);
      return sent;
   }

   private static MessageBody body(Capture<ProtocolMessage> sent) {
      return sent.getValue().getValue(ControlProtocol.INSTANCE);
   }
}
