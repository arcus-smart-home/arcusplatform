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
package com.iris.platform.hubbridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Map;

import org.junit.Test;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.iris.io.json.JSON;
import com.iris.messages.MessageBody;

/**
 * hub-bridge and platform-services are deployed separately, so a heartbeat has to be
 * readable whichever of them is the older one.
 */
public class HeartbeatMessageTest {

   @Test
   public void testAuthorizedHubsSurviveTheWire() {
      MessageBody sent =
            HeartbeatMessage
               .builder()
               .withConnectedHubIds(ImmutableSet.of("HUB-0001", "HUB-0002"))
               .withAuthorizedHubIds(ImmutableSet.of("HUB-0001"))
               .build();

      Map<String, Object> received = overTheWire(sent).getAttributes();

      assertEquals(ImmutableSet.of("HUB-0001", "HUB-0002"), HeartbeatMessage.getConnectedHubIds(received));
      assertTrue(HeartbeatMessage.reportsAuthorizedHubIds(received));
      assertEquals(ImmutableSet.of("HUB-0001"), HeartbeatMessage.getAuthorizedHubIds(received));
   }

   @Test
   public void testNoAuthorizedHubsIsStillAReport() {
      MessageBody sent =
            HeartbeatMessage
               .builder()
               .withConnectedHubIds(ImmutableSet.of("HUB-0001"))
               .withAuthorizedHubIds(ImmutableSet.of())
               .build();

      Map<String, Object> received = overTheWire(sent).getAttributes();

      assertTrue(HeartbeatMessage.reportsAuthorizedHubIds(received));
      assertEquals(ImmutableSet.of(), HeartbeatMessage.getAuthorizedHubIds(received));
   }

   @Test
   public void testOlderBridgeSendsNoAuthorizedHubs() {
      // what a hub-bridge from before the attribute builds
      MessageBody sent = MessageBody.buildMessage(
            HeartbeatMessage.NAME,
            ImmutableMap.of(HeartbeatMessage.ATTR_CONNECTED_HUB_IDS, ImmutableSet.of("HUB-0001"))
      );

      Map<String, Object> received = overTheWire(sent).getAttributes();

      assertEquals(ImmutableSet.of("HUB-0001"), HeartbeatMessage.getConnectedHubIds(received));
      assertFalse(HeartbeatMessage.reportsAuthorizedHubIds(received));
      assertEquals(ImmutableSet.of(), HeartbeatMessage.getAuthorizedHubIds(received));
   }

   @Test
   public void testBuilderLeavesTheAttributeOutUnlessSet() {
      MessageBody sent = HeartbeatMessage.builder().withConnectedHubIds(ImmutableSet.of("HUB-0001")).build();

      assertEquals(ImmutableSet.of(HeartbeatMessage.ATTR_CONNECTED_HUB_IDS), sent.getAttributes().keySet());
      assertEquals(ImmutableSet.of(), HeartbeatMessage.builder(sent).getAuthorizedHubIds());
   }

   @Test
   public void testOlderReceiverReadsTheConnectedHubsAsBefore() {
      MessageBody sent =
            HeartbeatMessage
               .builder()
               .withConnectedHubIds(ImmutableSet.of("HUB-0001", "HUB-0002"))
               .withAuthorizedHubIds(ImmutableSet.of("HUB-0001"))
               .build();

      // all an older platform-services does with a heartbeat: the new attribute is one
      // more entry in the attribute map, which nothing else looks at
      MessageBody received = overTheWire(sent);
      assertEquals(HeartbeatMessage.NAME, received.getMessageType());
      assertEquals(ImmutableSet.of("HUB-0001", "HUB-0002"), HeartbeatMessage.getConnectedHubIds(received.getAttributes()));
   }

   private static MessageBody overTheWire(MessageBody body) {
      return JSON.fromJson(JSON.toJson(body), MessageBody.class);
   }
}
