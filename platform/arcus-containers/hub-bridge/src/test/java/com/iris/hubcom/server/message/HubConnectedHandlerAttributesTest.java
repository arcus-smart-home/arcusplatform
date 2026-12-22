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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.UUID;

import org.easymock.Capture;
import org.easymock.CaptureType;
import org.easymock.EasyMock;
import org.junit.Test;

import com.google.common.collect.ImmutableMap;
import com.iris.bridge.bus.PlatformBusService;
import com.iris.bridge.server.client.Client;
import com.iris.capability.attribute.transform.ReflectiveBeanAttributesTransformer;
import com.iris.capability.registry.DefinitionTransformCapabilityRegistry;
import com.iris.core.dao.HubDAO;
import com.iris.hubcom.server.session.HubSession;
import com.iris.hubcom.server.session.HubSession.State;
import com.iris.messages.MessageBody;
import com.iris.messages.MessageConstants;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.ClasspathDefinitionRegistry;
import com.iris.messages.capability.HubAdvancedCapability;
import com.iris.messages.capability.HubCapability;
import com.iris.messages.capability.HubZwaveCapability;
import com.iris.messages.model.Hub;
import com.iris.messages.services.PlatformConstants;
import com.iris.platform.hub.registration.HubRegistrationRegistry;
import com.iris.platform.partition.Partitioner;
import com.iris.population.HubPopulationResolver;
import com.iris.population.PlacePopulationCacheManager;

import io.netty.channel.Channel;

/**
 * What a connect saves in the hub's attributes column, and the Report sent for it, leave out the
 * attributes only the platform sets: those come from the hub's row.
 */
public class HubConnectedHandlerAttributesTest {
   private static final String HUB_ID = "ABC-1234";
   private static final Address HUB = Address.hubService(HUB_ID, "hub");
   private static final String[] PLATFORM_OWNED = {
         HubCapability.ATTR_ID, Capability.ATTR_ID, HubCapability.ATTR_ACCOUNT, HubCapability.ATTR_PLACE, HubCapability.ATTR_REGISTRATIONSTATE
   };

   private final UUID account = UUID.randomUUID();
   private final UUID place = UUID.randomUUID();
   private final Capture<State> state = EasyMock.newCapture();
   private final Capture<PlatformMessage> toPlatform = EasyMock.newCapture(CaptureType.ALL);

   @Test
   public void firstConnectSavesNoClaimedRegistrationState() {
      HubDAO hubDao = createMock(HubDAO.class);
      expect(hubDao.findById(HUB_ID)).andReturn(null);
      expect(hubDao.save(anyObject(Hub.class))).andAnswer(() -> (Hub) EasyMock.getCurrentArguments()[0]);
      Capture<Map<String, Object>> column = EasyMock.newCapture();
      hubDao.updateAttributes(eq(HUB_ID), capture(column));
      expectLastCall();
      replay(hubDao);

      handler(hubDao).handle(authenticatedSession(), connected(ImmutableMap.of(
            Capability.ATTR_ID, HUB_ID,
            HubCapability.ATTR_REGISTRATIONSTATE, HubCapability.REGISTRATIONSTATE_REGISTERED,
            HubZwaveCapability.ATTR_FIRMWARE, "firmwares")));

      verify(hubDao);
      assertEquals("firmwares", column.getValue().get(HubZwaveCapability.ATTR_FIRMWARE));
      assertNoneOnlyThePlatformSets(column.getValue());
   }

