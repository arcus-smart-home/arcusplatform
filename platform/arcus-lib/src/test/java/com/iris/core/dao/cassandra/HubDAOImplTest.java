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

import java.util.Date;

import org.easymock.EasyMock;
import org.junit.Before;
import org.junit.Test;

import com.datastax.oss.driver.api.core.DefaultConsistencyLevel;
import com.iris.capability.registry.CapabilityRegistry;
import com.iris.core.dao.cassandra.RecordingCqlSession.Bound;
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
   public void testTheRecordedLevelIsTheExecutedStatements() {
      // guards the assertions above: a statement nobody set a level on records none,
      // which is what a write that dropped the returned statement would execute
      dao.findHubModel(HUB_ID);

      assertNull(executed().serialConsistency);
   }

   private void assertLocalSerial(String condition) {
      Bound write = executed();
      assertTrue(write.query, write.query.startsWith("UPDATE hub SET ") && write.query.endsWith(condition));
      assertTrue(write.toString(), write.values.contains(HUB_ID));
      assertEquals(write.query, DefaultConsistencyLevel.LOCAL_SERIAL, write.serialConsistency);
   }

   private Bound executed() {
      assertEquals(cassandra.executed.toString(), 1, cassandra.executed.size());
      assertEquals(1, cassandra.executed.get(0).size());
      return cassandra.executed.get(0).get(0);
   }
}
