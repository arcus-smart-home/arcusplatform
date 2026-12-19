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

import static org.easymock.EasyMock.capture;
import static org.easymock.EasyMock.createNiceMock;
import static org.easymock.EasyMock.expect;
import static org.easymock.EasyMock.expectLastCall;
import static org.easymock.EasyMock.replay;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.easymock.Capture;
import org.easymock.CaptureType;
import org.easymock.EasyMock;
import org.junit.Before;
import org.junit.Test;

import com.google.common.base.Predicates;
import com.iris.bridge.bus.PlatformBusService;
import com.iris.bridge.metrics.BridgeMetrics;
import com.iris.bridge.server.client.ClientFactory;
import com.iris.core.dao.PlaceDAO;
import com.iris.core.platform.IntraServiceMessageBus;
import com.iris.core.platform.PlatformMessageBus;
import com.iris.hubcom.authz.DefaultHubMessageFilterImpl;
import com.iris.hubcom.authz.HubMessageFilter;
import com.iris.hubcom.server.session.HubSession.RevokeCause;
import com.iris.hubcom.server.session.HubSession.State;
import com.iris.hubcom.server.session.HubSession.UnauthorizedReason;
import com.iris.hubcom.server.session.listener.HubConnectionSessionListener;
import com.iris.messages.MessageBody;
import com.iris.messages.MessageConstants;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.HubAdvancedCapability;
import com.iris.messages.capability.HubCapability;
import com.iris.messages.capability.HubConnectionCapability;
import com.iris.platform.hub.registration.HubRegistrationRegistry;
import com.iris.platform.hubbridge.HeartbeatMessage;
import com.iris.platform.partition.DefaultPartition;
import com.iris.platform.partition.Partitioner;
import com.iris.platform.partition.PlatformPartition;
import com.iris.protocol.ProtocolMessage;
import com.iris.protocol.zwave.ZWaveProtocol;
import com.iris.messages.address.ProtocolDeviceId;
import com.iris.population.PlacePopulationCacheManager;

import io.netty.channel.embedded.EmbeddedChannel;

/**
 * Revoking and replacing sessions made by the real session factory and registry, with the real
 * connection-state listener, so what the platform hears about the hub is what it would hear.
 */
public class HubSessionRevokeTest {
   private static final String HUB_ID = "ABC-1234";
   private static final Address HUB = Address.hubService(HUB_ID, "hub");

   private final String placeId = UUID.randomUUID().toString();
   // what the connection-state listener broadcasts
   private final Capture<PlatformMessage> broadcasts = EasyMock.newCapture(CaptureType.ALL);
   private final AtomicInteger offline = new AtomicInteger();
   private static final PlatformPartition PARTITION = new DefaultPartition(0);
   // what hub-bridge's heartbeat sends
   private final Capture<PlatformMessage> heartbeats = EasyMock.newCapture(CaptureType.ALL);

   private HubSessionRegistry registry;
   private HubSessionFactory factory;
   private HubMessageFilter filter;

   @Before
   public void setUp() {
      PlatformMessageBus bus = createNiceMock(PlatformMessageBus.class);
      expect(bus.send(capture(broadcasts))).andReturn(null).anyTimes();
      Partitioner partitioner = createNiceMock(Partitioner.class);
      expect(partitioner.getMemberId()).andReturn(0).anyTimes();
      expect(partitioner.getPartitionCount()).andReturn(1).anyTimes();
      expect(partitioner.getPartitionById(EasyMock.anyInt())).andReturn(PARTITION).anyTimes();
      HubRegistrationRegistry registrations = createNiceMock(HubRegistrationRegistry.class);
      registrations.offline(HUB_ID);
      expectLastCall().andAnswer(() -> {
         offline.incrementAndGet();
         return null;
      }).anyTimes();
      PlaceDAO places = createNiceMock(PlaceDAO.class);
      PlacePopulationCacheManager populations = createNiceMock(PlacePopulationCacheManager.class);
      ClientFactory clients = createNiceMock(ClientFactory.class);
      IntraServiceMessageBus intraService = createNiceMock(IntraServiceMessageBus.class);
      expect(intraService.send(EasyMock.anyObject(PlatformPartition.class), capture(heartbeats))).andReturn(null).anyTimes();
      PlatformBusService platformBus = createNiceMock(PlatformBusService.class);
      replay(bus, partitioner, registrations, places, populations, clients, intraService, platformBus);

      registry = new HubSessionRegistry(clients, Collections.emptySet(), partitioner, intraService);
      factory = new HubSessionFactory(registry, new HubConnectionSessionListener(partitioner, bus, places, registrations, populations));
      filter = new DefaultHubMessageFilterImpl(Predicates.alwaysFalse(), Predicates.alwaysFalse(), platformBus);
   }

