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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.easymock.Capture;
import org.easymock.CaptureType;
import org.easymock.EasyMock;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import com.google.common.collect.ImmutableMap;
import com.iris.bridge.bus.PlatformBusService;
import com.iris.bridge.server.client.Client;
import com.iris.capability.attribute.transform.BeanAttributesTransformer;
import com.iris.capability.attribute.transform.ReflectiveBeanAttributesTransformer;
import com.iris.capability.registry.DefinitionTransformCapabilityRegistry;
import com.iris.core.dao.HubDAO;
import com.iris.hubcom.server.session.HubClient;
import com.iris.hubcom.server.session.HubSession;
import com.iris.hubcom.server.session.HubSession.RevokeCause;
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
import com.iris.messages.capability.HubZwaveCapability;
import com.iris.messages.errors.Errors;
import com.iris.messages.model.Hub;
import com.iris.messages.services.PlatformConstants;
import com.iris.platform.hub.registration.HubRegistrationRegistry;
import com.iris.platform.partition.DefaultPartition;
import com.iris.platform.partition.Partitioner;
import com.iris.platform.partition.PlatformPartition;
import com.iris.population.HubPopulationResolver;
import com.iris.population.PlacePopulationCacheManager;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.netty.channel.Channel;

public class HubConnectedHandlerTest {
   private static final String HUB_ID = "ABC-1234";
   private static final Address HUB = Address.hubService(HUB_ID, "hub");

   // the registry only recognizes the hub's answer to an upgrade request it can tell apart from the
   // hub's errors for every other request, so the request hub-bridge actually sends has to be that one
   @Test
   public void sendsAnUpgradeRequestWhoseRepliesTheRegistryRecognizes() {
      HubRegistrationRegistry registry = createMock(HubRegistrationRegistry.class);
      registry.online(HUB_ID);
      expect(registry.upgradeIfNeeded(anyObject(Hub.class), eq("3.2.0.010"), eq("general"))).andReturn(upgradeRequest());
      HubPopulationResolver populations = createNiceMock(HubPopulationResolver.class);
      expect(populations.getPopulationNameForHub(anyObject(Hub.class))).andReturn("general").anyTimes();
      // a hub with no row and firmware below the minimum, so the handler stops right after the upgrade
      HubDAO hubDao = createMock(HubDAO.class);
      expect(hubDao.findById(HUB_ID)).andReturn(null);
      PlatformBusService bus = createNiceMock(PlatformBusService.class);
      Partitioner partitioner = createNiceMock(Partitioner.class);
      PlacePopulationCacheManager placePopulations = createNiceMock(PlacePopulationCacheManager.class);
      replay(registry, populations, hubDao, bus, partitioner, placePopulations);
      HubSession session = authenticatedSession();
      HubConnectedHandler handler = new HubConnectedHandler(bus, transformer(), hubDao, partitioner, registry, populations, placePopulations);

      handler.handle(session, connected(HUB, ImmutableMap.of(HubCapability.ATTR_MODEL, "IH300")));

      verify(registry, hubDao);
      assertEquals(UnauthorizedReason.BELOW_MIN_FW, unauthReason.getValue());
      PlatformMessage request = onlySentToHub();
      assertEquals(HubAdvancedCapability.FirmwareUpdateRequest.NAME, request.getMessageType());

      // what the agent's FirmwareUpdateHandler sends back: an error reply, and progress to the source
      PlatformMessage failure = PlatformMessage.buildResponse(request, Errors.fromCode("download.failed", "connection reset"), HUB).create();
      assertTrue(HubRegistrationRegistry.isFirmwareUpgradeReply(overTheWire(failure)));
      MessageBody progressBody = HubAdvancedCapability.FirmwareUpgradeProcessEvent.builder().withStatus("DOWNLOADING").withPercentDone(0.5).build();
      PlatformMessage progress = PlatformMessage.buildMessage(progressBody, HUB, request.getSource()).create();
      assertTrue(HubRegistrationRegistry.isFirmwareUpgradeProgress(overTheWire(progress)));
   }

   @Test
   public void refusesARealHubsConnectOnAnUnauthenticatedSession() {
      // A hub without a valid certificate gets a session for AAA-0000, so its connect names another
      // hub. The filter drops it first (see HubConnectedHandlerFilterTest); this doesn't rely on it.
      HubDAO hubDao = createMock(HubDAO.class);
      replay(hubDao);
      HubSession session = session(HubClient.unauthenticated().getToken().getRepresentation(), false, State.CONNECTED);

      handler(hubDao).handle(session, connected(HUB, ImmutableMap.of(HubCapability.ATTR_MODEL, "IH300")));

      verify(hubDao);
      assertRefused();
      assertFalse("nothing sent to the hub", toHub.hasCaptured());
   }

   @Test
   public void refusesAConnectNamingAnotherHub() {
      // refused before any row is read, so neither this hub's row nor the other one's is read or
      // written, whether or not they exist (before, a hub with no row overwrote the other hub's row)
      HubDAO hubDao = createMock(HubDAO.class);
      replay(hubDao);
      HubSession session = authenticatedSession();

      handler(hubDao).handle(session, connected(HUB, ImmutableMap.of(HubCapability.ATTR_ID, OTHER_HUB_ID)));

      verify(hubDao);
      assertRefused();
   }

   @Test
   public void refusesAConnectWhoseBaseIdNamesAnotherHub() {
      HubDAO hubDao = createMock(HubDAO.class);
      replay(hubDao);
      HubSession session = authenticatedSession();

      handler(hubDao).handle(session, connected(HUB, ImmutableMap.of(HubCapability.ATTR_ID, HUB_ID, Capability.ATTR_ID, OTHER_HUB_ID)));

      verify(hubDao);
      assertRefused();
   }

