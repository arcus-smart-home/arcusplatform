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

import com.google.common.collect.ImmutableMap;
import com.iris.messages.MessageBody;
import com.iris.messages.capability.BridgeCapability;
import com.iris.messages.capability.DeviceCapability;
import com.iris.messages.capability.HubCapability.PairingRequestRequest;
import com.iris.messages.capability.HubCapability.UnpairingRequestRequest;
import com.iris.messages.model.Model;
import com.iris.messages.model.test.ModelFixtures;
import com.iris.platform.pairing.PairingDuration;
import com.iris.platform.subsystem.pairing.state.PairingSubsystemTestCase;
import com.iris.prodcat.ProductCatalogEntry;

/**
 * A pairing duration from the product catalog or the configuration is held to
 * PairingDuration's bounds before it goes to the hub or a bridge.
 */
public class PairingDurationBoundsTest extends PairingSubsystemTestCase {
   private static final int TEN_DAYS_MS = (int) TimeUnit.DAYS.toMillis(10);

   private Model hub;
   private long configuredTimeoutMs;

   @Before
   public void stage() throws Exception {
      // PairingUtils holds on to the first PairingConfig it finds, so change that one and put it back
      configuredTimeoutMs = PairingUtils.config().getPairingTimeoutMs();
      start();
      hub = addModel(ModelFixtures.createHubAttributes());
   }

   @After
   public void restoreConfig() {
      PairingUtils.config().setPairingTimeoutMs(configuredTimeoutMs);
   }

   @Test
   public void testStartPairingOverLongProductTimeoutIsClamped() {
      expectLoadProductAndReturn(productBuilder().zigbee().withPairingTimeoutMs(TEN_DAYS_MS).build()).anyTimes();
      replay();

      startPairing();

      assertEquals(PairingDuration.MAX_MS, hubPairingTimeout());
   }

   @Test
   public void testSearchNegativeProductTimeoutIsClamped() {
      expectLoadProductAndReturn(productBuilder().zigbee().withPairingTimeoutMs(-1).build()).anyTimes();
      replay();

      search(productAddress, ImmutableMap.of());

      assertEquals(PairingDuration.MIN_MS, hubPairingTimeout());
   }

   @Test
   public void testSearchWithoutAProductTimeoutUsesTheClampedDefault() {
      PairingUtils.config().setPairingTimeoutMs(TimeUnit.DAYS.toMillis(10));
      expectLoadProductAndReturn(productBuilder().zigbee().build()).anyTimes();
      replay();

      search(productAddress, ImmutableMap.of());

      assertEquals(PairingDuration.MAX_MS, hubPairingTimeout());
   }

   @Test
   public void testGenericSearchUsesTheClampedDefault() {
      PairingUtils.config().setPairingTimeoutMs(-1);
      replay();

      search();

      assertEquals(PairingDuration.MIN_MS, hubPairingTimeout());
   }

   @Test
   public void testBridgePairingTimeoutIsClamped() {
      addModel(ModelFixtures.buildDeviceAttributes(BridgeCapability.NAMESPACE).put(DeviceCapability.ATTR_PRODUCTID, "aeda43").create());
      ProductCatalogEntry product = productBridged();
      product.setPairingTimeoutMs(TEN_DAYS_MS);
      expectLoadProductAndReturn(product).anyTimes();
      replay();

      search(productAddress, null);

      MessageBody request = requests.getValues().stream().filter((r) -> BridgeCapability.StartPairingRequest.NAME.equals(r.getMessageType())).findFirst().get();
      assertEquals(Long.valueOf(PairingDuration.MAX_MS), BridgeCapability.StartPairingRequest.getTimeout(request));
   }

   @Test
   public void testFactoryResetUnpairingTimeoutIsClamped() throws Exception {
      ProductCatalogEntry product = productBuilder().zwave().withPairingTimeoutMs(TEN_DAYS_MS).build();
      expectLoadProductAndReturn(product).anyTimes();
      expectCurrentProductAndReturn(product).anyTimes();
      replay();
      startPairing();
      assertEquals(PairingDuration.MAX_MS, hubPairingTimeout(true));

      factoryReset();

      SendAndExpect request = popRequest();
      assertEquals(UnpairingRequestRequest.NAME, request.getMessage().getMessageType());
      assertEquals(Long.valueOf(PairingDuration.MAX_MS), UnpairingRequestRequest.getTimeout(request.getMessage()));
   }

   private long hubPairingTimeout() {
      return hubPairingTimeout(false);
   }

   private long hubPairingTimeout(boolean answer) {
      SendAndExpect request = popRequest();
      assertStartPairingRequestSent(hub.getAddress(), request);
      if(answer) {
         request.getAction().onResponse(context, buildStartPairingResponse(hub.getAddress()));
      }
      return PairingRequestRequest.getTimeout(request.getMessage());
   }
}