   @Test
   public void revokingTellsThePlatformOnceThatTheHubDisconnectedFromItsPlace() {
      EmbeddedChannel channel = new EmbeddedChannel();
      HubSession session = authorized(connect(channel));
      broadcasts.reset();

      session.revoke(RevokeCause.REFUSED_CONNECT, 1008);
      // again, and as the closing socket destroys it
      session.revoke(RevokeCause.REFUSED_CONNECT, 1008);
      session.destroy();

      List<PlatformMessage> heard = heard();
      assertEquals("only the disconnect: " + heard, 1, heard.size());
      assertEquals(HubCapability.HubDisconnectedEvent.NAME, heard.get(0).getMessageType());
      assertEquals("for the place it had", placeId, heard.get(0).getPlaceId());
      assertEquals(1, offline.get());
      assertTrue(session.isRevoked());
      assertEquals(State.CONNECTED, session.getState());
      assertEquals(UnauthorizedReason.REVOKED, session.getUnauthReason());
      assertNull(session.getActivePlace());
      assertNull(registry.getSession(session.getClientToken()));
      assertFalse(channel.isOpen());
      assertFalse(filter.acceptFromHub(session, report()));
   }

   @Test
   public void aDelayedCloseTellsThePlatformOnceThatTheHubDisconnected() {
      // a deregistered hub's socket is closed after a delay, and the hub usually closes it first
      EmbeddedChannel channel = new EmbeddedChannel();
      channel.freezeTime();
      HubSession session = authorized(connect(channel));
      broadcasts.reset();

      session.revoke(RevokeCause.DEREGISTERED, 1000, 3, TimeUnit.MINUTES);
      assertTrue(channel.isOpen());
      assertSame("still registered until the socket closes", session, registry.getSession(session.getClientToken()));
      assertFalse(filter.acceptFromHub(session, report()));
      // as BaseWebSocketServerHandler does when the hub closes the socket
      session.destroy();
      channel.advanceTimeBy(3, TimeUnit.MINUTES);
      channel.runScheduledPendingTasks();

      List<PlatformMessage> heard = heard();
      assertEquals("only the disconnect: " + heard, 1, heard.size());
      assertEquals(HubCapability.HubDisconnectedEvent.NAME, heard.get(0).getMessageType());
      // so it reaches the platform member tracking the hub at that place
      assertEquals("for the place it had", placeId, heard.get(0).getPlaceId());
      assertEquals(1, offline.get());
      assertNull(registry.getSession(session.getClientToken()));
      assertNull(session.getActivePlace());
   }

   @Test
   public void revokingASessionThatWasAlreadyDestroyedDoesNothingMore() {
      // the socket closed between the session being looked up and revoked
      EmbeddedChannel channel = new EmbeddedChannel();
      HubSession session = authorized(connect(channel));
      session.destroy();
      broadcasts.reset();

      session.revoke(RevokeCause.DEREGISTERED, 1000, 3, TimeUnit.MINUTES);

      assertTrue(session.isRevoked());
      assertFalse("told of the disconnect once, when it was destroyed", broadcasts.hasCaptured());
      assertEquals(1, offline.get());
   }

   @Test
   public void nothingPassesEitherWayOnARevokedSession() {
      // every path the filter guards, while the session is still registered (a delayed close)
      EmbeddedChannel channel = new EmbeddedChannel();
      HubSession session = authorized(connect(channel));
      assertTrue(filter.acceptFromHub(session, report()));
      assertTrue(filter.acceptFromHub(session, deviceReport()));
      assertTrue(filter.acceptFromPlatform(session, getAttributes()));
      assertTrue(filter.acceptFromProtocol(session, deviceCommand()));

      session.revoke(RevokeCause.DEREGISTERED, 1000, 3, TimeUnit.MINUTES);

      assertFalse(filter.acceptFromHub(session, report()));
      assertFalse(filter.acceptFromHub(session, deviceReport()));
      assertFalse(filter.acceptFromPlatform(session, getAttributes()));
      assertFalse(filter.acceptFromProtocol(session, deviceCommand()));
   }

   @Test
   public void aRevokedSessionIsLeftOutOfTheHeartbeat() {
      // still registered while its socket stays open, but the platform mustn't think the hub connected
      EmbeddedChannel channel = new EmbeddedChannel();
      HubSession session = authorized(connect(channel));
      session.setPartition(PARTITION);
      registry.heartbeat();
      assertEquals(Collections.singleton(HUB_ID), HeartbeatMessage.getConnectedHubIds(heartbeats.getValue().getValue().getAttributes()));
      heartbeats.reset();

      session.revoke(RevokeCause.DEREGISTERED, 1000, 3, TimeUnit.MINUTES);
      registry.heartbeat();

      assertFalse("no hubs connected, so no heartbeat", heartbeats.hasCaptured());
   }

