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

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.Test;

import com.iris.capability.key.NamespacedKey;
import com.iris.capability.registry.CapabilityRegistry;
import com.iris.capability.registry.DefinitionTransformCapabilityRegistry;
import com.iris.device.attributes.AttributeKey;
import com.iris.device.model.AttributeDefinition;
import com.iris.device.model.CapabilityDefinition;
import com.iris.io.json.JSON;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.ClasspathDefinitionRegistry;
import com.iris.messages.capability.HubCapability;
import com.iris.messages.capability.HubZwaveCapability;

/**
 * Values in the attributes column stand in for typed columns that are empty, as the account, place
 * and registration state can be, so the ones only the platform sets aren't read back from it.
 */
public class HubDAOImplAttributesTest {
   private static final CapabilityRegistry REGISTRY = new DefinitionTransformCapabilityRegistry(ClasspathDefinitionRegistry.instance());

   @Test
   public void leavesOutWhatOnlyThePlatformSets() {
      Map<String, String> column = new HashMap<>();
      column.put(HubCapability.ATTR_ACCOUNT, JSON.toJson(UUID.randomUUID().toString()));
      column.put(HubCapability.ATTR_PLACE, JSON.toJson(UUID.randomUUID().toString()));
      column.put(HubCapability.ATTR_REGISTRATIONSTATE, JSON.toJson(HubCapability.REGISTRATIONSTATE_REGISTERED));
      column.put(HubCapability.ATTR_ID, JSON.toJson("VIC-9999"));
      column.put(Capability.ATTR_ID, JSON.toJson("VIC-9999"));
      column.put(HubZwaveCapability.ATTR_FIRMWARE, JSON.toJson("firmwares"));

      Map<String, Object> decoded = HubDAOImpl.decodeAttributes(column, HubDAOImplAttributesTest::key);

      assertEquals("firmwares", decoded.get(HubZwaveCapability.ATTR_FIRMWARE));
      for(String platformOwned : new String[] { HubCapability.ATTR_ACCOUNT, HubCapability.ATTR_PLACE, HubCapability.ATTR_REGISTRATIONSTATE, HubCapability.ATTR_ID, Capability.ATTR_ID }) {
         assertFalse(platformOwned, decoded.containsKey(platformOwned));
      }
   }

   // as HubDAOImpl.key does
   private static AttributeKey<?> key(String name) {
      NamespacedKey key = NamespacedKey.parse(name);
      CapabilityDefinition capability = REGISTRY.getCapabilityDefinitionByNamespace(key.getNamespace());
      AttributeDefinition attribute = capability == null ? null : capability.getAttributes().get(key.getNamedRepresentation());
      return attribute == null ? null : attribute.getKey();
   }
}
