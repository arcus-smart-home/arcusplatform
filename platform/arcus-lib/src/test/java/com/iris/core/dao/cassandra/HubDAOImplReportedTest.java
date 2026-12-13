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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.time.Instant;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import org.easymock.EasyMock;
import org.junit.Test;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.iris.capability.registry.CapabilityRegistry;
import com.iris.core.dao.cassandra.RecordingCqlSession.Bound;
import com.iris.messages.capability.HubCapability;
import com.iris.messages.model.Hub;
import com.iris.platform.partition.Partitioner;

/**
 * A hub's own Reports and ValueChanges are saved with saveReported. The hub can be deleted between
 * the read and that save, and the whole-row save they used to get then wrote back its account, place
 * and registration state as read and, finding no row, inserted its account and place index entries
 * again, so the hub was registered at its place once more.
 */
public class HubDAOImplReportedTest {
   private static final String HUB_ID = "ABC-1234";

   @Test
   public void savesTheColumnsAReportCanChange() {
      RecordingCqlSession cassandra = new RecordingCqlSession();
      Hub hub = registeredHub();

      dao(cassandra).saveReported(hub);

      assertEquals(cassandra.executed.toString(), 1, cassandra.executed.size());
      assertEquals("one statement, not a batch with index tables", 1, cassandra.executed.get(0).size());
      Bound update = cassandra.executed.get(0).get(0);
      assertEquals(
            "UPDATE hub SET modified = ?, tags = ?, imageMap = ?, state = ?, caps = ?, name = ?, vendor = ?, model = ?, " +
            "serialNum = ?, hardwareVer = ?, macAddress = ?, mfgInfo = ?, firmwareGroup = ?, osVer = ?, agentVer = ?, " +
            "bootloaderVer = ?, lastDeviceAddRemove = ?, lastReset = ? WHERE id = ?",
            update.query);
      assertTrue(update.values.get(0) instanceof Instant);
      assertEquals(
            Arrays.asList(
                  hub.getTags(), hub.getImages(), HubCapability.STATE_NORMAL, hub.getCaps(), "Hall", "Centralite", "IH300",
                  "serial", "2", "00:16:A2:00:00:01", "mfg", "beta", "2.2.0.009", "2.2.0.009", "1.0", hub.getLastDeviceAddRemove(),
                  hub.getLastReset(), HUB_ID
            ),
            update.values.subList(1, update.values.size()));
   }

   @Test
   public void aReportSavedAfterTheHubWasDeletedWritesNoAccountPlaceRegistrationOrIndex() {
      // the row is gone, so a read would find nothing; the hub is as it was read before the delete
      RecordingCqlSession cassandra = new RecordingCqlSession();
      Hub hub = registeredHub();

      dao(cassandra).saveReported(hub);

      // nothing is read, so the missing row can't lead to index inserts, and nothing the
      // registration set is written; what is left is a row without account, place or registration
      // state (see HubDAO.saveReported)
      for(List<Bound> executed : cassandra.executed) {
         for(Bound statement : executed) {
            String query = statement.query.toLowerCase();
            assertTrue(query, query.startsWith("update hub set "));
            assertFalse(query, query.contains(" if "));
            for(String column : new String[] { "accountid", "placeid", "registrationstate", "partitionid" }) {
               assertFalse(column + " in " + query, query.contains(column));
            }
            assertFalse(statement.values.toString(), statement.values.contains(hub.getAccount()));
            assertFalse(statement.values.toString(), statement.values.contains(hub.getPlace()));
            assertFalse(statement.values.toString(), statement.values.contains(HubCapability.REGISTRATIONSTATE_REGISTERED));
         }
      }
   }

   private static HubDAOImpl dao(RecordingCqlSession cassandra) {
      return new HubDAOImpl(cassandra.session, EasyMock.createNiceMock(Partitioner.class), EasyMock.createNiceMock(CapabilityRegistry.class));
   }

   // a hub's row as the report path reads it, merged with a report
   private static Hub registeredHub() {
      Hub hub = new Hub();
      hub.setId(HUB_ID);
      hub.setCreated(new Date());
      hub.setAccount(UUID.randomUUID());
      hub.setPlace(UUID.randomUUID());
      hub.setRegistrationState(HubCapability.REGISTRATIONSTATE_REGISTERED);
      hub.setTags(ImmutableSet.of("tag"));
      hub.setImages(ImmutableMap.of("icon", UUID.randomUUID()));
      hub.setState(HubCapability.STATE_NORMAL);
      hub.setCaps(ImmutableSet.of("base", "hub"));
      hub.setName("Hall");
      hub.setVendor("Centralite");
      hub.setModel("IH300");
      hub.setSerialNum("serial");
      hub.setHardwarever("2");
      hub.setMac("00:16:A2:00:00:01");
      hub.setMfgInfo("mfg");
      hub.setFirmwareGroup("beta");
      hub.setOsver("2.2.0.009");
      hub.setAgentver("2.2.0.009");
      hub.setBootloaderVer("1.0");
      hub.setLastDeviceAddRemove(UUID.randomUUID());
      hub.setLastReset(UUID.randomUUID());
      return hub;
   }
}