   @Test
   public void refusesAConnectFromAnotherHubsAddress() {
      // the session's filter drops these first; this doesn't rely on it
      HubDAO hubDao = createMock(HubDAO.class);
      replay(hubDao);
      HubSession session = authenticatedSession();

      handler(hubDao).handle(session, connected(Address.hubService(OTHER_HUB_ID, "hub"), ImmutableMap.of(HubCapability.ATTR_ID, OTHER_HUB_ID)));

      verify(hubDao);
      assertRefused();
   }

   @Test
   public void firstConnectCreatesTheRowForTheSessionHub() {
      HubDAO hubDao = createMock(HubDAO.class);
      expect(hubDao.findById(HUB_ID)).andReturn(null);
      Capture<Hub> saved = EasyMock.newCapture();
      expect(hubDao.save(capture(saved))).andAnswer(() -> saved.getValue());
      Capture<Map<String, Object>> stored = EasyMock.newCapture();
      hubDao.updateAttributes(eq(HUB_ID), capture(stored));
      expectLastCall();
      replay(hubDao);
      HubSession session = authenticatedSession();

      handler(hubDao).handle(session, connected(HUB, ImmutableMap.of(
            HubCapability.ATTR_ID, HUB_ID,
            HubCapability.ATTR_REGISTRATIONSTATE, HubCapability.REGISTRATIONSTATE_REGISTERED,
            HubZwaveCapability.ATTR_FIRMWARE, "firmwares")));

      verify(hubDao);
      assertFalse(closed.hasCaptured());
      assertEquals(HUB_ID, saved.getValue().getId());
      assertNull(saved.getValue().getAccount());
      assertNull(saved.getValue().getPlace());
      assertEquals(HubCapability.REGISTRATIONSTATE_UNREGISTERED, saved.getValue().getRegistrationState());
      assertEquals("2.13.0", saved.getValue().getAgentver());
      // the hub's own attributes are kept, and the registration state it claimed isn't
      assertEquals("firmwares", stored.getValue().get(HubZwaveCapability.ATTR_FIRMWARE));
      assertFalse(stored.getValue().containsKey(HubCapability.ATTR_REGISTRATIONSTATE));
   }

   @Test
   public void authorizesARegisteredHubThatRepeatsItsIdentity() {
      UUID account = UUID.randomUUID();
      UUID placeId = UUID.randomUUID();
      Hub persisted = registeredHub(account, placeId);
      HubDAO hubDao = createMock(HubDAO.class);
      expect(hubDao.findById(HUB_ID)).andReturn(persisted);
      Capture<Hub> saved = EasyMock.newCapture();
      hubDao.saveReported(capture(saved));
      expectLastCall();
      Capture<Map<String, Object>> stored = EasyMock.newCapture();
      hubDao.updateAttributes(eq(HUB_ID), capture(stored));
      expectLastCall();
      replay(hubDao);
      HubSession session = authenticatedSession();

      handler(hubDao).handle(session, connected(HUB, ImmutableMap.of(
            HubCapability.ATTR_ID, HUB_ID,
            HubCapability.ATTR_ACCOUNT, account.toString(),
            HubCapability.ATTR_PLACE, placeId.toString(),
            HubZwaveCapability.ATTR_FIRMWARE, "firmwares")));

      verify(hubDao);
      assertFalse(closed.hasCaptured());
      assertEquals(State.AUTHORIZED, state.getValue());
      assertEquals(placeId.toString(), place.getValue());
      assertEquals(HUB_ID, saved.getValue().getId());
      assertEquals(account, saved.getValue().getAccount());
      assertEquals(placeId, saved.getValue().getPlace());
      assertEquals(HubCapability.REGISTRATIONSTATE_REGISTERED, saved.getValue().getRegistrationState());
      assertEquals("2.13.0", saved.getValue().getAgentver());
      assertEquals("firmwares", stored.getValue().get(HubZwaveCapability.ATTR_FIRMWARE));
   }

   @Test
   public void connectCannotChangeTheStoredRegistrationState() {
      // An unregistered hub claiming to be registered at a place isn't authorized, and none of its
      // claims reach the attributes column. The row's own columns never came from these claims; the
      // attributes column did. The row is already UNREGISTERED, so its registration state isn't
      // written again (the mock refuses it), and a registration landing meanwhile can't be undone.
      Hub persisted = registeredHub(null, null);
      persisted.setRegistrationState(HubCapability.REGISTRATIONSTATE_UNREGISTERED);
      HubDAO hubDao = createMock(HubDAO.class);
      expect(hubDao.findById(HUB_ID)).andReturn(persisted);
      Capture<Hub> saved = EasyMock.newCapture();
      hubDao.saveReported(capture(saved));
      expectLastCall();
      Capture<Map<String, Object>> stored = EasyMock.newCapture();
      hubDao.updateAttributes(eq(HUB_ID), capture(stored));
      expectLastCall();
      replay(hubDao);
      HubSession session = authenticatedSession();

      handler(hubDao).handle(session, connected(HUB, ImmutableMap.of(
            HubCapability.ATTR_ID, HUB_ID,
            HubCapability.ATTR_ACCOUNT, account.toString(),
            HubCapability.ATTR_PLACE, storedPlace.toString(),
            HubCapability.ATTR_REGISTRATIONSTATE, HubCapability.REGISTRATIONSTATE_REGISTERED,
            HubZwaveCapability.ATTR_FIRMWARE, "firmwares")));

      verify(hubDao);
      assertFalse(closed.hasCaptured());
      assertFalse(state.hasCaptured() && state.getValue() == State.AUTHORIZED);
      assertFalse(place.hasCaptured());
      assertEquals(UnauthorizedReason.UNREGISTERED, unauthReason.getValue());
      assertSame("no place, so the hub's own partition", HUB_PARTITION, partition.getValue());
      assertFalse("nothing sent to the hub", toHub.hasCaptured());
      assertEquals("firmwares", stored.getValue().get(HubZwaveCapability.ATTR_FIRMWARE));
      for(String claim : new String[] { HubCapability.ATTR_ID, HubCapability.ATTR_ACCOUNT, HubCapability.ATTR_PLACE, HubCapability.ATTR_REGISTRATIONSTATE }) {
         assertFalse(claim, stored.getValue().containsKey(claim));
      }
   }

