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
package com.iris.hubcom.server.session;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;

import org.junit.Before;
import org.junit.Test;

import com.google.common.collect.ImmutableSet;
import com.google.inject.Inject;
import com.google.inject.Provides;
import com.iris.bootstrap.ServiceLocator;
import com.iris.bridge.server.client.ClientFactory;
import com.iris.bridge.server.session.Session;
import com.iris.bridge.server.session.SessionListener;
import com.iris.core.dao.HubDAO;
import com.iris.core.messaging.memory.InMemoryIntraServiceMessageBus;
import com.iris.core.messaging.memory.InMemoryMessageModule;
import com.iris.messages.PlatformMessage;
import com.iris.platform.hubbridge.HeartbeatMessage;
import com.iris.platform.partition.PartitionConfig;
import com.iris.platform.partition.Partitioner;
import com.iris.platform.partition.simple.SimplePartitionModule;
import com.iris.test.IrisMockTestCase;
import com.iris.test.Mocks;
import com.iris.test.Modules;

@Modules({ InMemoryMessageModule.class, SimplePartitionModule.class, HubAuthModule.class })
@Mocks({HubDAO.class})
public class TestHubSessionRegistry extends IrisMockTestCase {

   @Provides
   public PartitionConfig partitionConfig() {
      PartitionConfig config = new PartitionConfig();
      config.setMemberId(0);
      config.setMembers(1);
      config.setPartitions(9);
      return config;
   }

   // unit under test
   HubSessionRegistry registry;

   @Inject Partitioner partitioner;
   @Inject InMemoryIntraServiceMessageBus intraServiceBus;

   private int hubsPerPartition = 8; // 8 hubs per partition
   private List<Set<String>> hubIdsByPartition;

   @Before
   public void stageHubs() {
      // don't inject so that start doesn't get called
      ClientFactory cf = ServiceLocator.getInstance(ClientFactory.class);
      Set<SessionListener> listeners = ImmutableSet.copyOf(ServiceLocator.getInstancesOf(SessionListener.class));
      this.registry = new HubSessionRegistry(cf, listeners, partitioner, intraServiceBus);

      int partitions = partitioner.getPartitionCount();
      int count = hubsPerPartition * partitions;
      hubIdsByPartition = new ArrayList<Set<String>>(partitions);
      for(int i=0; i<partitions; i++) {
         hubIdsByPartition.add(new HashSet<>());
      }
      for(int i=0; i<count; i++) {
         HubSession session = new HubSession(registry, null, null, new HubClientToken(String.format("AAA-%04d", i)));
         session.setPartition(partitioner.getPartitionForHubId(session.getHubId()));
         hubIdsByPartition.get(i % partitions).add(session.getHubId());
         registry.putSession(session);
      }
   }

   @Test
   public void testHeartbeat() throws Exception {
      List<PlatformMessage> messages = new ArrayList<>();

      registry.heartbeat();
      messages = takeHeartbeats(4);
      assertEquals(4, messages.size());
      assertEquals(hubIdsByPartition.get(0), HeartbeatMessage.getConnectedHubIds(messages.get(0).getValue().getAttributes()));
      assertEquals(hubIdsByPartition.get(1), HeartbeatMessage.getConnectedHubIds(messages.get(1).getValue().getAttributes()));
      assertEquals(hubIdsByPartition.get(2), HeartbeatMessage.getConnectedHubIds(messages.get(2).getValue().getAttributes()));
      assertEquals(hubIdsByPartition.get(3), HeartbeatMessage.getConnectedHubIds(messages.get(3).getValue().getAttributes()));
      messages.clear();

      registry.heartbeat();
      messages = takeHeartbeats(4);
      assertEquals(4, messages.size());
      assertEquals(hubIdsByPartition.get(4), HeartbeatMessage.getConnectedHubIds(messages.get(0).getValue().getAttributes()));
      assertEquals(hubIdsByPartition.get(5), HeartbeatMessage.getConnectedHubIds(messages.get(1).getValue().getAttributes()));
      assertEquals(hubIdsByPartition.get(6), HeartbeatMessage.getConnectedHubIds(messages.get(2).getValue().getAttributes()));
      assertEquals(hubIdsByPartition.get(7), HeartbeatMessage.getConnectedHubIds(messages.get(3).getValue().getAttributes()));
      messages.clear();

      registry.heartbeat();
      messages = takeHeartbeats(4);
      assertEquals(4, messages.size());
      assertEquals(hubIdsByPartition.get(8), HeartbeatMessage.getConnectedHubIds(messages.get(0).getValue().getAttributes()));
      assertEquals(hubIdsByPartition.get(0), HeartbeatMessage.getConnectedHubIds(messages.get(1).getValue().getAttributes()));
      assertEquals(hubIdsByPartition.get(1), HeartbeatMessage.getConnectedHubIds(messages.get(2).getValue().getAttributes()));
      assertEquals(hubIdsByPartition.get(2), HeartbeatMessage.getConnectedHubIds(messages.get(3).getValue().getAttributes()));
      messages.clear();

      registry.heartbeat();
      messages = takeHeartbeats(4);
      assertEquals(4, messages.size());
      assertEquals(hubIdsByPartition.get(3), HeartbeatMessage.getConnectedHubIds(messages.get(0).getValue().getAttributes()));
      assertEquals(hubIdsByPartition.get(4), HeartbeatMessage.getConnectedHubIds(messages.get(1).getValue().getAttributes()));
      assertEquals(hubIdsByPartition.get(5), HeartbeatMessage.getConnectedHubIds(messages.get(2).getValue().getAttributes()));
      assertEquals(hubIdsByPartition.get(6), HeartbeatMessage.getConnectedHubIds(messages.get(3).getValue().getAttributes()));
      messages.clear();

      registry.heartbeat();
      messages = takeHeartbeats(4);
      assertEquals(4, messages.size());
      assertEquals(hubIdsByPartition.get(7), HeartbeatMessage.getConnectedHubIds(messages.get(0).getValue().getAttributes()));
      assertEquals(hubIdsByPartition.get(8), HeartbeatMessage.getConnectedHubIds(messages.get(1).getValue().getAttributes()));
      assertEquals(hubIdsByPartition.get(0), HeartbeatMessage.getConnectedHubIds(messages.get(2).getValue().getAttributes()));
      assertEquals(hubIdsByPartition.get(1), HeartbeatMessage.getConnectedHubIds(messages.get(3).getValue().getAttributes()));
      messages.clear();
   }

