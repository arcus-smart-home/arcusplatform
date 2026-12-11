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
package com.iris.platform.services.hub;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.easymock.EasyMock;
import org.junit.Before;
import org.junit.Test;

import com.google.common.collect.ImmutableMap;
import com.iris.core.dao.HubDAO;
import com.iris.core.messaging.memory.InMemoryPlatformMessageBus;
import com.iris.io.json.JSON;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.HubCapability;
import com.iris.messages.capability.HubConnectionCapability;
import com.iris.messages.model.Fixtures;
import com.iris.messages.model.Hub;
import com.iris.messages.type.Population;
import com.iris.platform.partition.Partitioner;
import com.iris.population.PlacePopulationCacheManager;

/**
 * On its periodic connected check, the registry sets a hub ONLINE that a hub-bridge
 * reports as authorized but whose record says otherwise. Without that, a hub whose
 * ONLINE write failed while it connected stayed at HANDSHAKE until it reconnected.
 */
public class HubRegistryAuthorizedRepairTest {
   private static final String BRIDGE = "hub-bridge-0";
   private static final long CHECK_INTERVAL_MS = TimeUnit.MINUTES.toMillis(new HubRegistryConfig().getConnectedCheckIntervalMin());

   private FakeClock clock;
   private HubDAO hubDao;
   private InMemoryPlatformMessageBus platformBus;
   private HubRegistry registry;
   private Hub hub;

   @Before
   public void setUp() {
      clock = new FakeClock(1_000_000L);
      hubDao = EasyMock.createStrictMock(HubDAO.class);
      platformBus = new InMemoryPlatformMessageBus();
      PlacePopulationCacheManager populations = EasyMock.createNiceMock(PlacePopulationCacheManager.class);
      EasyMock.expect(populations.getPopulationByPlaceId(EasyMock.anyObject(UUID.class))).andReturn(Population.NAME_GENERAL).anyTimes();
      EasyMock.replay(populations);
      registry = new HubRegistry(clock, hubDao, EasyMock.createNiceMock(Partitioner.class), platformBus, new HubRegistryConfig(), populations);

      hub = Fixtures.createHub();
      hub.setId("HUB-0001");
   }

   @Test
   public void testAuthorizedHubLeftAtHandshakeIsRepaired() throws Exception {
      expectTracked();
      // the bridge's clock, which isn't this service's
      long reportedAt = 5_000_000L;
      String stored = expectStored(HubCapability.STATE_NORMAL, HubConnectionCapability.STATE_HANDSHAKE, reportedAt - 60_000);
      EasyMock.expect(hubDao.updateConnectionState(hub.getId(), HubConnectionCapability.STATE_ONLINE, new Date(reportedAt), stored)).andReturn(true);
      EasyMock.expect(hubDao.findById(hub.getId())).andReturn(hub);
      EasyMock.replay(hubDao);

      registry.online(hub.getId(), 0, BRIDGE, true, reportedAt - 30_000);
      registry.online(hub.getId(), 0, BRIDGE, true, reportedAt);
      // heartbeats alone don't touch the record
      registry.recheckConnectedState();
      assertNull(platformBus.poll());

      clock.advance(CHECK_INTERVAL_MS + 1);
      registry.recheckConnectedState();

      PlatformMessage valueChange = platformBus.take();
      assertEquals(Capability.EVENT_VALUE_CHANGE, valueChange.getMessageType());
      assertEquals(Address.hubService(hub.getId(), "hub"), valueChange.getSource());
      assertEquals(hub.getPlace().toString(), valueChange.getPlaceId());
      Map<String, Object> attributes = valueChange.getValue().getAttributes();
      assertEquals(HubConnectionCapability.STATE_ONLINE, attributes.get(HubConnectionCapability.ATTR_STATE));
      assertEquals(new Date(reportedAt), HubConnectionCapability.TYPE_LASTCHANGE.coerce(attributes.get(HubConnectionCapability.ATTR_LASTCHANGE)));
      // hub:state was NORMAL already
      assertFalse(attributes.containsKey(HubCapability.ATTR_STATE));
      assertNull(platformBus.poll());
      EasyMock.verify(hubDao);
   }