   @Test
   public void reconnectSavesAndReportsOnlyWhatTheHubOwns() {
      Hub persisted = new Hub();
      persisted.setId(HUB_ID);
      persisted.setAccount(account);
      persisted.setPlace(place);
      persisted.setName("Hub");
      persisted.setRegistrationState(HubCapability.REGISTRATIONSTATE_REGISTERED);
      HubDAO hubDao = createMock(HubDAO.class);
      expect(hubDao.findById(HUB_ID)).andReturn(persisted);
      expect(hubDao.save(anyObject(Hub.class))).andAnswer(() -> (Hub) EasyMock.getCurrentArguments()[0]);
      Capture<Map<String, Object>> column = EasyMock.newCapture();
      hubDao.updateAttributes(eq(HUB_ID), capture(column));
      expectLastCall();
      replay(hubDao);

      handler(hubDao).handle(authenticatedSession(), connected(ImmutableMap.of(
            HubCapability.ATTR_ID, HUB_ID,
            HubCapability.ATTR_ACCOUNT, account.toString(),
            HubCapability.ATTR_PLACE, place.toString(),
            HubCapability.ATTR_REGISTRATIONSTATE, HubCapability.REGISTRATIONSTATE_UNREGISTERED,
            HubZwaveCapability.ATTR_FIRMWARE, "firmwares")));

      verify(hubDao);
      assertEquals(State.AUTHORIZED, state.getValue());
      assertEquals("firmwares", column.getValue().get(HubZwaveCapability.ATTR_FIRMWARE));
      assertNoneOnlyThePlatformSets(column.getValue());

      PlatformMessage report = null;
      for(PlatformMessage message : toPlatform.getValues()) {
         if(Capability.EVENT_REPORT.equals(message.getMessageType())) {
            report = message;
         }
      }
      assertNotNull("a report is sent for the hub", report);
      assertEquals("2.13.0", report.getValue().getAttributes().get(HubAdvancedCapability.ATTR_AGENTVER));
      assertEquals("firmwares", report.getValue().getAttributes().get(HubZwaveCapability.ATTR_FIRMWARE));
      assertNoneOnlyThePlatformSets(report.getValue().getAttributes());
   }

   private static void assertNoneOnlyThePlatformSets(Map<String, Object> attributes) {
      for(String name : PLATFORM_OWNED) {
         assertFalse(name + " in " + attributes, attributes.containsKey(name));
      }
   }

   private HubSession authenticatedSession() {
      Channel channel = createNiceMock(Channel.class);
      expect(channel.isActive()).andReturn(true).anyTimes();
      expect(channel.isOpen()).andReturn(true).anyTimes();
      Client client = createNiceMock(Client.class);
      expect(client.isAuthenticated()).andReturn(true).anyTimes();
      HubSession session = createNiceMock(HubSession.class);
      // the hub ID from the hub's certificate
      expect(session.getHubId()).andReturn(HUB_ID).anyTimes();
      expect(session.getChannel()).andReturn(channel).anyTimes();
      expect(session.getClient()).andReturn(client).anyTimes();
      session.setState(capture(state));
      expectLastCall().anyTimes();
      replay(channel, client, session);
      return session;
   }

   private HubConnectedHandler handler(HubDAO hubDao) {
      PlatformBusService bus = createNiceMock(PlatformBusService.class);
      bus.placeMessageOnPlatformBus(capture(toPlatform));
      expectLastCall().anyTimes();
      Partitioner partitioner = createNiceMock(Partitioner.class);
      HubRegistrationRegistry registry = createNiceMock(HubRegistrationRegistry.class);
      HubPopulationResolver populations = createNiceMock(HubPopulationResolver.class);
      PlacePopulationCacheManager placePopulations = createNiceMock(PlacePopulationCacheManager.class);
      replay(bus, partitioner, registry, populations, placePopulations);
      return new HubConnectedHandler(
            bus,
            new ReflectiveBeanAttributesTransformer<Hub>(
                  new DefinitionTransformCapabilityRegistry(ClasspathDefinitionRegistry.instance()),
                  new HashSet<String>(Arrays.asList("hub", "hubadv", "base")),
                  Hub.class),
            hubDao,
            partitioner,
            registry,
            populations,
            placePopulations);
   }

   private static PlatformMessage connected(Map<String, Object> attributes) {
      Map<String, Object> all = new HashMap<>();
      all.put(HubAdvancedCapability.ATTR_OSVER, "3.2.0.010");
      all.put(HubAdvancedCapability.ATTR_AGENTVER, "2.13.0");
      all.putAll(attributes);
      MessageBody body = MessageBody.buildMessage(MessageConstants.MSG_HUB_CONNECTED_EVENT, all);
      return PlatformMessage.buildMessage(body, HUB, Address.platformService(PlatformConstants.SERVICE_HUB)).create();
   }
}
