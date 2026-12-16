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
package com.iris.hubcom.bus;

import static org.easymock.EasyMock.createNiceMock;
import static org.easymock.EasyMock.expect;
import static org.easymock.EasyMock.expectLastCall;
import static org.easymock.EasyMock.replay;
import static org.easymock.EasyMock.verify;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.Before;
import org.junit.Test;

import com.google.common.base.Predicates;
import com.google.common.collect.ImmutableMap;
import com.iris.bridge.bus.PlatformBusService;
import com.iris.bridge.metrics.BridgeMetrics;
import com.iris.bridge.server.client.ClientFactory;
import com.iris.bridge.server.session.SessionRegistry;
import com.iris.hubcom.authz.DefaultHubMessageFilterImpl;
import com.iris.hubcom.server.session.HubClientToken;
import com.iris.hubcom.server.session.HubSession;
import com.iris.hubcom.server.session.HubSession.State;
import com.iris.hubcom.server.session.HubSession.UnauthorizedReason;
import com.iris.io.json.JSON;
import com.iris.messages.HubMessage;
import com.iris.messages.MessageBody;
import com.iris.messages.MessageConstants;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.HubAdvancedCapability;
import com.iris.messages.capability.HubCapability;
import com.iris.messages.services.PlatformConstants;
import com.iris.core.protocol.ProtocolMessageBus;
import com.iris.protocol.ProtocolMessage;
import com.iris.protocol.zwave.ZWaveProtocol;

import io.netty.buffer.ByteBufUtil;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;

/**
 * The platform deregisters a hub when it deletes it. A hub that ignores that must not go on acting
 * for its old place on the connection it already has.
 */
public class HubPlatformBusListenerTest {
   private static final String HUB_ID = "ABC-1234";
   private static final Address HUB = Address.hubService(HUB_ID, "hub");
   // where HubDeleteHandler sends the deregistration from; hub-bridge treats it as an admin address
   private static final Address HUB_SERVICE = Address.platformService(PlatformConstants.SERVICE_HUB);

   private final UUID placeId = UUID.randomUUID();

   private EmbeddedChannel channel;
   private SessionRegistry registry;
   private HubSession session;
   private DefaultHubMessageFilterImpl filter;
   private HubPlatformBusListener listener;

   @Before
   public void setUp() {
      channel = new EmbeddedChannel();
      registry = createNiceMock(SessionRegistry.class);
      session = new HubSession(registry, channel, new BridgeMetrics("test"), HubClientToken.fromHubID(HUB_ID));
      session.setActivePlace(placeId.toString());
      session.setState(State.AUTHORIZED);
      expect(registry.getSession(session.getClientToken())).andReturn(session).anyTimes();
      // for the log context; the hub's client isn't needed
      ClientFactory clients = createNiceMock(ClientFactory.class);
      expect(registry.getClientFactory()).andReturn(clients).anyTimes();
      PlatformBusService bus = createNiceMock(PlatformBusService.class);
      replay(clients, bus);
      filter = new DefaultHubMessageFilterImpl(HUB_SERVICE::equals, Predicates.alwaysFalse(), bus);
      listener = new HubPlatformBusListener(filter, registry);
   }

   @Test
   public void forwardsADeregistrationRevokesTheSessionAndClosesItLater() {
      registry.destroySession(session);
      expectLastCall();
      replay(registry);
      channel.freezeTime();

      listener.onMessage(session.getClientToken(), deregistration(placeId));

      // revoked at once: nothing passes either way, and the hub is no longer reported connected
      PlatformMessage forwarded = platformMessage(channel.readOutbound());
      assertEquals(HubAdvancedCapability.DeregisterEvent.NAME, forwarded.getMessageType());
      assertTrue(session.isRevoked());
      assertFalse(filter.acceptFromHub(session, connected()));
      assertFalse(filter.acceptFromPlatform(session, getAttributes()));
      // but the socket stays open, so the agent doesn't reconnect before its factory reset
      assertTrue(channel.isOpen());
      assertNull(channel.readOutbound());

      channel.advanceTimeBy(listener.deregisterCloseDelayMs - 1, TimeUnit.MILLISECONDS);
      channel.runScheduledPendingTasks();
      assertTrue(channel.isOpen());
      channel.advanceTimeBy(1, TimeUnit.MILLISECONDS);
      channel.runScheduledPendingTasks();

      verify(registry);
      Object frame;
      while((frame = channel.readOutbound()) != null && !(frame instanceof CloseWebSocketFrame)) {
         // the session-expired notice that comes with every close
      }
      assertTrue("closed with a close frame", frame instanceof CloseWebSocketFrame);
      assertEquals(HubPlatformBusListener.CLOSE_DEREGISTERED, ((CloseWebSocketFrame) frame).statusCode());
      assertFalse(channel.isOpen());
      assertEquals(State.CONNECTED, session.getState());
      assertNull(session.getActivePlace());
   }

