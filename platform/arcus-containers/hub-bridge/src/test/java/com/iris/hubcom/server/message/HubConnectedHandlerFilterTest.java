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
import static org.easymock.EasyMock.createMock;
import static org.easymock.EasyMock.createNiceMock;
import static org.easymock.EasyMock.eq;
import static org.easymock.EasyMock.expect;
import static org.easymock.EasyMock.expectLastCall;
import static org.easymock.EasyMock.replay;
import static org.easymock.EasyMock.verify;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Date;
import java.util.UUID;

import org.junit.Before;
import org.junit.Test;

import com.google.common.base.Predicates;
import com.google.common.collect.ImmutableMap;
import com.iris.bridge.bus.PlatformBusService;
import com.iris.bridge.metrics.BridgeMetrics;
import com.iris.bridge.server.client.Client;
import com.iris.bridge.server.session.SessionRegistry;
import com.iris.core.dao.HubDAO;
import com.iris.hubcom.authz.DefaultHubMessageFilterImpl;
import com.iris.hubcom.authz.HubMessageFilter;
import com.iris.hubcom.server.session.HubClient;
import com.iris.hubcom.server.session.HubSession;
import com.iris.hubcom.server.session.HubSession.State;
import com.iris.hubcom.server.session.HubSession.UnauthorizedReason;
import com.iris.messages.MessageBody;
import com.iris.messages.MessageConstants;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.HubAdvancedCapability;
import com.iris.messages.capability.HubCapability;
import com.iris.messages.model.Hub;
import com.iris.messages.services.PlatformConstants;
import com.iris.platform.hub.registration.HubRegistrationRegistry;
import com.iris.platform.model.ModelEntity;
import com.iris.platform.partition.Partitioner;
import com.iris.population.HubPopulationResolver;
import com.iris.population.PlacePopulationCacheManager;

import io.netty.channel.embedded.EmbeddedChannel;

/**
 * hub-bridge's message filter and the connect handler together, on a real session, as
 * HubMessageHandler runs them: the filter decides what reaches the handler, and the session's
 * state and place, which the handler sets, decide what the filter lets through afterwards.
 */
public class HubConnectedHandlerFilterTest {
   private static final String HUB_ID = "ABC-1234";
   private static final Address HUB = Address.hubService(HUB_ID, "hub");
   private static final Address CLIENT = Address.clientAddress("android", "1");

   private final UUID account = UUID.randomUUID();
   // the place in the hub's row
   private final UUID storedPlace = UUID.randomUUID();
   // another place in the same account
   private final UUID otherPlace = UUID.randomUUID();

   private HubMessageFilter filter;
   private HubDAO hubDao;
   private EmbeddedChannel channel;

   @Before
   public void setUp() {
      PlatformBusService bus = createNiceMock(PlatformBusService.class);
      replay(bus);
      filter = new DefaultHubMessageFilterImpl(Address.platformService(PlatformConstants.SERVICE_HUB)::equals, Predicates.alwaysFalse(), bus);
      hubDao = createMock(HubDAO.class);
      channel = new EmbeddedChannel();
   }

   @Test
   public void aHubReportingItsOwnPlaceActsForThatPlaceOnly() {
      expectRow(storedPlace, 1);
      HubSession session = session(HUB_ID, true);

      receive(session, connected(HUB, storedPlace));

      assertEquals(State.AUTHORIZED, session.getState());
      assertEquals(storedPlace.toString(), session.getActivePlace());
      assertTrue("its reports are forwarded", filter.acceptFromHub(session, report()));
      assertTrue(filter.acceptFromPlatform(session, request(storedPlace)));
      assertFalse(filter.acceptFromPlatform(session, request(otherPlace)));
   }

