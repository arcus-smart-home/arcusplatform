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
package com.iris.hubcom.server.message;

import static org.easymock.EasyMock.anyObject;
import static org.easymock.EasyMock.capture;
import static org.easymock.EasyMock.createMock;
import static org.easymock.EasyMock.createNiceMock;
import static org.easymock.EasyMock.eq;
import static org.easymock.EasyMock.expect;
import static org.easymock.EasyMock.expectLastCall;
import static org.easymock.EasyMock.replay;
import static org.easymock.EasyMock.verify;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.easymock.Capture;
import org.easymock.EasyMock;
import org.junit.Test;

import com.google.common.collect.ImmutableMap;
import com.iris.bridge.bus.PlatformBusService;
import com.iris.bridge.server.client.Client;
import com.iris.capability.attribute.transform.BeanAttributesTransformer;
import com.iris.core.dao.HubDAO;
import com.iris.hubcom.server.session.HubSession;
import com.iris.io.json.JSON;
import com.iris.messages.HubMessage;
import com.iris.messages.MessageBody;
import com.iris.messages.MessageConstants;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.HubAdvancedCapability;
import com.iris.messages.capability.HubCapability;
import com.iris.messages.errors.Errors;
import com.iris.messages.model.Hub;
import com.iris.messages.services.PlatformConstants;
import com.iris.platform.hub.registration.HubRegistrationRegistry;
import com.iris.platform.partition.Partitioner;
import com.iris.population.HubPopulationResolver;
import com.iris.population.PlacePopulationCacheManager;

import io.netty.channel.Channel;

public class HubConnectedHandlerTest {
   private static final String HUB_ID = "ABC-1234";
   private static final Address HUB = Address.hubService(HUB_ID, "hub");

   // the registry only recognizes the hub's answer to an upgrade request it can tell apart from the
   // hub's errors for every other request, so the request hub-bridge actually sends has to be that one
   @SuppressWarnings("unchecked")
   @Test
   public void sendsAnUpgradeRequestWhoseRepliesTheRegistryRecognizes() {
      MessageBody upgrade = HubAdvancedCapability.FirmwareUpdateRequest.builder()
            .withUrl("https://example.com/hubOS.bin")
            .withPriority(HubAdvancedCapability.FirmwareUpdateRequest.PRIORITY_URGENT)
            .withType(HubAdvancedCapability.FirmwareUpdateRequest.TYPE_FIRMWARE)
            .build();

      HubRegistrationRegistry registry = createMock(HubRegistrationRegistry.class);
      registry.online(HUB_ID);
      expect(registry.upgradeIfNeeded(anyObject(Hub.class), eq("3.2.0.010"), eq("general"))).andReturn(upgrade);

      HubPopulationResolver populations = createNiceMock(HubPopulationResolver.class);
      expect(populations.getPopulationNameForHub(anyObject(Hub.class))).andReturn("general").anyTimes();

      Channel channel = createNiceMock(Channel.class);
      expect(channel.isActive()).andReturn(true).anyTimes();
      // unauthenticated, so the handler stops right after the upgrade
      Client client = createNiceMock(Client.class);
      HubSession session = createNiceMock(HubSession.class);
      expect(session.getChannel()).andReturn(channel).anyTimes();
      expect(session.getClient()).andReturn(client).anyTimes();
      Capture<byte[]> sent = EasyMock.newCapture();
      session.sendMessage(capture(sent));
      expectLastCall();

      HubDAO hubDao = createNiceMock(HubDAO.class);
      replay(registry, populations, channel, client, session, hubDao);

      HubConnectedHandler handler = new HubConnectedHandler(
            createNiceMock(PlatformBusService.class),
            createNiceMock(BeanAttributesTransformer.class),
            hubDao,
            createNiceMock(Partitioner.class),
            registry,
            populations,
            createNiceMock(PlacePopulationCacheManager.class));

      MessageBody connected = MessageBody.buildMessage(MessageConstants.MSG_HUB_CONNECTED_EVENT, ImmutableMap.<String, Object>of(
            HubAdvancedCapability.ATTR_OSVER, "3.2.0.010",
            HubAdvancedCapability.ATTR_AGENTVER, "2.13.0",
            HubCapability.ATTR_MODEL, "IH300"));
      handler.handle(session, PlatformMessage.buildMessage(connected, HUB, Address.platformService(PlatformConstants.SERVICE_HUB)).create());

      verify(registry, session);
      HubMessage frame = JSON.createDeserializer(HubMessage.class).deserialize(sent.getValue());
      PlatformMessage request = JSON.createDeserializer(PlatformMessage.class).deserialize(frame.getPayload());
      assertEquals(HubAdvancedCapability.FirmwareUpdateRequest.NAME, request.getMessageType());

      // what the agent's FirmwareUpdateHandler sends back: an error reply, and progress to the source
      PlatformMessage failure = PlatformMessage.buildResponse(request, Errors.fromCode("download.failed", "connection reset"), HUB).create();
      assertTrue(HubRegistrationRegistry.isFirmwareUpgradeReply(overTheWire(failure)));
      MessageBody progressBody = HubAdvancedCapability.FirmwareUpgradeProcessEvent.builder().withStatus("DOWNLOADING").withPercentDone(0.5).build();
      PlatformMessage progress = PlatformMessage.buildMessage(progressBody, HUB, request.getSource()).create();
      assertTrue(HubRegistrationRegistry.isFirmwareUpgradeProgress(overTheWire(progress)));
   }

   private static PlatformMessage overTheWire(PlatformMessage message) {
      byte[] wire = JSON.createSerializer(PlatformMessage.class).serialize(message);
      return JSON.createDeserializer(PlatformMessage.class).deserialize(wire);
   }
}
