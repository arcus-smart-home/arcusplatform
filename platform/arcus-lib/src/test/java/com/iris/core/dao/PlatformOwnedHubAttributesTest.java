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
package com.iris.core.dao;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.UUID;

import org.junit.Test;

import com.google.common.collect.ImmutableMap;
import com.iris.capability.attribute.transform.BeanAttributesTransformer;
import com.iris.capability.attribute.transform.ReflectiveBeanAttributesTransformer;
import com.iris.capability.registry.DefinitionTransformCapabilityRegistry;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.ClasspathDefinitionRegistry;
import com.iris.messages.capability.HubAdvancedCapability;
import com.iris.messages.capability.HubCapability;
import com.iris.messages.model.Hub;

public class PlatformOwnedHubAttributesTest {
   private static final String HUB_ID = "ABC-1234";

   @Test
   public void stripsWhatOnlyThePlatformSets() {
      Hub stored = hub();
      Map<String, Object> reported = new HashMap<>();
      reported.put(HubCapability.ATTR_ID, "VIC-9999");
      reported.put(HubCapability.ATTR_ACCOUNT, UUID.randomUUID().toString());
      reported.put(HubCapability.ATTR_PLACE, UUID.randomUUID().toString());
      reported.put(HubCapability.ATTR_REGISTRATIONSTATE, HubCapability.REGISTRATIONSTATE_ORPHANED);
      reported.put(HubCapability.ATTR_NAME, "Hub");
      reported.put(HubAdvancedCapability.ATTR_AGENTVER, "2.13.0");
      Map<String, Object> copy = new HashMap<>(reported);

      Map<String, Object> remaining = PlatformOwnedHubAttributes.strip(HUB_ID, stored, reported);

      assertEquals(ImmutableMap.of(HubCapability.ATTR_NAME, "Hub", HubAdvancedCapability.ATTR_AGENTVER, "2.13.0"), remaining);
      assertEquals("the hub's attributes aren't changed", copy, reported);
   }

   @Test
   public void stripsValuesThatMatchTheRowToo() {
      // the agent repeats its ID, account and place in every full report
      Hub stored = hub();
      Map<String, Object> remaining = PlatformOwnedHubAttributes.strip(HUB_ID, stored, ImmutableMap.of(
            HubCapability.ATTR_ID, HUB_ID,
            HubCapability.ATTR_ACCOUNT, stored.getAccount().toString(),
            HubCapability.ATTR_PLACE, stored.getPlace(),
            HubAdvancedCapability.ATTR_OSVER, "3.2.0.010"));

      assertEquals(ImmutableMap.of(HubAdvancedCapability.ATTR_OSVER, "3.2.0.010"), remaining);
   }

   @Test
   public void stripsWithoutARow() {
      Map<String, Object> remaining = PlatformOwnedHubAttributes.strip(HUB_ID, null, ImmutableMap.of(
            HubCapability.ATTR_ACCOUNT, UUID.randomUUID().toString(),
            HubAdvancedCapability.ATTR_OSVER, "3.2.0.010"));

      assertEquals(ImmutableMap.of(HubAdvancedCapability.ATTR_OSVER, "3.2.0.010"), remaining);
   }

   @Test
   public void leavesOtherAttributesAlone() {
      Map<String, Object> reported = ImmutableMap.of(HubAdvancedCapability.ATTR_OSVER, "3.2.0.010");
      assertEquals(reported, PlatformOwnedHubAttributes.strip(HUB_ID, hub(), reported));
      assertTrue(PlatformOwnedHubAttributes.strip(HUB_ID, hub(), null).isEmpty());
   }

   @Test
   public void stripsBaseIdBecauseItAlsoSetsTheRowsId() {
      BeanAttributesTransformer<Hub> transformer = new ReflectiveBeanAttributesTransformer<Hub>(
            new DefinitionTransformCapabilityRegistry(ClasspathDefinitionRegistry.instance()),
            new HashSet<String>(Arrays.asList("hub", "hubadv", "base")),
            Hub.class);
      Hub hub = hub();
      Map<String, Object> reported = ImmutableMap.of(Capability.ATTR_ID, "VIC-9999");

      transformer.merge(hub, PlatformOwnedHubAttributes.strip(HUB_ID, hub, reported));
      assertEquals(HUB_ID, hub.getId());

      // what it would do otherwise
      transformer.merge(hub, reported);
      assertEquals("VIC-9999", hub.getId());
   }

   private static Hub hub() {
      Hub hub = new Hub();
      hub.setId(HUB_ID);
      hub.setAccount(UUID.randomUUID());
      hub.setPlace(UUID.randomUUID());
      hub.setRegistrationState(HubCapability.REGISTRATIONSTATE_REGISTERED);
      return hub;
   }
}
