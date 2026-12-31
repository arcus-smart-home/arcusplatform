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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.easymock.EasyMock;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.google.common.collect.ImmutableMap;

import com.iris.bridge.metrics.BridgeMetrics;
import com.iris.bridge.server.client.ClientFactory;
import com.iris.bridge.server.session.SessionRegistry;
import com.iris.hubcom.authz.NoopHubMessageFilter;
import com.iris.hubcom.server.session.HubClientToken;
import com.iris.hubcom.server.session.HubSession;
import com.iris.io.json.JSON;
import com.iris.messages.HubMessage;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.HubCapability.PairingRequestRequest;
import com.iris.messages.capability.HubCapability.UnpairingRequestRequest;
import com.iris.messages.capability.HubZigbeeCapability.PairingInstallCodeRequest;
import com.iris.messages.capability.HubZigbeeCapability.PairingLinkKeyRequest;
import com.iris.platform.pairing.PairingDuration;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;

public class HubPairingDurationsTest {
   private static final String HUB_ID = "ABC-1234";
   private static final long TEN_YEARS_MS = TimeUnit.DAYS.toMillis(3650);

   private final UUID placeId = UUID.randomUUID();
   private final Address hub = Address.hubService(HUB_ID, "hub");
   private final Address client = Address.clientAddress("test", "session");

   private EmbeddedChannel channel;
   private HubPlatformBusListener listener;

   @Before
   public void setUp() {
      channel = new EmbeddedChannel();
      // the listener only needs the session to look up, and its client for logging, which is null here
      ClientFactory clients = EasyMock.createNiceMock(ClientFactory.class);
      SessionRegistry registry = EasyMock.createMock(SessionRegistry.class);
      HubSession session = new HubSession(registry, channel, new BridgeMetrics("test"), HubClientToken.fromAddress(hub));
      EasyMock.expect(registry.getSession(EasyMock.anyObject())).andReturn(session).anyTimes();
      EasyMock.expect(registry.getClientFactory()).andReturn(clients).anyTimes();
      EasyMock.replay(clients, registry);
      listener = new HubPlatformBusListener(new NoopHubMessageFilter(), registry);
   }

   @After
   public void tearDown() {
      channel.finishAndReleaseAll();
   }

   @Test
   public void testOverLongStartPairingIsClampedBeforeTheHub() {
      PlatformMessage sent = sendToHub(startPairing(TEN_YEARS_MS));
      assertEquals(PairingDuration.MAX_MS, timeout(sent));
   }

   @Test
   public void testNegativeStartPairingIsClampedBeforeTheHub() {
      PlatformMessage sent = sendToHub(startPairing(-1L));
      assertEquals(PairingDuration.MIN_MS, timeout(sent));
   }

   @Test
   public void testMissingStartPairingTimeoutGetsTheDefault() {
      PlatformMessage sent = sendToHub(startPairing(null));
      assertEquals(PairingDuration.DEFAULT_MS, timeout(sent));
   }

   @Test
   public void testClampedMessageKeepsEverythingElse() {
      Map<String, Object> attributes = new HashMap<>();
      attributes.put(PairingRequestRequest.ATTR_ACTIONTYPE, PairingRequestRequest.ACTIONTYPE_START_PAIRING);
      attributes.put(PairingRequestRequest.ATTR_TIMEOUT, TEN_YEARS_MS);
      attributes.put(PairingRequestRequest.ATTR_PRODUCTPAIRINGMODE, "ZBCLEAR");
      attributes.put(PairingRequestRequest.ATTR_S2PINENTRY, true);
      PlatformMessage request = toHub(MessageBody.buildMessage(PairingRequestRequest.NAME, attributes));

      PlatformMessage sent = sendToHub(request);

      assertEquals(PairingDuration.MAX_MS, timeout(sent));
      assertEquals("ZBCLEAR", PairingRequestRequest.getProductPairingMode(sent.getValue()));
      assertEquals(Boolean.TRUE, PairingRequestRequest.getS2PinEntry(sent.getValue()));
      assertEquals(PairingRequestRequest.ACTIONTYPE_START_PAIRING, PairingRequestRequest.getActionType(sent.getValue()));
      assertEquals(request.getSource(), sent.getSource());
      assertEquals(request.getDestination(), sent.getDestination());
      assertEquals(request.getCorrelationId(), sent.getCorrelationId());
      assertEquals(request.getPlaceId(), sent.getPlaceId());
      assertEquals(request.getActor(), sent.getActor());
      assertTrue(sent.isRequest());
   }

   @Test
   public void testInRangeStartPairingIsUntouched() {
      PlatformMessage request = startPairing(300000L);
      assertSame(request, HubPairingDurations.clamp(request));
      assertEquals(300000L, timeout(sendToHub(request)));
   }

   @Test
   public void testStopPairingIsUntouched() {
      MessageBody stop = PairingRequestRequest.builder().withActionType(PairingRequestRequest.ACTIONTYPE_STOP_PAIRING).withTimeout(0L).build();
      PlatformMessage request = toHub(stop);
      assertSame(request, HubPairingDurations.clamp(request));
      assertEquals(0L, timeout(sendToHub(request)));
   }