   @Test
   public void firstConnectReportingAnAccountCreatesAnOrphanedRow() {
      // e.g. the hub was deleted while it was offline, so it still has an account
      HubDAO hubDao = createMock(HubDAO.class);
      expect(hubDao.findById(HUB_ID)).andReturn(null);
      Capture<Hub> saved = EasyMock.newCapture();
      expect(hubDao.save(capture(saved))).andAnswer(() -> saved.getValue());
      Capture<Map<String, Object>> stored = EasyMock.newCapture();
      hubDao.updateAttributes(eq(HUB_ID), capture(stored));
      expectLastCall();
      replay(hubDao);
      HubSession session = authenticatedSession();

      handler(hubDao).handle(session, connected(HUB, ImmutableMap.of(
            HubCapability.ATTR_ID, HUB_ID,
            HubCapability.ATTR_ACCOUNT, account.toString(),
            HubCapability.ATTR_PLACE, storedPlace.toString(),
            HubCapability.ATTR_REGISTRATIONSTATE, HubCapability.REGISTRATIONSTATE_REGISTERED,
            HubZwaveCapability.ATTR_FIRMWARE, "firmwares")));

      verify(hubDao);
      assertFalse(closed.hasCaptured());
      assertFalse(state.hasCaptured() && state.getValue() == State.AUTHORIZED);
      assertFalse(place.hasCaptured());
      assertEquals(UnauthorizedReason.ORPHANED, unauthReason.getValue());
      assertSame(HUB_PARTITION, partition.getValue());
      assertEquals(HUB_ID, saved.getValue().getId());
      assertNull(saved.getValue().getAccount());
      assertNull(saved.getValue().getPlace());
      assertEquals(HubCapability.REGISTRATIONSTATE_ORPHANED, saved.getValue().getRegistrationState());
      assertEquals("firmwares", stored.getValue().get(HubZwaveCapability.ATTR_FIRMWARE));
      for(String claim : new String[] { HubCapability.ATTR_ID, HubCapability.ATTR_ACCOUNT, HubCapability.ATTR_PLACE, HubCapability.ATTR_REGISTRATIONSTATE }) {
         assertFalse(claim, stored.getValue().containsKey(claim));
      }
      assertFalse("nothing sent to the hub", toHub.hasCaptured());
      assertFalse("nothing sent for the hub", toPlatform.hasCaptured());
   }

   @Test
   public void sendsARegisteredHubBelowTheMinimumFirmwareAnUpgradeWithoutAuthorizingIt() {
      upgrade = upgradeRequest();
      Capture<Hub> saved = EasyMock.newCapture();
      HubDAO hubDao = daoFor(registeredHub(account, storedPlace), saved);
      HubSession session = authenticatedSession();

      handler(hubDao).handle(session, connected(HUB, ImmutableMap.of(
            HubCapability.ATTR_ACCOUNT, account.toString(),
            HubCapability.ATTR_PLACE, storedPlace.toString())));

      verify(hubDao);
      assertFalse(closed.hasCaptured());
      assertFalse(state.hasCaptured() && state.getValue() == State.AUTHORIZED);
      assertFalse(place.hasCaptured());
      assertEquals(UnauthorizedReason.BELOW_MIN_FW, unauthReason.getValue());
      assertSame(STORED_PARTITION, partition.getValue());
      PlatformMessage request = onlySentToHub();
      assertEquals(HubAdvancedCapability.FirmwareUpdateRequest.NAME, request.getMessageType());
      assertEquals(storedPlace.toString(), request.getPlaceId());
      assertFalse("nothing sent for the hub", toPlatform.hasCaptured());
      assertEquals(storedPlace, saved.getValue().getPlace());
      assertEquals("2.13.0", saved.getValue().getAgentver());
   }

   @Test
   public void refusesARegisteredHubReportingAnotherPlaceInItsAccount() {
      // e.g. a hub that restored a backup from another place's hub: before, its session was authorized
      // for that place, so it was sent that place's messages and what it sent was stamped with it
      Capture<Hub> saved = EasyMock.newCapture();
      HubDAO hubDao = daoFor(registeredHub(account, storedPlace), saved);
      HubSession session = authenticatedSession();

      handler(hubDao).handle(session, connected(HUB, ImmutableMap.of(
            HubCapability.ATTR_ID, HUB_ID,
            HubCapability.ATTR_ACCOUNT, account.toString(),
            HubCapability.ATTR_PLACE, claimedPlace.toString())));

      verify(hubDao);
      assertRefusedWith(UnauthorizedReason.INVALID_PLACE, HubConnectedHandler.INCORRECT_PLACE_CODE);
      assertEquals(account, saved.getValue().getAccount());
      assertEquals(storedPlace, saved.getValue().getPlace());
   }

