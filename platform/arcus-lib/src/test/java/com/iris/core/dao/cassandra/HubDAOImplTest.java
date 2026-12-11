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
package com.iris.core.dao.cassandra;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Collections;
import java.util.Date;

import org.easymock.EasyMock;
import org.junit.Before;
import org.junit.Test;

import com.datastax.oss.driver.api.core.DefaultConsistencyLevel;
import com.datastax.oss.driver.api.core.cql.Row;
import com.google.common.collect.ImmutableMap;
import com.iris.capability.registry.CapabilityRegistry;
import com.iris.core.dao.cassandra.RecordingCqlSession.Bound;
import com.iris.io.json.JSON;
import com.iris.messages.capability.HubCapability;
import com.iris.messages.capability.HubConnectionCapability;
import com.iris.platform.partition.Partitioner;

/**
 * The conditional writes of a hub's connection state run at LOCAL_SERIAL, so a hub can
 * be marked online or offline while other datacenters are unreachable. The driver's
 * statements are immutable, so a dropped assignment would leave them at SERIAL without
 * any error: these tests look at the statement that was executed.
 */
public class HubDAOImplTest {
   private static final String HUB_ID = "ABC-1234";

   private RecordingCqlSession cassandra;
   private HubDAOImpl dao;

   @Before
   public void setUp() {
      cassandra = new RecordingCqlSession();
      dao = new HubDAOImpl(cassandra.session, EasyMock.createNiceMock(Partitioner.class), EasyMock.createNiceMock(CapabilityRegistry.class));
   }

   @Test
   public void testConnectedRunsAtLocalSerial() {
      assertEquals(HubConnectionCapability.STATE_ONLINE, dao.connected(HUB_ID).get(HubConnectionCapability.ATTR_STATE));

      assertLocalSerial(" IF state = 'DOWN'");
   }

   @Test
   public void testDisconnectedRunsAtLocalSerial() {
      assertEquals(HubConnectionCapability.STATE_OFFLINE, dao.disconnected(HUB_ID).get(HubConnectionCapability.ATTR_STATE));

      assertLocalSerial(" IF EXISTS");
   }

   @Test
   public void testUpdateConnectionStateRunsAtLocalSerial() {
      assertTrue(dao.updateConnectionState(HUB_ID, HubConnectionCapability.STATE_ONLINE, new Date(), "1765000000000"));

      assertLocalSerial(" IF attributes['hubconn:lastchange'] = ?");
   }

   @Test
   public void testUpdateConnectionStateIfExistsRunsAtLocalSerial() {
      assertTrue(dao.updateConnectionState(HUB_ID, HubConnectionCapability.STATE_HANDSHAKE, new Date(), null));

      assertLocalSerial(" IF EXISTS");
   }

   @Test
   public void testConnectedAsOfRunsAtLocalSerial() {
      assertTrue(dao.connectedAsOf(HUB_ID, new Date(), "1765000000000"));

      Bound write = assertLocalSerial(" IF attributes['hubconn:lastchange'] = ?");
      // hub:state and hubconn:state in the one write
      assertTrue(write.query, write.query.startsWith("UPDATE hub SET state = ?, attributes['hubconn:state'] = ?, "));
      assertEquals(HubCapability.STATE_NORMAL, write.values.get(0));
      assertEquals(JSON.toJson(HubConnectionCapability.STATE_ONLINE), write.values.get(1));
   }

   @Test
   public void testConnectedAsOfIfExistsRunsAtLocalSerial() {
      assertTrue(dao.connectedAsOf(HUB_ID, new Date(), null));

      Bound write = assertLocalSerial(" IF EXISTS");
      assertTrue(write.query, write.query.startsWith("UPDATE hub SET state = ?, attributes['hubconn:state'] = ?, "));
   }

   @Test
   public void testFindConnectionStateReadsHubStateWithIt() {
      String lastChange = JSON.toJson(new Date(1765000000000L));
      Row row = EasyMock.createNiceMock(Row.class);
      EasyMock.expect(row.getString("state")).andReturn(HubCapability.STATE_DOWN);
      EasyMock.expect(row.getMap("attributes", String.class, String.class)).andReturn(ImmutableMap.of(
            HubConnectionCapability.ATTR_STATE, JSON.toJson(HubConnectionCapability.STATE_OFFLINE),
            HubConnectionCapability.ATTR_LASTCHANGE, lastChange,
            "hub:name", JSON.toJson("a hub")
      ));
      EasyMock.replay(row);
      cassandra.results = bound -> RecordingCqlSession.result(true, Collections.singletonList(row));

      assertEquals(
            ImmutableMap.of(
                  HubCapability.ATTR_STATE, JSON.toJson(HubCapability.STATE_DOWN),
                  HubConnectionCapability.ATTR_STATE, JSON.toJson(HubConnectionCapability.STATE_OFFLINE),
                  HubConnectionCapability.ATTR_LASTCHANGE, lastChange
            ),
            dao.findConnectionState(HUB_ID)
      );
      // one read for both
      assertEquals("SELECT attributes, state FROM hub WHERE id = ?", executed().query);
   }

   @Test
   public void testTheRecordedLevelIsTheExecutedStatements() {
      // guards the assertions above: a statement nobody set a level on records none,
      // which is what a write that dropped the returned statement would execute
      dao.findHubModel(HUB_ID);

      assertNull(executed().serialConsistency);
   }

   private Bound assertLocalSerial(String condition) {
      Bound write = executed();
      assertTrue(write.query, write.query.startsWith("UPDATE hub SET ") && write.query.endsWith(condition));
      assertTrue(write.toString(), write.values.contains(HUB_ID));
      assertEquals(write.query, DefaultConsistencyLevel.LOCAL_SERIAL, write.serialConsistency);
      return write;
   }

   private Bound executed() {
      assertEquals(cassandra.executed.toString(), 1, cassandra.executed.size());
      assertEquals(1, cassandra.executed.get(0).size());
      return cassandra.executed.get(0).get(0);
   }
}
