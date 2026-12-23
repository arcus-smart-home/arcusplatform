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
package com.iris.hubcom.server.ssl;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.easymock.EasyMock;
import org.junit.Before;
import org.junit.Test;

import com.iris.bridge.server.config.BridgeServerConfig;
import com.iris.core.dao.HubBlacklistDAO;

public class HubTrustManagerFactoryAllowlistTest {
   private BridgeServerConfig serverConfig;
   private TrustConfig trustConfig;

   @Before
   public void setUp() {
      // the shipped hub-bridge settings
      serverConfig = new BridgeServerConfig();
      serverConfig.setTlsServer(true);
      serverConfig.setTlsNeedClientAuth(true);
      trustConfig = new TrustConfig();
      trustConfig.setTlsServerTruststoreFilepath("truststore.jks");
      trustConfig.setTlsServerTruststorePassword("");
   }

   @Test
   public void aListCanBeEnforcedWithTheShippedSettings() {
      HubTrustManagerFactoryImpl.checkAllowlistCanBeEnforced(serverConfig, trustConfig, new HubAllowlist("ABC-1234"));
   }

   @Test
   public void noListNeedsNoClientCertificates() {
      serverConfig.setTlsServer(false);
      serverConfig.setTlsNeedClientAuth(false);
      HubTrustManagerFactoryImpl.checkAllowlistCanBeEnforced(serverConfig, trustConfig, new HubAllowlist());
   }

   @Test
   public void refusesAListWithoutTls() {
      serverConfig.setTlsServer(false);
      assertCannotBeEnforced();
   }

   @Test
   public void refusesAListWhenClientCertificatesAreOptional() {
      serverConfig.setTlsNeedClientAuth(false);
      serverConfig.setTlsRequestClientAuth(true);
      assertCannotBeEnforced();
   }

   @Test
   public void refusesAListWhenTlsIsTerminatedElsewhere() {
      serverConfig.setAllowForwardedSsl(true);
      assertCannotBeEnforced();
   }

   @Test
   public void refusesAListWithoutATruststore() {
      trustConfig.setTlsServerTruststoreFilepath(null);
      assertCannotBeEnforced();
   }

   @Test
   public void theFactoryRefusesToStart() throws Exception {
      // checked before the truststore is loaded, so this fails on the setting, not the file
      serverConfig.setTlsNeedClientAuth(false);
      try {
         new HubTrustManagerFactoryImpl(serverConfig, trustConfig, EasyMock.createNiceMock(HubBlacklistDAO.class), new HubAllowlist("ABC-1234"));
         fail("started with a list it can't enforce");
      }
      catch (IllegalStateException expected) {
         assertTrue(expected.getMessage(), expected.getMessage().contains(HubAllowlist.PROP_ALLOWED_HUBS));
      }
   }

   private void assertCannotBeEnforced() {
      try {
         HubTrustManagerFactoryImpl.checkAllowlistCanBeEnforced(serverConfig, trustConfig, new HubAllowlist("ABC-1234"));
         fail("accepted a list it can't enforce");
      }
      catch (IllegalStateException expected) {
         assertTrue(expected.getMessage(), expected.getMessage().contains(HubAllowlist.PROP_ALLOWED_HUBS));
      }
   }
}
