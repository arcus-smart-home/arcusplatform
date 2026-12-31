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
package com.iris.platform.subsystem.pairing;

import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.iris.io.json.JSON;
import com.iris.platform.subsystem.pairing.state.PairingStateName;
import com.iris.platform.subsystem.pairing.state.PairingSubsystemTestCase;

/** A pending change asked of the hub stops counting once the hub has had its chance to answer. */
public class HubPairingInfoExpiryTest extends PairingSubsystemTestCase {

   private long requestTimeoutMs;

   @Before
   public void saveConfig() {
      requestTimeoutMs = PairingUtils.config().getRequestTimeoutMs();
   }

   @After
   public void restoreConfig() {
      PairingUtils.config().setRequestTimeoutMs(requestTimeoutMs);
   }

   @Test
   public void testPendingFactoryResetExpiresAfterTwiceTheRequestTimeout() throws Exception {
      PairingUtils.config().setRequestTimeoutMs(TimeUnit.SECONDS.toMillis(30));
      expectLoadProductAndReturn(productZWave()).anyTimes();
      expectCurrentProductAndReturn(productZWave()).anyTimes();
      replay();
      stageSearchingHub();

      long before = System.currentTimeMillis();
      factoryReset();
      long after = System.currentTimeMillis();

      HubPairingInfo info = PairingUtils.getHubPairingInfo(context).get();
      assertEquals(PairingStateName.FactoryResetSteps, info.getPending());
      assertTrue(info.getExpires() >= before + TimeUnit.SECONDS.toMillis(60));
      assertTrue(info.getExpires() <= after + TimeUnit.SECONDS.toMillis(60));
      assertFalse(info.isExpired(info.getExpires() - 1));
      assertTrue(info.isExpired(info.getExpires()));
   }

   @Test
   public void testPendingChangeSavedBeforeExpiriesHasExpired() {
      HubPairingInfo info = JSON.fromJson("{\"pending\":\"FactoryResetSteps\",\"productAddress\":\"SERV:product:test\",\"version\":5}", HubPairingInfo.class);

      assertEquals(PairingStateName.FactoryResetSteps, info.getPending());
      assertEquals(0, info.getExpires());
      assertTrue(info.isExpired(System.currentTimeMillis()));
   }

   @Test
   public void testExpiryIsSaved() {
      HubPairingInfo info = new HubPairingInfo(PairingStateName.Searching, "SERV:product:test", 5, 123456789L);

      assertEquals(123456789L, JSON.fromJson(JSON.toJson(info), HubPairingInfo.class).getExpires());
   }
}