   @Test
   public void refusesAHubReportingAnotherAccountOnItsOwnPlacesPartition() {
      // as before, except that its session was put on the reported place's partition
      HubDAO hubDao = daoFor(registeredHub(account, storedPlace), EasyMock.newCapture());
      HubSession session = authenticatedSession();

      handler(hubDao).handle(session, connected(HUB, ImmutableMap.of(
            HubCapability.ATTR_ID, HUB_ID,
            HubCapability.ATTR_ACCOUNT, UUID.randomUUID().toString(),
            HubCapability.ATTR_PLACE, claimedPlace.toString())));

      verify(hubDao);
      assertRefusedWith(UnauthorizedReason.INVALID_ACCOUNT, HubConnectedHandler.INCORRECT_ACCOUNT_CODE);
   }

   @Test
   public void authorizesARegisteredHubReportingItsOwnPlaceForThatPlace() {
      HubDAO hubDao = daoFor(registeredHub(account, storedPlace), EasyMock.newCapture());
      HubSession session = authenticatedSession();

      handler(hubDao).handle(session, connected(HUB, ImmutableMap.of(
            HubCapability.ATTR_ID, HUB_ID,
            HubCapability.ATTR_ACCOUNT, account.toString(),
            HubCapability.ATTR_PLACE, storedPlace.toString())));

      verify(hubDao);
      assertAuthorizedForStoredPlace();
   }

   @Test
   public void reportsWhatTheHubOwnsOnConnectButNotWhatOnlyThePlatformSets() {
      // before, the report carried the hub's claims, so services and clients other than the hub
      // service, which strips them itself, saw e.g. the registration state the hub claimed
      HubDAO hubDao = daoFor(registeredHub(account, storedPlace), EasyMock.newCapture());
      HubSession session = authenticatedSession();

      handler(hubDao).handle(session, connected(HUB, ImmutableMap.<String, Object>builder()
            .put(HubCapability.ATTR_ID, HUB_ID)
            .put(Capability.ATTR_ID, HUB_ID)
            .put(HubCapability.ATTR_ACCOUNT, account.toString())
            .put(HubCapability.ATTR_PLACE, storedPlace.toString())
            .put(HubCapability.ATTR_REGISTRATIONSTATE, HubCapability.REGISTRATIONSTATE_ORPHANED)
            .put(HubZwaveCapability.ATTR_FIRMWARE, "firmwares")
            .build()));

      verify(hubDao);
      assertAuthorizedForStoredPlace();
      PlatformMessage report = null;
      for(PlatformMessage event : toPlatform.getValues()) {
         if(Capability.EVENT_REPORT.equals(event.getMessageType())) {
            report = event;
         }
      }
      Map<String, Object> reported = report.getValue().getAttributes();
      assertEquals("firmwares", reported.get(HubZwaveCapability.ATTR_FIRMWARE));
      assertEquals("2.13.0", reported.get(HubAdvancedCapability.ATTR_AGENTVER));
      for(String platformOwned : new String[] { HubCapability.ATTR_ID, Capability.ATTR_ID, HubCapability.ATTR_ACCOUNT, HubCapability.ATTR_PLACE, HubCapability.ATTR_REGISTRATIONSTATE }) {
         assertFalse(platformOwned, reported.containsKey(platformOwned));
      }
   }

   @Test
   public void authorizesARegisteredHubReportingItsAccountButNoPlaceForItsStoredPlace() {
      // before, its session was authorized for the place "null"
      HubDAO hubDao = daoFor(registeredHub(account, storedPlace), EasyMock.newCapture());
      HubSession session = authenticatedSession();

      handler(hubDao).handle(session, connected(HUB, ImmutableMap.of(
            HubCapability.ATTR_ID, HUB_ID,
            HubCapability.ATTR_ACCOUNT, account.toString())));

      verify(hubDao);
      assertAuthorizedForStoredPlace();
   }

   @Test
   public void sendsARegisteredHubReportingNoAccountOrPlaceItsRegistration() {
      // as before: e.g. a hub whose agent lost its data is sent its account and place again, and
      // authorized once it answers; its session is put on its place's partition straight away
      HubDAO hubDao = daoFor(registeredHub(account, storedPlace), EasyMock.newCapture());
      HubSession session = authenticatedSession();

      handler(hubDao).handle(session, connected(HUB, ImmutableMap.of(HubCapability.ATTR_ID, HUB_ID)));

      verify(hubDao);
      assertFalse(closed.hasCaptured());
      assertTrue("waiting for its answer", registrationStarted);
      assertEquals(UnauthorizedReason.REGISTERING, unauthReason.getValue());
      assertFalse("no place until it answers", place.hasCaptured());
      assertSame(STORED_PARTITION, partition.getValue());
      PlatformMessage registration = onlySentToHub();
      assertEquals(MessageConstants.MSG_HUB_REGISTERED_REQUEST, registration.getMessageType());
      assertEquals(account.toString(), registration.getValue().getAttributes().get(HubCapability.ATTR_ACCOUNT));
      assertEquals(storedPlace.toString(), registration.getValue().getAttributes().get(HubCapability.ATTR_PLACE));
      assertEquals(storedPlace.toString(), registration.getPlaceId());
      assertFalse(toPlatform.hasCaptured());
   }

   @Test
   public void closesAnAlreadyAuthorizedSessionWhoseConnectFindsNoRow() {
      // A session can be authorized before its connect is handled, by an answer to a registration the
      // platform sent. If the row has gone since, the session mustn't stay authorized for that place.
      // (A second connect on a session is refused outright; see refusesASecondConnect...)
      HubDAO hubDao = createMock(HubDAO.class);
      expect(hubDao.findById(HUB_ID)).andReturn(null);
      Capture<Hub> saved = EasyMock.newCapture();
      expect(hubDao.save(capture(saved))).andAnswer(() -> saved.getValue());
      hubDao.updateAttributes(eq(HUB_ID), anyObject());
      expectLastCall();
      replay(hubDao);
      HubSession session = authenticatedSession(State.AUTHORIZED);

      handler(hubDao).handle(session, connected(HUB, ImmutableMap.of(
            HubCapability.ATTR_ACCOUNT, account.toString(),
            HubCapability.ATTR_PLACE, storedPlace.toString())));

      verify(hubDao);
      assertEquals(HubCapability.REGISTRATIONSTATE_ORPHANED, saved.getValue().getRegistrationState());
      assertClosedAfterConnect();
   }