   @Test
   public void aDeregisteredHubIsSentNoDeviceCommandsWhileItsSocketStaysOpen() {
      // e.g. a Z-Wave user code set, which carries a PIN
      registry.destroySession(session);
      expectLastCall().anyTimes();
      replay(registry);
      ProtocolMessageBus protocolBus = createNiceMock(ProtocolMessageBus.class);
      replay(protocolBus);
      HubProtocolBusListener devices = new HubProtocolBusListener(protocolBus, filter, registry);
      devices.onMessage(session.getClientToken(), deviceCommand());
      assertTrue("written while the hub is registered", channel.readOutbound() instanceof BinaryWebSocketFrame);
      channel.freezeTime();

      listener.onMessage(session.getClientToken(), deregistration(placeId));
      channel.readOutbound();
      devices.onMessage(session.getClientToken(), deviceCommand());

      assertTrue("still open", channel.isOpen());
      assertNull("nothing written", channel.readOutbound());
      assertFalse(filter.acceptFromProtocol(session, deviceCommand()));
   }

   @Test
   public void keepsTheSessionWhenAClientAtThePlaceSendsADeregistration() {
      // Clients at the place may send a hub most messages. The shipped configuration makes this one
      // admin-only (see HubAdminOnlyMessagesTest); without that it reaches the hub, but it doesn't
      // close the session, as a request or as an event
      replay(registry);
      PlatformMessage request = PlatformMessage.buildRequest(
            HubAdvancedCapability.DeregisterEvent.instance(), Address.clientAddress("android", "1"), HUB)
            .withPlaceId(placeId)
            .create();
      PlatformMessage event = PlatformMessage.buildMessage(
            HubAdvancedCapability.DeregisterEvent.instance(), Address.clientAddress("android", "1"), HUB)
            .withPlaceId(placeId)
            .create();

      listener.onMessage(session.getClientToken(), request);
      listener.onMessage(session.getClientToken(), event);

      assertEquals(HubAdvancedCapability.DeregisterEvent.NAME, platformMessage(channel.readOutbound()).getMessageType());
      assertEquals(HubAdvancedCapability.DeregisterEvent.NAME, platformMessage(channel.readOutbound()).getMessageType());
      assertTrue(channel.isOpen());
      assertFalse(session.isRevoked());
      assertEquals(State.AUTHORIZED, session.getState());
      assertEquals(placeId.toString(), session.getActivePlace());
   }

   @Test
   public void keepsTheSessionWhenTheHubServiceSendsADeregistrationRequest() {
      // HubDeleteHandler sends an event; a request isn't the deletion
      replay(registry);
      PlatformMessage request = PlatformMessage.buildRequest(HubAdvancedCapability.DeregisterEvent.instance(), HUB_SERVICE, HUB)
            .withPlaceId(placeId)
            .create();

      listener.onMessage(session.getClientToken(), request);

      assertTrue(channel.isOpen());
      assertFalse(session.isRevoked());
   }

   @Test
   public void keepsTheSessionWhenTheDeregistrationIsNotForwarded() {
      // a client may not send one to a hub at another place, so it isn't forwarded and changes nothing
      replay(registry);
      PlatformMessage fromAnotherPlace = PlatformMessage.buildMessage(
            HubAdvancedCapability.DeregisterEvent.instance(), Address.clientAddress("android", "1"), HUB)
            .withPlaceId(UUID.randomUUID())
            .create();

      listener.onMessage(session.getClientToken(), fromAnotherPlace);

      assertNull(channel.readOutbound());
      assertTrue(channel.isOpen());
      assertEquals(State.AUTHORIZED, session.getState());
      assertEquals(placeId.toString(), session.getActivePlace());
   }

   @Test
   public void keepsTheSessionForOtherMessages() {
      replay(registry);
      PlatformMessage getAttributes = PlatformMessage.buildRequest(
            MessageBody.buildMessage(Capability.CMD_GET_ATTRIBUTES), Address.clientAddress("android", "1"), HUB)
            .withPlaceId(placeId)
            .create();

      listener.onMessage(session.getClientToken(), getAttributes);

      assertEquals(Capability.CMD_GET_ATTRIBUTES, platformMessage(channel.readOutbound()).getMessageType());
      assertTrue(channel.isOpen());
      assertEquals(State.AUTHORIZED, session.getState());
      assertEquals(placeId.toString(), session.getActivePlace());
   }

   @Test
   public void leavesADeleteRequestToThePlatform() {
      // the platform may refuse it, so it neither reaches the hub nor closes the session
      replay(registry);
      PlatformMessage delete = PlatformMessage.buildRequest(
            HubCapability.DeleteRequest.instance(), Address.clientAddress("android", "1"), HUB)
            .withPlaceId(placeId)
            .create();

      listener.onMessage(session.getClientToken(), delete);

      assertNull(channel.readOutbound());
      assertTrue(channel.isOpen());
      assertEquals(State.AUTHORIZED, session.getState());
   }