   @Test
   public void aHubReportingAnotherPlaceActsForNeither() {
      expectRow(storedPlace, 1);
      HubSession session = session(HUB_ID, true);

      receive(session, connected(HUB, otherPlace));

      assertEquals(State.CONNECTED, session.getState());
      assertNull(session.getActivePlace());
      assertFalse("its reports aren't forwarded", filter.acceptFromHub(session, report()));
      assertFalse(filter.acceptFromPlatform(session, request(otherPlace)));
      assertFalse(filter.acceptFromPlatform(session, request(storedPlace)));
      assertTrue("still connected, as for a hub reporting another account", channel.isOpen());
   }

   @Test
   public void aSecondConnectClosesTheSessionBeforeAnythingIsRead() {
      // the row is read once, for the first connect
      expectRow(storedPlace, 1);
      HubSession session = session(HUB_ID, true);
      receive(session, connected(HUB, storedPlace));
      assertEquals(storedPlace.toString(), session.getActivePlace());

      receive(session, connected(HUB, otherPlace));

      verify(hubDao);
      assertTrue(session.isRevoked());
      assertEquals(State.CONNECTED, session.getState());
      assertNull(session.getActivePlace());
      assertFalse("closed", channel.isOpen());
      assertFalse(filter.acceptFromHub(session, report()));
      assertFalse(filter.acceptFromHub(session, connected(HUB, storedPlace)));
      assertFalse(filter.acceptFromPlatform(session, request(storedPlace)));
   }

   @Test
   public void aRegistrationAnswerNobodyAskedForIsNotForwarded() {
      // otherwise HubRegisteredResponseHandler would authorize a hub that connect refused
      expectRow(storedPlace, 1);
      HubSession session = session(HUB_ID, true);
      receive(session, connected(HUB, otherPlace));
      assertEquals(UnauthorizedReason.INVALID_PLACE, session.getUnauthReason());

      assertFalse(filter.acceptFromHub(session, registrationAnswer()));
      // and the handler ignores one that gets to it anyway
      registeredHandler().handle(session, registrationAnswer());

      assertEquals(State.CONNECTED, session.getState());
      assertNull(session.getActivePlace());
   }

   @Test
   public void anAnswerToTheRegistrationHubBridgeSentAuthorizesTheHubForItsRow() {
      // a registered hub that lost its data reports no account, and is sent its registration again
      Hub row = row(storedPlace);
      expect(hubDao.findById(HUB_ID)).andReturn(row);
      expect(hubDao.save(anyObject(Hub.class))).andReturn(row);
      hubDao.updateAttributes(eq(HUB_ID), anyObject());
      expectLastCall();
      expect(hubDao.findHubModel(HUB_ID)).andReturn(new ModelEntity(ImmutableMap.<String, Object>of(
            Capability.ATTR_ADDRESS, HUB.getRepresentation(),
            Capability.ATTR_ID, HUB_ID,
            HubCapability.ATTR_ACCOUNT, account.toString(),
            HubCapability.ATTR_PLACE, storedPlace.toString())));
      replay(hubDao);
      HubSession session = session(HUB_ID, true);
      receive(session, HubConnectedHandlerTest.connected(HUB, ImmutableMap.of(HubCapability.ATTR_ID, HUB_ID)));
      assertEquals(State.PENDING_REG_ACK, session.getState());

      assertTrue(filter.acceptFromHub(session, registrationAnswer()));
      registeredHandler().handle(session, registrationAnswer());

      verify(hubDao);
      assertEquals(State.AUTHORIZED, session.getState());
      assertEquals(storedPlace.toString(), session.getActivePlace());
      // answered once
      assertFalse(filter.acceptFromHub(session, registrationAnswer()));
   }

   @Test
   public void aConnectFromAnotherHubsAddressNeverReachesTheHandler() {
      replay(hubDao);
      HubSession session = session(HUB_ID, true);

      assertFalse(filter.acceptFromHub(session, connected(Address.hubService("VIC-9999", "hub"), storedPlace)));
   }

   @Test
   public void anUnauthenticatedSessionsConnectNeverReachesTheHandler() {
      // a hub without a valid certificate gets a session for AAA-0000, and its connect names itself
      replay(hubDao);
      HubSession session = session(HubClient.unauthenticated().getToken().getRepresentation(), false);

      assertFalse(filter.acceptFromHub(session, connected(HUB, storedPlace)));
      assertEquals(State.CONNECTED, session.getState());
   }