   @Test
   public void closesAnAlreadyAuthorizedSessionWhoseConnectIsRefused() {
      // e.g. its row is at another place than the one it was authorized for
      HubDAO hubDao = daoFor(registeredHub(account, storedPlace), EasyMock.newCapture());
      HubSession session = authenticatedSession(State.AUTHORIZED);

      handler(hubDao).handle(session, connected(HUB, ImmutableMap.of(
            HubCapability.ATTR_ACCOUNT, account.toString(),
            HubCapability.ATTR_PLACE, claimedPlace.toString())));

      verify(hubDao);
      assertEquals(UnauthorizedReason.INVALID_PLACE, unauthReason.getValue());
      assertClosedAfterConnect();
   }

   @Test
   public void closesAnAlreadyAuthorizedSessionWhoseConnectIsBelowTheMinimumFirmware() {
      upgrade = upgradeRequest();
      HubDAO hubDao = daoFor(registeredHub(account, storedPlace), EasyMock.newCapture());
      HubSession session = authenticatedSession(State.AUTHORIZED);

      handler(hubDao).handle(session, connected(HUB, ImmutableMap.of(
            HubCapability.ATTR_ACCOUNT, account.toString(),
            HubCapability.ATTR_PLACE, storedPlace.toString())));

      verify(hubDao);
      assertEquals(UnauthorizedReason.BELOW_MIN_FW, unauthReason.getValue());
      assertClosedAfterConnect();
   }

   @Test
   public void closesAnAuthorizedSessionWhenHandlingItsConnectFails() {
      // and the warning, once an hour per hub, has the source's service name, which the hub chose,
      // and the error cleaned
      HubDAO hubDao = createMock(HubDAO.class);
      expect(hubDao.findById(HUB_ID)).andThrow(new IllegalStateException("bad\r\n2026-12-10 WARN forged")).times(2);
      replay(hubDao);
      HubConnectedHandler handler = handler(hubDao);
      PlatformMessage connect = connected(Address.hubService(HUB_ID, "hub\r\n2026-12-10 WARN forged"), ImmutableMap.of(
            HubCapability.ATTR_ACCOUNT, account.toString(),
            HubCapability.ATTR_PLACE, storedPlace.toString()));

      List<ILoggingEvent> logged = logged(() -> {
         handler.handle(authenticatedSession(State.AUTHORIZED), connect);
         handler.handle(authenticatedSession(State.AUTHORIZED), connect);
      });

      verify(hubDao);
      assertEquals(1002, closed.getValue().intValue());
      assertEquals(RevokeCause.CONNECT_ERROR, revokeCause.getValue());
      List<ILoggingEvent> warnings = new ArrayList<>();
      for(ILoggingEvent event : logged) {
         if(event.getLevel() == Level.WARN) {
            warnings.add(event);
         }
      }
      assertEquals(1, warnings.size());
      String message = warnings.get(0).getFormattedMessage();
      assertTrue(message, message.startsWith("Error processing connection for hub [" + HUB_ID + "]"));
      assertFalse(message, message.contains("\r") || message.contains("\n"));
      assertTrue(message, message.contains("forged"));
   }

   @Test
   public void doesNotAuthorizeAHubWhoseRowHasAnAccountButNoPlace() {
      // registration sets both, so the row is broken; before, the session was authorized for "null"
      HubDAO hubDao = daoFor(registeredHub(account, null), EasyMock.newCapture());
      HubSession session = authenticatedSession();

      handler(hubDao).handle(session, connected(HUB, ImmutableMap.of(
            HubCapability.ATTR_ACCOUNT, account.toString())));

      verify(hubDao);
      assertFalse(state.hasCaptured() && state.getValue() == State.AUTHORIZED);
      assertFalse("no place", place.hasCaptured());
      assertEquals(UnauthorizedReason.UNREGISTERED, unauthReason.getValue());
      assertFalse("nothing sent to the hub", toHub.hasCaptured());
      assertFalse("not closed: it was never authorized", closed.hasCaptured());
   }

   @Test
   public void doesNotSendARegistrationWithoutAPlace() {
      // the hub reports no account, as after losing its data; a registration for place "null" would
      // be no use to it
      HubDAO hubDao = daoFor(registeredHub(account, null), EasyMock.newCapture());
      HubSession session = authenticatedSession();

      handler(hubDao).handle(session, connected(HUB, ImmutableMap.of(HubCapability.ATTR_ID, HUB_ID)));

      verify(hubDao);
      assertFalse(registrationStarted);
      assertFalse("nothing sent to the hub", toHub.hasCaptured());
   }

