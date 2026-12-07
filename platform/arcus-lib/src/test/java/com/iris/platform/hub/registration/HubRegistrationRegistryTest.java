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
package com.iris.platform.hub.registration;

import static org.easymock.EasyMock.createMock;
import static org.easymock.EasyMock.createNiceMock;
import static org.easymock.EasyMock.expect;
import static org.easymock.EasyMock.replay;
import static org.easymock.EasyMock.verify;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import java.util.Date;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.iris.core.dao.HubRegistrationDAO;
import com.iris.firmware.FirmwareURLBuilder;
import com.iris.firmware.FirmwareUpdateResolver;
import com.iris.messages.model.Hub;
import com.iris.messages.model.HubRegistration;
import com.iris.messages.model.HubRegistration.RegistrationState;

// timeout() runs from scheduleWithFixedDelay, where one exception cancels every later run, so
// "doesn't throw" here is what keeps the watchdog alive
public class HubRegistrationRegistryTest {
   private static final Date LONG_AGO = new Date(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1));

   private HubRegistrationDAO dao;
   private HubRegistrationRegistry registry;

   @SuppressWarnings("unchecked")
   @Before
   public void setUp() {
      dao = createMock(HubRegistrationDAO.class);
      HubRegistrationConfig config = new HubRegistrationConfig();
      config.setUpgradeTimeoutMin(1);
      // start() schedules timeout(); keep it from running on its own during a test
      config.setTimeoutIntervalSec((int) TimeUnit.HOURS.toSeconds(1));
      registry = new HubRegistrationRegistry(dao, config, createNiceMock(FirmwareUpdateResolver.class), createNiceMock(FirmwareURLBuilder.class));
   }

   @After
   public void tearDown() {
      registry.stop();
      verify(dao);
   }

   @Test
   public void evictsAHubDeletedWhileInTheCache() {
      HubRegistration row = staleOnline("ABC-1234");
      expect(dao.findById("ABC-1234")).andReturn(null);  // HubDeletedListener removed the row
      replay(dao);

      registry.online("ABC-1234");
      row.setLastConnected(LONG_AGO);
      registry.timeout();

      assertNull(registry.findHubRegistration("ABC-1234"));
   }

   @Test
   public void aFailingLookupKeepsThatHubForRetryAndStillEvictsTheOthers() {
      HubRegistration failing = staleOnline("ABC-1234");
      HubRegistration other = staleOnline("DEF-5678");
      expect(dao.findById("ABC-1234")).andThrow(new RuntimeException("read timeout"));
      expect(dao.findById("DEF-5678")).andReturn(other);
      replay(dao);

      registry.online("ABC-1234");
      registry.online("DEF-5678");
      failing.setLastConnected(LONG_AGO);
      other.setLastConnected(LONG_AGO);
      registry.timeout();

      assertNotNull(registry.findHubRegistration("ABC-1234"));
      assertNull(registry.findHubRegistration("DEF-5678"));
   }

   @Test
   public void evictsARowLoadedAtStartupWithoutLastConnected() {
      HubRegistration row = new HubRegistration();
      row.setId("ABC-1234");
      row.setState(RegistrationState.ONLINE);
      expect(dao.streamAll()).andReturn(Stream.of(row));
      expect(dao.findById("ABC-1234")).andReturn(row);
      replay(dao);

      registry.start();
      assertNotNull(registry.findHubRegistration("ABC-1234"));
      registry.timeout();

      assertNull(registry.findHubRegistration("ABC-1234"));
   }

   @Test
   public void keepsAHubSeenRecently() {
      staleOnline("ABC-1234");
      replay(dao);

      registry.online("ABC-1234");  // sets lastConnected to now
      registry.timeout();

      assertNotNull(registry.findHubRegistration("ABC-1234"));
   }

   // the row online() loads and caches; the test ages it afterwards, since online() stamps it now
   private HubRegistration staleOnline(String hubId) {
      HubRegistration row = new HubRegistration();
      row.setId(hubId);
      row.setState(RegistrationState.ONLINE);
      expect(dao.findById(hubId)).andReturn(row);
      expect(dao.save(row)).andReturn(row);
      return row;
   }
}