   @Test
   public void testAuthorizedHubMarkedDownIsRepairedInOneWrite() throws Exception {
      expectTracked();
      long reportedAt = 5_000_000L;
      String stored = expectStored(HubCapability.STATE_DOWN, HubConnectionCapability.STATE_OFFLINE, reportedAt - 60_000);
      EasyMock.expect(hubDao.connectedAsOf(hub.getId(), new Date(reportedAt), stored)).andReturn(true);
      EasyMock.expect(hubDao.findById(hub.getId())).andReturn(hub);
      EasyMock.replay(hubDao);

      registry.online(hub.getId(), 0, BRIDGE, true, reportedAt);
      clock.advance(CHECK_INTERVAL_MS + 1);
      registry.recheckConnectedState();

      Map<String, Object> attributes = platformBus.take().getValue().getAttributes();
      assertEquals(HubCapability.STATE_NORMAL, attributes.get(HubCapability.ATTR_STATE));
      assertEquals(HubConnectionCapability.STATE_ONLINE, attributes.get(HubConnectionCapability.ATTR_STATE));
      assertNull(platformBus.poll());
      EasyMock.verify(hubDao);
   }

   @Test
   public void testNewerStoredStateIsLeftAlone() {
      expectTracked();
      long reportedAt = 5_000_000L;
      // the hub reconnected after the heartbeat and is handshaking again
      expectStored(HubCapability.STATE_NORMAL, HubConnectionCapability.STATE_HANDSHAKE, reportedAt + 1);
      EasyMock.replay(hubDao);

      registry.online(hub.getId(), 0, BRIDGE, true, reportedAt);
      clock.advance(CHECK_INTERVAL_MS + 1);
      registry.recheckConnectedState();

      assertNull(platformBus.poll());
      EasyMock.verify(hubDao);
   }

   @Test
   public void testOnlineHubCostsOneRead() {
      expectTracked();
      long reportedAt = 5_000_000L;
      expectStored(HubCapability.STATE_NORMAL, HubConnectionCapability.STATE_ONLINE, reportedAt - 60_000);
      EasyMock.replay(hubDao);

      registry.online(hub.getId(), 0, BRIDGE, true, reportedAt);
      clock.advance(CHECK_INTERVAL_MS + 1);
      registry.recheckConnectedState();

      assertNull(platformBus.poll());
      // the strict mock: no write, and no connected() on top of the read
      EasyMock.verify(hubDao);
   }

   @Test
   public void testUnauthorizedHubIsNotRepaired() {
      expectTracked();
      // only today's check, which applies to a record marked DOWN
      expectAssertConnected();
      EasyMock.replay(hubDao);

      registry.online(hub.getId(), 0, BRIDGE, false, 5_000_000L);
      clock.advance(CHECK_INTERVAL_MS + 1);
      registry.recheckConnectedState();

      assertNull(platformBus.poll());
      EasyMock.verify(hubDao);
   }

   @Test
   public void testHubAuthorizedOnOneBridgeAndNotOnAnotherIsNotRepaired() {
      // it moved bridges: the old one hasn't noticed and still reports its dead session
      expectTracked();
      expectAssertConnected();
      EasyMock.replay(hubDao);

      registry.online(hub.getId(), 0, "hub-bridge-1", false, 4_999_000L);
      registry.online(hub.getId(), 0, BRIDGE, true, 5_000_000L);
      clock.advance(CHECK_INTERVAL_MS + 1);
      registry.recheckConnectedState();

      assertNull(platformBus.poll());
      EasyMock.verify(hubDao);
   }