   @Test
   public void doesNotAuthorizeAHubWhoseRowAReportLeftAfterItWasDeleted() {
      // A report saved just after the hub was deleted leaves a row with what reports can change and
      // nothing else (HubDAO.saveReported). The hub, still holding the account and place it was deleted
      // from, is neither authorized nor sent a registration; the row is marked unregistered and the hub
      // waits to be registered. (A hub with no row that still holds an account is recorded as orphaned
      // instead; see firstConnectReportingAnAccountCreatesAnOrphanedRow.)
      Hub stub = new Hub();
      stub.setId(HUB_ID);
      // as HubDAOImpl reads a row without a created date
      stub.setCreated(new Date(0));
      stub.setName("Hub");
      stub.setModel("IH300");
      stub.setState(HubCapability.STATE_NORMAL);
      Capture<Hub> saved = EasyMock.newCapture();
      // the row has no registration state, so it is set
      HubDAO hubDao = daoMarkingUnregistered(stub, saved);
      HubSession session = authenticatedSession();

      handler(hubDao).handle(session, connected(HUB, ImmutableMap.of(
            HubCapability.ATTR_ID, HUB_ID,
            HubCapability.ATTR_ACCOUNT, account.toString(),
            HubCapability.ATTR_PLACE, storedPlace.toString(),
            HubCapability.ATTR_REGISTRATIONSTATE, HubCapability.REGISTRATIONSTATE_REGISTERED)));

      verify(hubDao);
      assertFalse("never authorized", state.hasCaptured() && state.getValue() == State.AUTHORIZED);
      assertFalse("no place", place.hasCaptured());
      assertEquals(UnauthorizedReason.UNREGISTERED, unauthReason.getValue());
      assertSame(HUB_PARTITION, partition.getValue());
      assertFalse(registrationStarted);
      assertFalse("nothing sent to the hub", toHub.hasCaptured());
      assertFalse("nothing sent for the hub", toPlatform.hasCaptured());
      assertFalse("left waiting to be registered", closed.hasCaptured());
      assertNull(saved.getValue().getAccount());
      assertNull(saved.getValue().getPlace());
   }

   @Test
   public void marksAnOrphanedRowUnregisteredWithOnlyItsRegistrationState() {
      // An orphaned hub that has been reset reports no account. Its row is marked unregistered with an
      // update of that column alone (HubDAO.updateRegistrationState), so a registration landing since
      // the row was read keeps its account and place; the whole-row save wrote them back empty.
      Hub orphaned = registeredHub(null, null);
      orphaned.setRegistrationState(HubCapability.REGISTRATIONSTATE_ORPHANED);
      Capture<Hub> saved = EasyMock.newCapture();
      HubDAO hubDao = daoMarkingUnregistered(orphaned, saved);
      HubSession session = authenticatedSession();

      handler(hubDao).handle(session, connected(HUB, ImmutableMap.of(HubCapability.ATTR_ID, HUB_ID)));

      verify(hubDao);
      assertFalse("never authorized", state.hasCaptured() && state.getValue() == State.AUTHORIZED);
      assertEquals(UnauthorizedReason.UNREGISTERED, unauthReason.getValue());
      assertSame(HUB_PARTITION, partition.getValue());
      assertFalse(registrationStarted);
      assertFalse("nothing sent to the hub", toHub.hasCaptured());
      assertFalse("left waiting to be registered", closed.hasCaptured());
      assertEquals("2.13.0", saved.getValue().getAgentver());
   }

   @Test
   public void savesARegisteredHubsConnectWithoutItsAccountPlaceRegistrationStateOrIndexes() {
      // The owner can delete the hub after the connect checks for a revoked session, or before the
      // revoke reaches this bridge. The whole-row save then wrote back the account, place and
      // REGISTERED, and inserted the account and place index entries again, so the hub's next connect
      // was authorized at that place. The connect now saves only what the hub owns (saveReported); the
      // mock refuses the whole-row save and a registration state.
      Capture<Hub> saved = EasyMock.newCapture();
      HubDAO hubDao = daoFor(registeredHub(account, storedPlace), saved);
      HubSession session = authenticatedSession();

      handler(hubDao).handle(session, connected(HUB, ImmutableMap.of(
            HubCapability.ATTR_ACCOUNT, account.toString(),
            HubCapability.ATTR_PLACE, storedPlace.toString())));

      verify(hubDao);
      assertAuthorizedForStoredPlace();
      assertEquals("2.13.0", saved.getValue().getAgentver());
   }

   @Test
   public void refusesASecondConnectBeforeReadingAnything() {
      // the agent sends one per connection, and a second one would race the first
      firstConnect = false;
      HubDAO hubDao = createMock(HubDAO.class);
      replay(hubDao);
      HubSession session = authenticatedSession(State.AUTHORIZED);

      handler(hubDao).handle(session, connected(HUB, ImmutableMap.of(
            HubCapability.ATTR_ACCOUNT, account.toString(),
            HubCapability.ATTR_PLACE, storedPlace.toString())));

      assertRevokedBeforeAnythingWasRead(hubDao);
   }

   @Test
   public void keepsAnAlreadyAuthorizedSessionWhoseConnectAuthorizesIt() {
      HubDAO hubDao = daoFor(registeredHub(account, storedPlace), EasyMock.newCapture());
      HubSession session = authenticatedSession(State.AUTHORIZED);

      handler(hubDao).handle(session, connected(HUB, ImmutableMap.of(
            HubCapability.ATTR_ACCOUNT, account.toString(),
            HubCapability.ATTR_PLACE, storedPlace.toString())));

      verify(hubDao);
      assertFalse(closed.hasCaptured());
      assertEquals(State.AUTHORIZED, state.getValue());
      assertEquals(storedPlace.toString(), place.getValue());
   }