   @Test
   public void testHeartbeatSaysWhichHubsAreAuthorized() throws Exception {
      // sessions start out CONNECTED: an empty set is sent, not no attribute
      registry.heartbeat();
      for(PlatformMessage message: takeHeartbeats(4)) {
         Map<String, Object> attributes = message.getValue().getAttributes();
         assertTrue(HeartbeatMessage.reportsAuthorizedHubIds(attributes));
         assertEquals(ImmutableSet.of(), HeartbeatMessage.getAuthorizedHubIds(attributes));
      }

      // skip to the heartbeat that starts at partition 0 again (9 partitions, 4 a time)
      for(int i=0; i<8; i++) {
         registry.heartbeat();
         takeHeartbeats(4);
      }

      Set<String> authorized = new HashSet<>();
      HubSession.State[] states = HubSession.State.values();
      int i = 0;
      for(Session session: registry.getSessions()) {
         HubSession hs = (HubSession) session;
         hs.setState(states[i++ % states.length]);
         if(hs.getState() == HubSession.State.AUTHORIZED) {
            authorized.add(hs.getHubId());
         }
      }

      registry.heartbeat();
      List<PlatformMessage> messages = takeHeartbeats(4);
      for(int partition=0; partition<4; partition++) {
         Map<String, Object> attributes = messages.get(partition).getValue().getAttributes();
         Set<String> expected = new HashSet<>(hubIdsByPartition.get(partition));
         // every session is still listed as connected
         assertEquals(expected, HeartbeatMessage.getConnectedHubIds(attributes));
         expected.retainAll(authorized);
         assertFalse(expected.isEmpty());
         assertEquals(expected, HeartbeatMessage.getAuthorizedHubIds(attributes));
      }
   }

   @Test
   public void testAuthorizedHubsAreBatchedWithTheirConnectedHubs() throws Exception {
      Field batchSize = HubSessionRegistry.class.getDeclaredField("batchSize");
      batchSize.setAccessible(true);
      batchSize.setInt(registry, 2);

      Set<String> authorized = new HashSet<>();
      int i = 0;
      for(Session session: registry.getSessions()) {
         HubSession hs = (HubSession) session;
         if(i++ % 2 == 0) {
            hs.setState(HubSession.State.AUTHORIZED);
            authorized.add(hs.getHubId());
         }
      }

      registry.heartbeat();

      Set<String> connectedSeen = new HashSet<>();
      Set<String> authorizedSeen = new HashSet<>();
      int messages = 0;
      for(PlatformMessage message = intraServiceBus.poll(); message != null; message = intraServiceBus.poll()) {
         messages++;
         Map<String, Object> attributes = message.getValue().getAttributes();
         Set<String> connectedIds = HeartbeatMessage.getConnectedHubIds(attributes);
         Set<String> authorizedIds = HeartbeatMessage.getAuthorizedHubIds(attributes);
         // never an authorized hub in one message and its connection in another
         assertTrue(connectedIds.containsAll(authorizedIds));
         for(String hubId: connectedIds) {
            assertEquals(hubId, authorized.contains(hubId), authorizedIds.contains(hubId));
         }
         connectedSeen.addAll(connectedIds);
         authorizedSeen.addAll(authorizedIds);
      }

      // 8 hubs in each of 4 partitions, split up
      assertTrue("messages: " + messages, messages > 4);
      Set<String> expected = new HashSet<>();
      for(int partition=0; partition<4; partition++) {
         expected.addAll(hubIdsByPartition.get(partition));
      }
      assertEquals(expected, connectedSeen);
      expected.retainAll(authorized);
      assertEquals(expected, authorizedSeen);
   }

   private List<PlatformMessage> takeHeartbeats(int count) throws InterruptedException, TimeoutException {
      List<PlatformMessage> messages = new ArrayList<>(count);
      for(int i=0; i<count; i++) {
         messages.add(takeHeartbeat());
      }
      assertNull(intraServiceBus.poll());
      return messages;
   }

   private PlatformMessage takeHeartbeat() throws InterruptedException, TimeoutException {
      // TODO need a way to verify the partition
      PlatformMessage message = intraServiceBus.take();
      assertEquals(HeartbeatMessage.NAME, message.getMessageType());
      assertEquals(hubsPerPartition, HeartbeatMessage.getConnectedHubIds(message.getValue().getAttributes()).size());
      return message;
   }
}

