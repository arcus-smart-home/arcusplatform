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
import static org.junit.Assert.assertTrue;

import java.util.Date;
import java.util.HashMap;
import java.util.Map;

import org.easymock.EasyMock;
import org.junit.Before;
import org.junit.Test;

import com.google.common.collect.ImmutableMap;
import com.iris.core.dao.HubDAO;
import com.iris.io.json.JSON;
import com.iris.messages.capability.HubCapability;
import com.iris.messages.capability.HubConnectionCapability;
import com.iris.platform.services.hub.HubConnectionState.Online;
import com.iris.platform.services.hub.HubConnectionState.Outcome;

public class HubConnectionStateTest {
   private static final String HUB_ID = "ABC-1234";
   private static final Date AS_OF = new Date(100_000L);

   private HubDAO hubDao;

   @Before
   public void setUp() {
      hubDao = EasyMock.createStrictMock(HubDAO.class);
   }

   @Test
   public void testIsStale() {
      Date earlier = new Date(1000L);
      Date later = new Date(2000L);
      String handshake = HubConnectionCapability.STATE_HANDSHAKE;
      String online = HubConnectionCapability.STATE_ONLINE;
      String offline = HubConnectionCapability.STATE_OFFLINE;

      assertTrue(HubConnectionState.isStale(online, later, handshake, earlier));
      assertTrue(HubConnectionState.isStale(offline, later, online, earlier));
      assertTrue(HubConnectionState.isStale(online, later, handshake, later));
      assertFalse(HubConnectionState.isStale(handshake, earlier, online, later));
      assertFalse(HubConnectionState.isStale(handshake, later, online, later));
      assertFalse(HubConnectionState.isStale(online, later, offline, later));
      // nothing to compare against
      assertFalse(HubConnectionState.isStale(null, null, handshake, earlier));
      assertFalse(HubConnectionState.isStale(online, later, handshake, null));
   }

   @Test
   public void testHandshakeOnAnUpHubIsSetOnline() {
      String stored = expectStored(HubCapability.STATE_NORMAL, HubConnectionCapability.STATE_HANDSHAKE, AS_OF.getTime() - 1000);
      EasyMock.expect(hubDao.updateConnectionState(HUB_ID, HubConnectionCapability.STATE_ONLINE, AS_OF, stored)).andReturn(true);
      EasyMock.replay(hubDao);

      Online result = HubConnectionState.ensureOnline(hubDao, HUB_ID, AS_OF, false);

      assertEquals(Outcome.REPAIRED, result.outcome);
      assertEquals(HubConnectionCapability.STATE_HANDSHAKE, result.stored.state);
      // hub:state was NORMAL already, so it didn't change
      assertEquals(
            ImmutableMap.of(HubConnectionCapability.ATTR_STATE, HubConnectionCapability.STATE_ONLINE, HubConnectionCapability.ATTR_LASTCHANGE, AS_OF),
            result.changes
      );
      EasyMock.verify(hubDao);
   }

   @Test
   public void testOfflineOnADownHubIsSetNormalAndOnlineInOneWrite() {
      String stored = expectStored(HubCapability.STATE_DOWN, HubConnectionCapability.STATE_OFFLINE, AS_OF.getTime() - 1000);
      EasyMock.expect(hubDao.connectedAsOf(HUB_ID, AS_OF, stored)).andReturn(true);
      EasyMock.replay(hubDao);

      Online result = HubConnectionState.ensureOnline(hubDao, HUB_ID, AS_OF, false);

      assertEquals(Outcome.REPAIRED, result.outcome);
      assertEquals(
            ImmutableMap.of(
                  HubCapability.ATTR_STATE, HubCapability.STATE_NORMAL,
                  HubConnectionCapability.ATTR_STATE, HubConnectionCapability.STATE_ONLINE,
                  HubConnectionCapability.ATTR_LASTCHANGE, AS_OF
            ),
            result.changes
      );
      EasyMock.verify(hubDao);
   }

   @Test
   public void testOnlineOnADownHubIsSetNormal() {
      // e.g. a save of a hub read before it connected put DOWN back
      String stored = expectStored(HubCapability.STATE_DOWN, HubConnectionCapability.STATE_ONLINE, AS_OF.getTime() - 1000);
      EasyMock.expect(hubDao.connectedAsOf(HUB_ID, AS_OF, stored)).andReturn(true);
      EasyMock.replay(hubDao);

      Online result = HubConnectionState.ensureOnline(hubDao, HUB_ID, AS_OF, false);

      assertEquals(Outcome.REPAIRED, result.outcome);
      assertEquals(HubCapability.STATE_NORMAL, result.changes.get(HubCapability.ATTR_STATE));
      EasyMock.verify(hubDao);
   }