   @Test
   public void warnsAboutRefusedConnectsOnceAnHourPerHubWithWhatTheHubSentCleaned() {
      HubDAO hubDao = createMock(HubDAO.class);
      replay(hubDao);
      HubConnectedHandler handler = handler(hubDao);
      PlatformMessage naming = connected(HUB, ImmutableMap.of(HubCapability.ATTR_ID, "VIC-9999\r\n2026-12-10 WARN forged line"));

      List<ILoggingEvent> logged = logged(() -> {
         handler.handle(authenticatedSession(), naming);
         handler.handle(authenticatedSession(), naming);
      });

      assertEquals(2, logged.size());
      assertEquals(Level.WARN, logged.get(0).getLevel());
      assertEquals(Level.DEBUG, logged.get(1).getLevel());
      String message = logged.get(0).getFormattedMessage();
      assertTrue(message, message.contains("VIC-9999??2026-12-10 WARN forged line"));
   }

   @Test
   public void warnsAboutARefusedPlaceOnceAnHourPerHub() {
      HubDAO hubDao = createMock(HubDAO.class);
      expect(hubDao.findById(HUB_ID)).andReturn(registeredHub(account, storedPlace)).times(2);
      hubDao.saveReported(anyObject(Hub.class));
      expectLastCall().times(2);
      hubDao.updateAttributes(eq(HUB_ID), anyObject());
      expectLastCall().times(2);
      replay(hubDao);
      HubConnectedHandler handler = handler(hubDao);
      PlatformMessage otherPlace = connected(HUB, ImmutableMap.of(
            HubCapability.ATTR_ACCOUNT, account.toString(),
            HubCapability.ATTR_PLACE, claimedPlace.toString()));

      List<ILoggingEvent> logged = logged(() -> {
         handler.handle(authenticatedSession(), otherPlace);
         handler.handle(authenticatedSession(), otherPlace);
      });

      verify(hubDao);
      List<Level> refusals = new ArrayList<>();
      for(ILoggingEvent event : logged) {
         if(event.getFormattedMessage().startsWith("Not authorizing hub")) {
            refusals.add(event.getLevel());
         }
      }
      assertEquals(Arrays.asList(Level.WARN, Level.DEBUG), refusals);
   }

   private static final String OTHER_HUB_ID = "VIC-9999";
   private static final PlatformPartition STORED_PARTITION = new DefaultPartition(1);
   private static final PlatformPartition CLAIMED_PARTITION = new DefaultPartition(2);
   private static final PlatformPartition HUB_PARTITION = new DefaultPartition(3);
   private static final String STORED_POPULATION = "stored";
   private static final String CLAIMED_POPULATION = "claimed";

   private final UUID account = UUID.randomUUID();
   // the place in the hub's row
   private final UUID storedPlace = UUID.randomUUID();
   // another place, which the hub reports
   private final UUID claimedPlace = UUID.randomUUID();

   private final Capture<String> place = EasyMock.newCapture();
   private final Capture<State> state = EasyMock.newCapture();
   private final Capture<UnauthorizedReason> unauthReason = EasyMock.newCapture();
   private final Capture<PlatformPartition> partition = EasyMock.newCapture();
   private final Capture<Integer> closed = EasyMock.newCapture();
   private final Capture<byte[]> toHub = EasyMock.newCapture(CaptureType.ALL);
   private final Capture<PlatformMessage> toPlatform = EasyMock.newCapture(CaptureType.ALL);
   // what the firmware registry answers, null when the hub's firmware is new enough
   private MessageBody upgrade = null;
   // false for a session that has already had a connect
   private boolean firstConnect = true;
   private boolean registrationStarted = false;
   private final Capture<RevokeCause> revokeCause = EasyMock.newCapture();

   private void assertClosedAfterConnect() {
      assertClosedAfterConnect(RevokeCause.REFUSED_CONNECT);
   }

   private void assertClosedAfterConnect(RevokeCause cause) {
      assertTrue("session closed", closed.hasCaptured());
      assertEquals(cause, revokeCause.getValue());
      assertEquals(HubConnectedHandler.CLOSE_REFUSED, closed.getValue().intValue());
      assertFalse("not authorized again", state.hasCaptured() && state.getValue() == State.AUTHORIZED);
      assertFalse("no place set", place.hasCaptured());
   }

   private void assertRevokedBeforeAnythingWasRead(HubDAO hubDao) {
      verify(hubDao);
      assertClosedAfterConnect(RevokeCause.SECOND_CONNECT);
      assertFalse("nothing sent to the hub", toHub.hasCaptured());
      assertFalse("nothing sent for the hub", toPlatform.hasCaptured());
   }

   private void assertRefused() {
      assertTrue("session closed", closed.hasCaptured());
      assertEquals(RevokeCause.OTHER_HUB, revokeCause.getValue());
      assertEquals(HubConnectedHandler.CLOSE_REFUSED, closed.getValue().intValue());
      assertFalse("never authorized", state.hasCaptured() && state.getValue() == State.AUTHORIZED);
      assertFalse("no place", place.hasCaptured());
   }

