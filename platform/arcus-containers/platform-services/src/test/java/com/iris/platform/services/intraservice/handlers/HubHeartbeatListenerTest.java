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
package com.iris.platform.services.intraservice.handlers;

import java.util.Date;

import org.easymock.EasyMock;
import org.junit.Before;
import org.junit.Test;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.iris.core.platform.IntraServiceMessageBus;
import com.iris.messages.MessageBody;
import com.iris.messages.address.Address;
import com.iris.platform.hubbridge.HeartbeatMessage;
import com.iris.platform.partition.Partitioner;
import com.iris.platform.services.hub.HubRegistry;

public class HubHeartbeatListenerTest {
   private static final Address BRIDGE = Address.fromString("CLNT:hub-bridge:0");
   private static final Date SENT_AT = new Date(5_000_000L);

   private HubRegistry registry;
   private HubHeartbeatListener listener;

   @Before
   public void setUp() {
      registry = EasyMock.createStrictMock(HubRegistry.class);
      listener = new HubHeartbeatListener(EasyMock.createNiceMock(IntraServiceMessageBus.class), registry, EasyMock.createNiceMock(Partitioner.class));
   }

   @Test
   public void testHeartbeatSaysWhichHubsAreAuthorized() {
      registry.online("HUB-0001", 3, "0", true, SENT_AT.getTime());
      registry.online("HUB-0002", 3, "0", false, SENT_AT.getTime());
      EasyMock.replay(registry);

      MessageBody heartbeat =
            HeartbeatMessage
               .builder()
               // ordered, for the strict mock
               .withConnectedHubIds(ImmutableSet.of("HUB-0001", "HUB-0002"))
               .withAuthorizedHubIds(ImmutableSet.of("HUB-0001"))
               .build();
      listener.onHeartbeat(3, BRIDGE, SENT_AT, heartbeat);

      EasyMock.verify(registry);
   }

   @Test
   public void testHeartbeatFromAnOlderBridgeSaysNothingAboutAuthorization() {
      // not online(..., false, ...): a hub isn't known to be unauthorized
      registry.online("HUB-0001", 3, "0");
      EasyMock.replay(registry);

      // exactly what a hub-bridge from before the attribute sends
      MessageBody heartbeat = MessageBody.buildMessage(
            HeartbeatMessage.NAME,
            ImmutableMap.of(HeartbeatMessage.ATTR_CONNECTED_HUB_IDS, ImmutableSet.of("HUB-0001"))
      );
      listener.onHeartbeat(3, BRIDGE, SENT_AT, heartbeat);

      EasyMock.verify(registry);
   }
}