   @Test
   public void aFastReconnectStaysOnlineAndClosesTheOldConnection() {
      // the hub reconnects before its old connection is noticed as closed
      EmbeddedChannel oldChannel = new EmbeddedChannel();
      HubSession old = authorized(connect(oldChannel));
      EmbeddedChannel newChannel = new EmbeddedChannel();
      HubSession current = connect(newChannel);
      authorized(current);

      // nothing about the old session went out after it was replaced: no HANDSHAKE after the new
      // session's ONLINE, and no disconnect
      List<PlatformMessage> heard = heard();
      PlatformMessage last = heard.get(heard.size() - 1);
      assertEquals(HubCapability.HubConnectedEvent.NAME, last.getMessageType());
      assertEquals(HubConnectionCapability.STATE_ONLINE, lastConnectionState(heard));
      for(PlatformMessage message : heard) {
         assertFalse(message.toString(), HubCapability.HubDisconnectedEvent.NAME.equals(message.getMessageType()));
      }
      assertEquals(0, offline.get());

      // the old connection is closed and refused, the new one carries on
      assertTrue(old.isRevoked());
      assertFalse(oldChannel.isOpen());
      assertFalse(filter.acceptFromHub(old, report()));
      assertFalse(filter.acceptFromPlatform(old, getAttributes()));
      assertSame(current, registry.getSession(current.getClientToken()));
      assertTrue(newChannel.isOpen());
      assertTrue(filter.acceptFromHub(current, report()));
      assertTrue(filter.acceptFromPlatform(current, getAttributes()));
   }

   @Test
   public void sessionsWithoutACertificateDoNotCloseEachOther() {
      // they all share one token, so each replaces the one before
      EmbeddedChannel first = new EmbeddedChannel();
      HubSession unauthenticated = factory.createSession(HubClient.unauthenticated(), first, new BridgeMetrics("test"));
      registry.putSession(unauthenticated);

      registry.putSession(factory.createSession(HubClient.unauthenticated(), new EmbeddedChannel(), new BridgeMetrics("test")));

      assertFalse(unauthenticated.isRevoked());
      assertTrue(first.isOpen());
      // and the older one's frames still go through, its connect among them, which can get it a
      // firmware upgrade
      assertFalse(unauthenticated.isClosed());
      Address self = Address.hubService(HubClient.UNAUTHENTICATED_HUB_ID, "hub");
      PlatformMessage connect = PlatformMessage.buildEvent(
            MessageBody.buildMessage(MessageConstants.MSG_HUB_CONNECTED_EVENT, Collections.<String, Object>emptyMap()), self).create();
      assertTrue(filter.acceptFromHub(unauthenticated, connect));
   }

   // as BaseWebSocketServerHandler does once the socket is upgraded
   private HubSession connect(EmbeddedChannel channel) {
      HubSession session = factory.createSession(new HubClient(HUB_ID), channel, new BridgeMetrics("test"));
      registry.putSession(session);
      return session;
   }

   // as HubConnectedHandler does
   private HubSession authorized(HubSession session) {
      session.setActivePlace(placeId);
      session.setUnauthReason(null);
      session.setState(State.AUTHORIZED);
      return session;
   }

   private List<PlatformMessage> heard() {
      return new ArrayList<>(broadcasts.getValues());
   }

   private static String lastConnectionState(List<PlatformMessage> heard) {
      String state = null;
      for(PlatformMessage message : heard) {
         Object value = message.getValue().getAttributes().get(HubConnectionCapability.ATTR_STATE);
         if(value != null) {
            state = (String) value;
         }
      }
      return state;
   }

   private static PlatformMessage report() {
      return PlatformMessage.buildEvent(
            MessageBody.buildMessage(Capability.EVENT_REPORT, Collections.singletonMap(HubAdvancedCapability.ATTR_AGENTVER, (Object) "2.13.0")),
            HUB).create();
   }

   // what one of the hub's devices sends, and a driver's command to it
   private static ProtocolMessage deviceReport() {
      return ProtocolMessage
            .buildProtocolMessage(Address.hubProtocolAddress(HUB_ID, ZWaveProtocol.NAMESPACE, ProtocolDeviceId.fromBytes(new byte[] { 5 })), Address.broadcastAddress(), ZWaveProtocol.NAMESPACE, new byte[] { 0x20 })
            .create();
   }

   private ProtocolMessage deviceCommand() {
      return ProtocolMessage
            .buildProtocolMessage(Address.platformDriverAddress(UUID.randomUUID()), HUB, ZWaveProtocol.NAMESPACE, new byte[] { 0x63, 0x01 })
            .withPlaceId(placeId)
            .create();
   }

   private PlatformMessage getAttributes() {
      return PlatformMessage.buildRequest(MessageBody.buildMessage(Capability.CMD_GET_ATTRIBUTES), Address.clientAddress("android", "1"), HUB)
            .withPlaceId(placeId)
            .create();
   }
}