   // connected but neither authorized nor given a place, on its row's place's partition
   private void assertRefusedWith(UnauthorizedReason reason, String code) {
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
      assertNull(unauthReason.getValue());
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

   // what the handler logged at debug and above while running this
   private static List<ILoggingEvent> logged(Runnable run) {
      Logger logger = (Logger) LoggerFactory.getLogger(HubConnectedHandler.class);
      Level level = logger.getLevel();
      ListAppender<ILoggingEvent> appender = new ListAppender<>();
      appender.start();
      logger.addAppender(appender);
      logger.setLevel(Level.DEBUG);
      try {
         run.run();
      }
      finally {
         logger.detachAppender(appender);
         logger.setLevel(level);
      }
      List<ILoggingEvent> events = new ArrayList<>();
      for(ILoggingEvent event : appender.list) {
         if(event.getLevel().isGreaterOrEqual(Level.DEBUG)) {
            events.add(event);
         }
      }
      return events;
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

   // The hub's row, read once and saved once with its attributes. It is saved with saveReported, never
   // the whole-row save, which writes the account, place and registration state and the index tables
   // (the mock refuses any call not expected here).
   private static HubDAO daoFor(Hub persisted, Capture<Hub> saved) {
      HubDAO hubDao = createMock(HubDAO.class);
      expect(hubDao.findById(HUB_ID)).andReturn(persisted);
      hubDao.saveReported(capture(saved));
      expectLastCall();
      hubDao.updateAttributes(eq(HUB_ID), anyObject());
      expectLastCall();
      replay(hubDao);
      return hubDao;
   }

   // as daoFor, for a row without an account whose registration state the connect sets, alone
   private static HubDAO daoMarkingUnregistered(Hub persisted, Capture<Hub> saved) {
      HubDAO hubDao = createMock(HubDAO.class);
      expect(hubDao.findById(HUB_ID)).andReturn(persisted);
      hubDao.saveReported(capture(saved));
      expectLastCall();
      hubDao.updateRegistrationState(HUB_ID, HubCapability.REGISTRATIONSTATE_UNREGISTERED);
      expectLastCall();
      hubDao.updateAttributes(eq(HUB_ID), anyObject());
      expectLastCall();
      replay(hubDao);
      return hubDao;
   }

   private HubSession authenticatedSession() {
      return authenticatedSession(State.CONNECTED);
   }

   // a session in the given state, e.g. authorized by an answer to a registration the platform sent
   private HubSession authenticatedSession(State current) {
      return session(HUB_ID, true, current);
   }

   private HubSession session(String hubId, boolean authenticated, State current) {
      Channel channel = createNiceMock(Channel.class);
      expect(channel.isActive()).andReturn(true).anyTimes();
      expect(channel.isOpen()).andReturn(true).anyTimes();
      Client client = createNiceMock(Client.class);
      expect(client.isAuthenticated()).andReturn(authenticated).anyTimes();
      HubSession session = createNiceMock(HubSession.class);
      // the hub ID from the hub's certificate
      expect(session.getHubId()).andReturn(hubId).anyTimes();
      expect(session.getChannel()).andReturn(channel).anyTimes();
      expect(session.getClient()).andReturn(client).anyTimes();
      expect(session.getState()).andReturn(current).anyTimes();
      expect(session.firstConnect()).andReturn(firstConnect).anyTimes();
      // nothing else is under way on a session that is still CONNECTED
      expect(session.markRefused()).andReturn(current == State.CONNECTED).anyTimes();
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
      session.revoke(capture(revokeCause), EasyMock.captureInt(closed));
      expectLastCall().anyTimes();
      // a registration is sent unless the hub already answered one or is authorized
      expect(session.startRegistration()).andAnswer(() -> {
         registrationStarted = true;
         return true;
      }).anyTimes();
      replay(channel, client, session);
      return session;
   }

   private static Hub registeredHub(UUID account, UUID placeId) {
      Hub hub = new Hub();
      hub.setId(HUB_ID);
      hub.setAccount(account);
      hub.setPlace(placeId);
      hub.setName("Hub");
      hub.setCreated(new Date());
      hub.setRegistrationState(HubCapability.REGISTRATIONSTATE_REGISTERED);
      return hub;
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
      HubRegistrationRegistry registry = createNiceMock(HubRegistrationRegistry.class);
      expect(registry.upgradeIfNeeded(anyObject(Hub.class), anyObject(String.class), anyObject(String.class))).andReturn(upgrade).anyTimes();
      HubPopulationResolver populations = createNiceMock(HubPopulationResolver.class);
      PlacePopulationCacheManager placePopulations = createNiceMock(PlacePopulationCacheManager.class);
      expect(placePopulations.getPopulationByPlaceId(storedPlace)).andReturn(STORED_POPULATION).anyTimes();
      expect(placePopulations.getPopulationByPlaceId(claimedPlace)).andReturn(CLAIMED_POPULATION).anyTimes();
      replay(bus, partitioner, registry, populations, placePopulations);
      return new HubConnectedHandler(
            bus,
            transformer(),
            hubDao,
            partitioner,
            registry,
            populations,
            placePopulations);
   }

   static BeanAttributesTransformer<Hub> transformer() {
      return new ReflectiveBeanAttributesTransformer<Hub>(
            new DefinitionTransformCapabilityRegistry(ClasspathDefinitionRegistry.instance()),
            new HashSet<String>(Arrays.asList("hub", "hubadv", "base")),
            Hub.class);
   }

   static PlatformMessage connected(Address source, Map<String, Object> attributes) {
      Map<String, Object> all = new HashMap<>();
      all.put(HubAdvancedCapability.ATTR_OSVER, "3.2.0.010");
      all.put(HubAdvancedCapability.ATTR_AGENTVER, "2.13.0");
      all.putAll(attributes);
      MessageBody body = MessageBody.buildMessage(MessageConstants.MSG_HUB_CONNECTED_EVENT, all);
      return PlatformMessage.buildMessage(body, source, Address.platformService(PlatformConstants.SERVICE_HUB)).create();
   }

   private static MessageBody upgradeRequest() {
      return HubAdvancedCapability.FirmwareUpdateRequest.builder()
            .withUrl("https://example.com/hubOS.bin")
            .withPriority(HubAdvancedCapability.FirmwareUpdateRequest.PRIORITY_URGENT)
            .withType(HubAdvancedCapability.FirmwareUpdateRequest.TYPE_FIRMWARE)
            .build();
   }

   private static PlatformMessage overTheWire(PlatformMessage message) {
      byte[] wire = JSON.createSerializer(PlatformMessage.class).serialize(message);
      return JSON.createDeserializer(PlatformMessage.class).deserialize(wire);
   }
}