   @Test
   public void testZigbeeLinkKeyPairingIsClamped() {
      MessageBody body = PairingLinkKeyRequest.builder().withEuid("0011223344556677").withLinkkey("00112233445566778899AABBCCDDEEFF").withTimeout(TEN_YEARS_MS).build();
      PlatformMessage sent = sendToHub(toHub(body));
      assertEquals(Long.valueOf(PairingDuration.MAX_MS), PairingLinkKeyRequest.getTimeout(sent.getValue()));
      assertEquals("0011223344556677", PairingLinkKeyRequest.getEuid(sent.getValue()));
   }

   @Test
   public void testZigbeeInstallCodePairingIsClamped() {
      MessageBody body = PairingInstallCodeRequest.builder().withEuid("0011223344556677").withInstallcode("83FED3407A939723A5C639B26916D505C3B5").withTimeout(-5L).build();
      PlatformMessage sent = sendToHub(toHub(body));
      assertEquals(Long.valueOf(PairingDuration.MIN_MS), PairingInstallCodeRequest.getTimeout(sent.getValue()));
   }

   @Test
   public void testOverLongStartUnpairingIsClampedBeforeTheHub() {
      PlatformMessage sent = sendToHub(startUnpairing(TEN_YEARS_MS));
      assertEquals(Long.valueOf(PairingDuration.MAX_MS), UnpairingRequestRequest.getTimeout(sent.getValue()));
      assertEquals(UnpairingRequestRequest.ACTIONTYPE_START_UNPAIRING, UnpairingRequestRequest.getActionType(sent.getValue()));
      assertEquals(Boolean.FALSE, UnpairingRequestRequest.getForce(sent.getValue()));
   }

   @Test
   public void testMissingStartUnpairingTimeoutGetsTheDefault() {
      MessageBody unpair = UnpairingRequestRequest.builder().withActionType(UnpairingRequestRequest.ACTIONTYPE_START_UNPAIRING).withForce(false).build();
      PlatformMessage sent = sendToHub(toHub(unpair));
      assertEquals(Long.valueOf(PairingDuration.DEFAULT_MS), UnpairingRequestRequest.getTimeout(sent.getValue()));
   }

   @Test
   public void testOculusUnpairingTimeoutIsUntouched() {
      // Oculus's hub page sends its five minutes as an int, the way any JSON client would
      Map<String, Object> attributes = new HashMap<>();
      attributes.put(UnpairingRequestRequest.ATTR_ACTIONTYPE, UnpairingRequestRequest.ACTIONTYPE_START_UNPAIRING);
      attributes.put(UnpairingRequestRequest.ATTR_TIMEOUT, 300000);
      attributes.put(UnpairingRequestRequest.ATTR_FORCE, false);
      PlatformMessage request = toHub(MessageBody.buildMessage(UnpairingRequestRequest.NAME, attributes));

      assertSame(request, HubPairingDurations.clamp(request));
      assertEquals(Long.valueOf(300000L), UnpairingRequestRequest.getTimeout(sendToHub(request).getValue()));
   }

   @Test
   public void testStopUnpairingIsUntouched() {
      MessageBody stop = UnpairingRequestRequest.builder().withActionType(UnpairingRequestRequest.ACTIONTYPE_STOP_UNPAIRING).withTimeout(0L).build();
      PlatformMessage request = toHub(stop);
      assertSame(request, HubPairingDurations.clamp(request));
   }

   @Test
   public void testOtherMessagesAreUntouched() {
      MessageBody other = MessageBody.buildMessage("hubzwave:Heal", ImmutableMap.of("timeout", TEN_YEARS_MS));
      PlatformMessage request = toHub(other);
      assertSame(request, HubPairingDurations.clamp(request));
   }

   private PlatformMessage startUnpairing(long timeout) {
      return toHub(UnpairingRequestRequest.builder().withActionType(UnpairingRequestRequest.ACTIONTYPE_START_UNPAIRING).withTimeout(timeout).withForce(false).build());
   }

   private PlatformMessage startPairing(Long timeout) {
      PairingRequestRequest.Builder builder = PairingRequestRequest.builder().withActionType(PairingRequestRequest.ACTIONTYPE_START_PAIRING);
      if(timeout != null) {
         builder.withTimeout(timeout);
      }
      return toHub(builder.build());
   }

   private PlatformMessage toHub(MessageBody body) {
      return PlatformMessage
            .buildRequest(body, client, hub)
            .withCorrelationId("correlation")
            .withPlaceId(placeId)
            .withActor(Address.platformService(UUID.randomUUID(), "person"))
            .create();
   }

   /** Sends the message to the hub the way the bus listener does, and reads back what the hub got. */
   private PlatformMessage sendToHub(PlatformMessage message) {
      // through the wire format, as the message arrives from the platform bus
      PlatformMessage received = JSON.createDeserializer(PlatformMessage.class).deserialize(JSON.createSerializer(PlatformMessage.class).serialize(message));
      listener.onMessage(HubClientToken.fromAddress(hub), received);

      BinaryWebSocketFrame frame = channel.readOutbound();
      try {
         ByteBuf content = frame.content();
         byte[] bytes = new byte[content.readableBytes()];
         content.readBytes(bytes);
         HubMessage hubMessage = JSON.createDeserializer(HubMessage.class).deserialize(bytes);
         assertEquals(HubMessage.Type.PLATFORM, hubMessage.getType());
         assertNull(channel.readOutbound());
         return JSON.createDeserializer(PlatformMessage.class).deserialize(hubMessage.getPayload());
      }
      finally {
         frame.release();
      }
   }

   private static long timeout(PlatformMessage message) {
      return PairingRequestRequest.getTimeout(message.getValue());
   }
}