   @Test
   public void testNewerHandshakeIsLeftAlone() {
      expectStored(HubCapability.STATE_NORMAL, HubConnectionCapability.STATE_HANDSHAKE, AS_OF.getTime() + 1);
      EasyMock.replay(hubDao);

      Online result = HubConnectionState.ensureOnline(hubDao, HUB_ID, AS_OF, false);

      assertEquals(Outcome.UNCHANGED, result.outcome);
      assertTrue(result.changes.isEmpty());
      EasyMock.verify(hubDao);
   }

   @Test
   public void testNewerOfflineIsLeftAlone() {
      expectStored(HubCapability.STATE_DOWN, HubConnectionCapability.STATE_OFFLINE, AS_OF.getTime() + 1);
      EasyMock.replay(hubDao);

      assertEquals(Outcome.UNCHANGED, HubConnectionState.ensureOnline(hubDao, HUB_ID, AS_OF, false).outcome);
      EasyMock.verify(hubDao);
   }

   @Test
   public void testOnlineIsOnlyReadUnlessConfirming() {
      expectStored(HubCapability.STATE_NORMAL, HubConnectionCapability.STATE_ONLINE, AS_OF.getTime() - 1000);
      EasyMock.replay(hubDao);

      assertEquals(Outcome.UNCHANGED, HubConnectionState.ensureOnline(hubDao, HUB_ID, AS_OF, false).outcome);
      EasyMock.verify(hubDao);
   }

   @Test
   public void testConfirmingMovesLastChangeUp() {
      String stored = expectStored(HubCapability.STATE_NORMAL, HubConnectionCapability.STATE_ONLINE, AS_OF.getTime() - 1000);
      EasyMock.expect(hubDao.updateConnectionState(HUB_ID, HubConnectionCapability.STATE_ONLINE, AS_OF, stored)).andReturn(true);
      EasyMock.replay(hubDao);

      Online result = HubConnectionState.ensureOnline(hubDao, HUB_ID, AS_OF, true);

      assertEquals(Outcome.CONFIRMED, result.outcome);
      assertTrue(result.changes.isEmpty());
      EasyMock.verify(hubDao);
   }

   @Test
   public void testRecordWithoutConnectionStateIsWrittenIfItExists() {
      EasyMock.expect(hubDao.findConnectionState(HUB_ID)).andReturn(ImmutableMap.of());
      EasyMock.expect(hubDao.updateConnectionState(HUB_ID, HubConnectionCapability.STATE_ONLINE, AS_OF, null)).andReturn(true);
      EasyMock.replay(hubDao);

      assertEquals(Outcome.REPAIRED, HubConnectionState.ensureOnline(hubDao, HUB_ID, AS_OF, false).outcome);
      EasyMock.verify(hubDao);
   }

   @Test
   public void testReconnectBetweenReadAndWriteWins() {
      // the write's condition fails because a HANDSHAKE from a reconnect landed first
      String stored = expectStored(HubCapability.STATE_NORMAL, HubConnectionCapability.STATE_HANDSHAKE, AS_OF.getTime() - 1000);
      EasyMock.expect(hubDao.updateConnectionState(HUB_ID, HubConnectionCapability.STATE_ONLINE, AS_OF, stored)).andReturn(false);
      expectStored(HubCapability.STATE_NORMAL, HubConnectionCapability.STATE_HANDSHAKE, AS_OF.getTime() + 500);
      EasyMock.replay(hubDao);

      assertEquals(Outcome.UNCHANGED, HubConnectionState.ensureOnline(hubDao, HUB_ID, AS_OF, false).outcome);
      EasyMock.verify(hubDao);
   }

   @Test
   public void testGivesUpWhenTheStateKeepsChanging() {
      for(int i = 0; i < HubConnectionState.MAX_ATTEMPTS; i++) {
         String stored = expectStored(HubCapability.STATE_NORMAL, HubConnectionCapability.STATE_HANDSHAKE, AS_OF.getTime() - 1000 + i);
         EasyMock.expect(hubDao.updateConnectionState(HUB_ID, HubConnectionCapability.STATE_ONLINE, AS_OF, stored)).andReturn(false);
      }
      EasyMock.replay(hubDao);

      Online result = HubConnectionState.ensureOnline(hubDao, HUB_ID, AS_OF, false);

      assertEquals(Outcome.CONTENDED, result.outcome);
      assertTrue(result.changes.isEmpty());
      EasyMock.verify(hubDao);
   }

   /** @return the stored lastchange JSON, as passed to the conditional write */
   private String expectStored(String hubState, String state, long lastChange) {
      String stored = JSON.toJson(new Date(lastChange));
      Map<String, String> record = new HashMap<>();
      record.put(HubCapability.ATTR_STATE, JSON.toJson(hubState));
      record.put(HubConnectionCapability.ATTR_STATE, JSON.toJson(state));
      record.put(HubConnectionCapability.ATTR_LASTCHANGE, stored);
      EasyMock.expect(hubDao.findConnectionState(HUB_ID)).andReturn(record);
      return stored;
   }
}