   @Test
   public void marksTheSessionAsRegisteringWhenItForwardsTheHubServicesRegistration() {
      // the filter only lets through an answer to a registration that was sent
      replay(registry);
      unregistered();

      listener.onMessage(session.getClientToken(), registration(HUB_SERVICE));

      assertEquals(MessageConstants.MSG_HUB_REGISTERED_REQUEST, platformMessage(channel.readOutbound()).getMessageType());
      assertEquals(State.PENDING_REG_ACK, session.getState());
      assertEquals(UnauthorizedReason.REGISTERING, session.getUnauthReason());
      assertTrue(filter.acceptFromHub(session, registrationAnswer()));
      assertEquals(State.REGISTERED, session.getState());
   }

   @Test
   public void doesNotMarkTheSessionForARegistrationFromAnotherSender() {
      // a service may leave out the place header, so this reaches the hub, but isn't a registration
      replay(registry);
      unregistered();
      PlatformMessage fromAnotherService = PlatformMessage.buildMessage(
            MessageBody.buildMessage(MessageConstants.MSG_HUB_REGISTERED_REQUEST, ImmutableMap.of()), Address.platformService("subs"), HUB)
            .create();

      listener.onMessage(session.getClientToken(), fromAnotherService);

      assertEquals(State.CONNECTED, session.getState());
      assertFalse(filter.acceptFromHub(session, registrationAnswer()));
   }

   @Test
   public void doesNotForwardARegistrationToAHubWhoseConnectWasRefused() {
      // e.g. a hub below the minimum firmware: its answer would be dropped, so it must not be left
      // holding an account it was never authorized for
      replay(registry);
      unregistered();
      session.setUnauthReason(UnauthorizedReason.BELOW_MIN_FW);
      assertTrue(session.markRefused());

      listener.onMessage(session.getClientToken(), registration(HUB_SERVICE));

      assertNull("nothing written", channel.readOutbound());
      assertEquals(State.CONNECTED, session.getState());
      assertEquals(UnauthorizedReason.BELOW_MIN_FW, session.getUnauthReason());
      assertFalse(filter.acceptFromHub(session, registrationAnswer()));
      assertTrue(channel.isOpen());
   }

   @Test
   public void doesNotForwardARegistrationToAnAuthorizedHub() {
      // the agent ignores a registration once it has an account
      replay(registry);

      listener.onMessage(session.getClientToken(), registration(HUB_SERVICE));

      assertNull("nothing written", channel.readOutbound());
      assertEquals(State.AUTHORIZED, session.getState());
      assertEquals(placeId.toString(), session.getActivePlace());
   }

   // a connected hub that isn't registered, waiting for the account owner to register it
   private void unregistered() {
      session.setActivePlace(null);
      session.setUnauthReason(UnauthorizedReason.UNREGISTERED);
      session.setState(State.CONNECTED);
   }

   // as AbstractRegisterHubHandler sends it
   private PlatformMessage registration(Address from) {
      return PlatformMessage.buildMessage(
            MessageBody.buildMessage(MessageConstants.MSG_HUB_REGISTERED_REQUEST, ImmutableMap.of(
                  HubCapability.ATTR_ACCOUNT, UUID.randomUUID().toString(),
                  HubCapability.ATTR_PLACE, placeId.toString())),
            from,
            HUB)
            .withPlaceId(placeId)
            .create();
   }

   private static PlatformMessage registrationAnswer() {
      return PlatformMessage.buildMessage(
            MessageBody.buildMessage(MessageConstants.MSG_HUB_REGISTERED_RESPONSE, ImmutableMap.of()), HUB, HUB_SERVICE)
            .create();
   }

   // a driver's command to one of the hub's devices, for the hub's place
   private ProtocolMessage deviceCommand() {
      return ProtocolMessage
            .buildProtocolMessage(Address.platformDriverAddress(UUID.randomUUID()), Address.hubAddress(HUB_ID), ZWaveProtocol.NAMESPACE, new byte[] { 0x63, 0x01 })
            .withPlaceId(placeId)
            .create();
   }

   private static PlatformMessage connected() {
      // the hub still reporting the account and place it was deleted from
      return PlatformMessage.buildEvent(
            MessageBody.buildMessage(MessageConstants.MSG_HUB_CONNECTED_EVENT, ImmutableMap.of(HubCapability.ATTR_ID, HUB_ID)),
            HUB).create();
   }

   private PlatformMessage getAttributes() {
      return PlatformMessage.buildRequest(MessageBody.buildMessage(Capability.CMD_GET_ATTRIBUTES), Address.clientAddress("android", "1"), HUB)
            .withPlaceId(placeId)
            .create();
   }

   // as HubDeleteHandler sends it
   private static PlatformMessage deregistration(UUID placeId) {
      return PlatformMessage.buildMessage(HubAdvancedCapability.DeregisterEvent.instance(), HUB_SERVICE, HUB)
            .withPlaceId(placeId)
            .create();
   }

   private static PlatformMessage platformMessage(Object frame) {
      assertTrue("a binary frame: " + frame, frame instanceof BinaryWebSocketFrame);
      byte[] bytes = ByteBufUtil.getBytes(((BinaryWebSocketFrame) frame).content());
      HubMessage message = JSON.createDeserializer(HubMessage.class).deserialize(bytes);
      return JSON.createDeserializer(PlatformMessage.class).deserialize(message.getPayload());
   }
}