   // what the agent sends back to a registration (Gateway.HandleRegisteredEvent), to the hub service
   private static PlatformMessage registrationAnswer() {
      return PlatformMessage.buildMessage(
            MessageBody.buildMessage(MessageConstants.MSG_HUB_REGISTERED_RESPONSE, ImmutableMap.of()),
            HUB,
            Address.platformService(PlatformConstants.SERVICE_HUB))
            .create();
   }

   private HubRegisteredResponseHandler registeredHandler() {
      PlatformBusService bus = createNiceMock(PlatformBusService.class);
      Partitioner partitioner = createNiceMock(Partitioner.class);
      PlacePopulationCacheManager placePopulations = createNiceMock(PlacePopulationCacheManager.class);
      replay(bus, partitioner, placePopulations);
      return new HubRegisteredResponseHandler(bus, hubDao, partitioner, placePopulations);
   }

   // what HubMessageHandler does with a platform message from the hub
   private void receive(HubSession session, PlatformMessage message) {
      assertTrue("the filter lets connects through", filter.acceptFromHub(session, message));
      handler().handle(session, message);
   }

   private void expectRow(UUID placeId, int connects) {
      Hub row = row(placeId);
      expect(hubDao.findById(HUB_ID)).andReturn(row).times(connects);
      expect(hubDao.save(anyObject(Hub.class))).andReturn(row).times(connects);
      hubDao.updateAttributes(eq(HUB_ID), anyObject());
      expectLastCall().times(connects);
      replay(hubDao);
   }

   private Hub row(UUID placeId) {
      Hub hub = new Hub();
      hub.setId(HUB_ID);
      hub.setAccount(account);
      hub.setPlace(placeId);
      hub.setName("Hub");
      hub.setCreated(new Date());
      hub.setRegistrationState(HubCapability.REGISTRATIONSTATE_REGISTERED);
      return hub;
   }

   private HubSession session(String hubId, boolean authenticated) {
      Client client = authenticated ? new HubClient(hubId) : HubClient.unauthenticated();
      SessionRegistry registry = createNiceMock(SessionRegistry.class);
      replay(registry);
      return new HubSession(registry, channel, new BridgeMetrics("test"), new HubClient(hubId).getToken()) {
         @Override
         public Client getClient() {
            return client;
         }
      };
   }

   private HubConnectedHandler handler() {
      PlatformBusService bus = createNiceMock(PlatformBusService.class);
      Partitioner partitioner = createNiceMock(Partitioner.class);
      HubRegistrationRegistry registry = createNiceMock(HubRegistrationRegistry.class);
      HubPopulationResolver populations = createNiceMock(HubPopulationResolver.class);
      PlacePopulationCacheManager placePopulations = createNiceMock(PlacePopulationCacheManager.class);
      replay(bus, partitioner, registry, populations, placePopulations);
      return new HubConnectedHandler(bus, HubConnectedHandlerTest.transformer(), hubDao, partitioner, registry, populations, placePopulations);
   }

   private PlatformMessage connected(Address source, UUID placeId) {
      return HubConnectedHandlerTest.connected(source, ImmutableMap.of(
            HubCapability.ATTR_ID, source.getHubId(),
            HubCapability.ATTR_ACCOUNT, account.toString(),
            HubCapability.ATTR_PLACE, placeId.toString()));
   }

   private static PlatformMessage report() {
      return PlatformMessage.buildEvent(
            MessageBody.buildMessage(Capability.EVENT_REPORT, ImmutableMap.of(HubAdvancedCapability.ATTR_AGENTVER, "2.13.0")),
            HUB).create();
   }

   private static PlatformMessage request(UUID placeId) {
      return PlatformMessage.buildRequest(MessageBody.buildMessage(Capability.CMD_GET_ATTRIBUTES), CLIENT, HUB)
            .withPlaceId(placeId)
            .create();
   }
}
