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
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.easymock.Capture;
import org.easymock.CaptureType;
import org.easymock.EasyMock;
import org.junit.Test;

import com.google.common.collect.ImmutableMap;
import com.iris.bridge.bus.PlatformBusService;
import com.iris.bridge.server.client.Client;
import com.iris.capability.attribute.transform.BeanAttributesTransformer;
import com.iris.capability.attribute.transform.ReflectiveBeanAttributesTransformer;
import com.iris.capability.registry.DefinitionTransformCapabilityRegistry;
import com.iris.core.dao.HubDAO;
import com.iris.hubcom.server.session.HubSession;
import com.iris.hubcom.server.session.HubSession.State;
import com.iris.hubcom.server.session.HubSession.UnauthorizedReason;
import com.iris.io.json.JSON;
import com.iris.messages.ErrorEvent;
import com.iris.messages.HubMessage;
import com.iris.messages.MessageBody;
import com.iris.messages.MessageConstants;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.ClasspathDefinitionRegistry;
import com.iris.messages.capability.HubAdvancedCapability;
import com.iris.messages.capability.HubCapability;
import com.iris.messages.errors.Errors;
import com.iris.messages.model.Hub;
import com.iris.messages.services.PlatformConstants;
import com.iris.platform.hub.registration.HubRegistrationRegistry;
import com.iris.platform.partition.DefaultPartition;
import com.iris.platform.partition.Partitioner;
import com.iris.platform.partition.PlatformPartition;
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
      expect(session.getHubId()).andReturn(HUB_ID).anyTimes();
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

   @Test
   public void refusesAConnectNamingAnotherHub() {
      // before, the other hub's row was created, replaced or sent its registration; neither this hub's
      // row nor the other one's is read or written now
      HubDAO hubDao = createMock(HubDAO.class);
      replay(hubDao);

      handler(hubDao).handle(authenticatedSession(), connected(HUB, ImmutableMap.of(HubCapability.ATTR_ID, OTHER_HUB_ID)));

      verify(hubDao);
      assertClosed();
   }

   @Test
   public void refusesAConnectWhoseBaseIdNamesAnotherHub() {
      // base:id maps onto the same property as hub:id
      HubDAO hubDao = createMock(HubDAO.class);
      replay(hubDao);

      handler(hubDao).handle(authenticatedSession(), connected(HUB, ImmutableMap.of(HubCapability.ATTR_ID, HUB_ID, Capability.ATTR_ID, OTHER_HUB_ID)));

      verify(hubDao);
      assertClosed();
   }

   @Test
   public void refusesAConnectFromAnotherHubsAddress() {
      // the session's message filter drops these first; this doesn't rely on it
      HubDAO hubDao = createMock(HubDAO.class);
      replay(hubDao);

      handler(hubDao).handle(authenticatedSession(), connected(Address.hubService(OTHER_HUB_ID, "hub"), ImmutableMap.of(HubCapability.ATTR_ID, OTHER_HUB_ID)));

      verify(hubDao);
      assertClosed();
   }

   @Test
   public void refusesARegisteredHubReportingAnotherPlaceInItsAccount() {
      // e.g. a hub that restored a backup from another place's hub: before, its session was authorized
      // for that place, so it was sent that place's messages and what it sent was stamped with it
      HubDAO hubDao = daoFor(registeredHub(account, storedPlace));

      handler(hubDao).handle(authenticatedSession(), connected(HUB, ImmutableMap.of(
            HubCapability.ATTR_ID, HUB_ID,
            HubCapability.ATTR_ACCOUNT, account.toString(),
            HubCapability.ATTR_PLACE, claimedPlace.toString())));

      verify(hubDao);
      assertRefused(UnauthorizedReason.INVALID_PLACE, HubConnectedHandler.INCORRECT_PLACE_CODE);
   }

   @Test
   public void refusesAHubReportingAnotherAccountOnItsOwnPlacesPartition() {
      // as before, except that its session was put on the reported place's partition
      HubDAO hubDao = daoFor(registeredHub(account, storedPlace));

      handler(hubDao).handle(authenticatedSession(), connected(HUB, ImmutableMap.of(
            HubCapability.ATTR_ACCOUNT, UUID.randomUUID().toString(),
            HubCapability.ATTR_PLACE, claimedPlace.toString())));

      verify(hubDao);
      assertRefused(UnauthorizedReason.INVALID_ACCOUNT, HubConnectedHandler.INCORRECT_ACCOUNT_CODE);
   }

   @Test
   public void authorizesARegisteredHubReportingItsOwnPlaceForThatPlace() {
      HubDAO hubDao = daoFor(registeredHub(account, storedPlace));

      handler(hubDao).handle(authenticatedSession(), connected(HUB, ImmutableMap.of(
            HubCapability.ATTR_ID, HUB_ID,
            HubCapability.ATTR_ACCOUNT, account.toString(),
            HubCapability.ATTR_PLACE, storedPlace.toString())));

      verify(hubDao);
      assertAuthorizedForStoredPlace();
   }

   @Test
   public void authorizesARegisteredHubReportingItsAccountButNoPlaceForItsStoredPlace() {
      // before, its session was authorized for the place "null"
      HubDAO hubDao = daoFor(registeredHub(account, storedPlace));

      handler(hubDao).handle(authenticatedSession(), connected(HUB, ImmutableMap.of(HubCapability.ATTR_ACCOUNT, account.toString())));

      verify(hubDao);
      assertAuthorizedForStoredPlace();
   }

   @Test
   public void sendsARegisteredHubReportingNoAccountItsRegistrationOnItsPlacesPartition() {
      // as before, e.g. a hub whose agent lost its data, except that its session was put on its hub
      // ID's partition until it answered
      HubDAO hubDao = daoFor(registeredHub(account, storedPlace));

      handler(hubDao).handle(authenticatedSession(), connected(HUB, ImmutableMap.of(HubCapability.ATTR_ID, HUB_ID)));

      verify(hubDao);
      assertEquals(State.PENDING_REG_ACK, state.getValue());
      assertFalse("no place until it answers", place.hasCaptured());
      assertSame(STORED_PARTITION, partition.getValue());
      PlatformMessage registration = onlySentToHub();
      assertEquals(MessageConstants.MSG_HUB_REGISTERED_REQUEST, registration.getMessageType());
      assertEquals(storedPlace.toString(), registration.getValue().getAttributes().get(HubCapability.ATTR_PLACE));
   }

   @Test
   public void doesNotAuthorizeAHubWhoseRowHasAnAccountButNoPlace() {
      // there's no place to authorize it for; before, it was authorized for the place it reported
      HubDAO hubDao = daoFor(registeredHub(account, null));

      handler(hubDao).handle(authenticatedSession(), connected(HUB, ImmutableMap.of(
            HubCapability.ATTR_ACCOUNT, account.toString(),
            HubCapability.ATTR_PLACE, claimedPlace.toString())));

      verify(hubDao);
      assertFalse("never authorized", state.hasCaptured() && state.getValue() == State.AUTHORIZED);
      assertFalse("no place", place.hasCaptured());
      assertEquals(UnauthorizedReason.UNREGISTERED, unauthReason.getValue());
      assertSame(HUB_PARTITION, partition.getValue());
      assertFalse(toHub.hasCaptured());
      assertFalse(toPlatform.hasCaptured());
   }

   private static final String OTHER_HUB_ID = "VIC-9999";
   private static final PlatformPartition STORED_PARTITION = new DefaultPartition(1);
   private static final PlatformPartition CLAIMED_PARTITION = new DefaultPartition(2);
   private static final PlatformPartition HUB_PARTITION = new DefaultPartition(3);
   private static final String STORED_POPULATION = "stored";
   private static final String CLAIMED_POPULATION = "claimed";

   private final UUID account = UUID.randomUUID();
   // the place in the hub's row, and another one the hub reports
   private final UUID storedPlace = UUID.randomUUID();
   private final UUID claimedPlace = UUID.randomUUID();

   private final Capture<String> place = EasyMock.newCapture();
   private final Capture<State> state = EasyMock.newCapture();
   private final Capture<UnauthorizedReason> unauthReason = EasyMock.newCapture();
   private final Capture<PlatformPartition> partition = EasyMock.newCapture();
   private final Capture<Integer> closed = EasyMock.newCapture();
   private final Capture<byte[]> toHub = EasyMock.newCapture(CaptureType.ALL);
   private final Capture<PlatformMessage> toPlatform = EasyMock.newCapture(CaptureType.ALL);

   private void assertClosed() {
      assertTrue("session closed", closed.hasCaptured());
      assertEquals(HubConnectedHandler.CLOSE_REFUSED, closed.getValue().intValue());
      assertFalse("never authorized", state.hasCaptured());
      assertFalse("no place", place.hasCaptured());
      assertFalse(toHub.hasCaptured());
      assertFalse(toPlatform.hasCaptured());
   }

   // connected but neither authorized nor given a place, on its row's place's partition
   private void assertRefused(UnauthorizedReason reason, String code) {
      assertFalse("not closed", closed.hasCaptured());
      assertFalse("never authorized", state.hasCaptured() && state.getValue() == State.AUTHORIZED);
      assertFalse("no place", place.hasCaptured());
      assertEquals(reason, unauthReason.getValue());
      assertSame(STORED_PARTITION, partition.getValue());
      PlatformMessage error = onlySentToHub();
      assertEquals(ErrorEvent.MESSAGE_TYPE, error.getMessageType());
      assertEquals(code, error.getValue().getAttributes().get(ErrorEvent.CODE_ATTR));
      assertFalse("nothing sent for the hub at any place", toPlatform.hasCaptured());
   }

   private void assertAuthorizedForStoredPlace() {
      assertFalse(closed.hasCaptured());
      assertEquals(State.AUTHORIZED, state.getValue());
      assertEquals(storedPlace.toString(), place.getValue());
      assertSame(STORED_PARTITION, partition.getValue());
      PlatformMessage authorized = onlySentToHub();
      assertEquals(MessageConstants.MSG_HUB_AUTHORIZED_EVENT, authorized.getMessageType());
      assertEquals(storedPlace.toString(), authorized.getPlaceId());
      // its value change (the agent version is new) and report go out for its place and population
      assertEquals(2, toPlatform.getValues().size());
      for(PlatformMessage event : toPlatform.getValues()) {
         assertEquals(storedPlace.toString(), event.getPlaceId());
         assertEquals(STORED_POPULATION, event.getPopulation());
      }
   }

   private PlatformMessage onlySentToHub() {
      List<PlatformMessage> sent = new ArrayList<>();
      for(byte[] frame : toHub.getValues()) {
         HubMessage message = JSON.createDeserializer(HubMessage.class).deserialize(frame);
         sent.add(JSON.createDeserializer(PlatformMessage.class).deserialize(message.getPayload()));
      }
      assertEquals("sent to the hub: " + sent, 1, sent.size());
      return sent.get(0);
   }

   // the hub's row, read once and saved once with its attributes
   private static HubDAO daoFor(Hub persisted) {
      HubDAO hubDao = createMock(HubDAO.class);
      expect(hubDao.findById(HUB_ID)).andReturn(persisted);
      expect(hubDao.save(anyObject(Hub.class))).andAnswer(() -> (Hub) EasyMock.getCurrentArguments()[0]);
      hubDao.updateAttributes(eq(HUB_ID), anyObject());
      expectLastCall();
      replay(hubDao);
      return hubDao;
   }

   private static Hub registeredHub(UUID account, UUID placeId) {
      Hub hub = new Hub();
      hub.setId(HUB_ID);
      hub.setAccount(account);
      hub.setPlace(placeId);
      hub.setName("Hub");
      hub.setRegistrationState(HubCapability.REGISTRATIONSTATE_REGISTERED);
      return hub;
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
      session.setActivePlace(capture(place));
      expectLastCall().anyTimes();
      session.setState(capture(state));
      expectLastCall().anyTimes();
      session.setUnauthReason(capture(unauthReason));
      expectLastCall().anyTimes();
      session.setPartition(capture(partition));
      expectLastCall().anyTimes();
      session.sendMessage(capture(toHub));
      expectLastCall().anyTimes();
      session.disconnect(EasyMock.captureInt(closed));
      expectLastCall().anyTimes();
      replay(channel, client, session);
      return session;
   }

   private HubConnectedHandler handler(HubDAO hubDao) {
      PlatformBusService bus = createNiceMock(PlatformBusService.class);
      bus.placeMessageOnPlatformBus(capture(toPlatform));
      expectLastCall().anyTimes();
      // a different partition and population for each place, and for the hub alone
      Partitioner partitioner = createNiceMock(Partitioner.class);
      expect(partitioner.getPartitionForPlaceId(storedPlace)).andReturn(STORED_PARTITION).anyTimes();
      expect(partitioner.getPartitionForPlaceId(claimedPlace)).andReturn(CLAIMED_PARTITION).anyTimes();
      expect(partitioner.getPartitionForHubId(HUB_ID)).andReturn(HUB_PARTITION).anyTimes();
      PlacePopulationCacheManager placePopulations = createNiceMock(PlacePopulationCacheManager.class);
      expect(placePopulations.getPopulationByPlaceId(storedPlace)).andReturn(STORED_POPULATION).anyTimes();
      expect(placePopulations.getPopulationByPlaceId(claimedPlace)).andReturn(CLAIMED_POPULATION).anyTimes();
      HubRegistrationRegistry registry = createNiceMock(HubRegistrationRegistry.class);
      HubPopulationResolver populations = createNiceMock(HubPopulationResolver.class);
      replay(bus, partitioner, placePopulations, registry, populations);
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

   private static PlatformMessage connected(Address source, Map<String, Object> attributes) {
      Map<String, Object> all = new HashMap<>();
      all.put(HubAdvancedCapability.ATTR_OSVER, "3.2.0.010");
      all.put(HubAdvancedCapability.ATTR_AGENTVER, "2.13.0");
      all.putAll(attributes);
      MessageBody body = MessageBody.buildMessage(MessageConstants.MSG_HUB_CONNECTED_EVENT, all);
      return PlatformMessage.buildMessage(body, source, Address.platformService(PlatformConstants.SERVICE_HUB)).create();
   }

   private static PlatformMessage overTheWire(PlatformMessage message) {
      byte[] wire = JSON.createSerializer(PlatformMessage.class).serialize(message);
      return JSON.createDeserializer(PlatformMessage.class).deserialize(wire);
   }
}