   @Test
   public void testOlderBridgeWithoutTheListOnlyGetsTheDownCheck() {
      expectTracked();
      expectAssertConnected();
      EasyMock.replay(hubDao);

      registry.online(hub.getId(), 0, BRIDGE);
      clock.advance(CHECK_INTERVAL_MS + 1);
      registry.recheckConnectedState();

      assertNull(platformBus.poll());
      EasyMock.verify(hubDao);
   }

   @Test
   public void testAReportIsOnlyGoodForOneCheck() {
      expectTracked();
      long reportedAt = 5_000_000L;
      expectStored(HubCapability.STATE_NORMAL, HubConnectionCapability.STATE_ONLINE, reportedAt - 60_000);
      // second check: nothing said it was authorized since the first
      expectAssertConnected();
      EasyMock.replay(hubDao);

      registry.online(hub.getId(), 0, BRIDGE, true, reportedAt);
      clock.advance(CHECK_INTERVAL_MS + 1);
      registry.recheckConnectedState();

      registry.online(hub.getId(), 0, BRIDGE);
      clock.advance(CHECK_INTERVAL_MS + 1);
      registry.recheckConnectedState();

      assertNull(platformBus.poll());
      EasyMock.verify(hubDao);
   }

   @Test
   public void testFailedRepairIsRetriedOnTheNextCheck() throws Exception {
      expectTracked();
      long reportedAt = 5_000_000L;
      EasyMock.expect(hubDao.findConnectionState(hub.getId())).andThrow(new RuntimeException("cassandra unavailable"));
      String stored = expectStored(HubCapability.STATE_NORMAL, HubConnectionCapability.STATE_HANDSHAKE, reportedAt - 60_000);
      EasyMock.expect(hubDao.updateConnectionState(hub.getId(), HubConnectionCapability.STATE_ONLINE, new Date(reportedAt + 1000), stored)).andReturn(true);
      EasyMock.expect(hubDao.findById(hub.getId())).andReturn(hub);
      EasyMock.replay(hubDao);

      registry.online(hub.getId(), 0, BRIDGE, true, reportedAt);
      clock.advance(CHECK_INTERVAL_MS + 1);
      registry.recheckConnectedState();
      assertNull(platformBus.poll());

      registry.online(hub.getId(), 0, BRIDGE, true, reportedAt + 1000);
      clock.advance(CHECK_INTERVAL_MS + 1);
      registry.recheckConnectedState();

      assertEquals(Capability.EVENT_VALUE_CHANGE, platformBus.take().getMessageType());
      EasyMock.verify(hubDao);
   }

   /** The first heartbeat starts tracking the hub, which asserts it isn't marked DOWN. */
   private void expectTracked() {
      expectAssertConnected();
   }

   private void expectAssertConnected() {
      EasyMock.expect(hubDao.connected(hub.getId())).andReturn(ImmutableMap.of());
   }

   /** @return the stored lastchange JSON, as passed to the conditional write */
   private String expectStored(String hubState, String state, long lastChange) {
      String stored = JSON.toJson(new Date(lastChange));
      Map<String, String> record = new HashMap<>();
      record.put(HubCapability.ATTR_STATE, JSON.toJson(hubState));
      record.put(HubConnectionCapability.ATTR_STATE, JSON.toJson(state));
      record.put(HubConnectionCapability.ATTR_LASTCHANGE, stored);
      EasyMock.expect(hubDao.findConnectionState(hub.getId())).andReturn(record);
      return stored;
   }

   private static final class FakeClock extends Clock {
      private long now;

      FakeClock(long now) {
         this.now = now;
      }

      void advance(long ms) {
         now += ms;
      }

      @Override
      public long millis() {
         return now;
      }

      @Override
      public Instant instant() {
         return Instant.ofEpochMilli(now);
      }

      @Override
      public ZoneId getZone() {
         return ZoneOffset.UTC;
      }

      @Override
      public Clock withZone(ZoneId zone) {
         return this;
      }
   }
}
