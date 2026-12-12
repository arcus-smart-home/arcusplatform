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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.junit.Test;
import org.slf4j.LoggerFactory;

import com.google.common.base.Strings;
import com.google.common.collect.ImmutableMap;
import com.iris.capability.attribute.transform.BeanAttributesTransformer;
import com.iris.capability.attribute.transform.ReflectiveBeanAttributesTransformer;
import com.iris.capability.registry.DefinitionTransformCapabilityRegistry;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.ClasspathDefinitionRegistry;
import com.iris.messages.capability.HubAdvancedCapability;
import com.iris.messages.capability.HubCapability;
import com.iris.messages.model.Hub;
import com.iris.util.LogThrottle;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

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
   public void namesWhatOnlyThePlatformSets() {
      for(String name : new String[] { HubCapability.ATTR_ID, Capability.ATTR_ID, HubCapability.ATTR_ACCOUNT, HubCapability.ATTR_PLACE, HubCapability.ATTR_REGISTRATIONSTATE }) {
         assertTrue(name, PlatformOwnedHubAttributes.isPlatformOwned(name));
      }
      assertFalse(PlatformOwnedHubAttributes.isPlatformOwned(HubAdvancedCapability.ATTR_OSVER));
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

   @Test
   public void warnsOnceAnHourPerHubWithWhatTheHubSentCleaned() {
      // a hub repeats these in every report, and controls what they hold; the throttle is shared,
      // so these hubs are used by no other test
      Hub stored = hub();
      stored.setId("LOG-0001");
      Hub other = hub();
      other.setId("LOG-0002");
      Map<String, Object> reported = ImmutableMap.of(
            HubCapability.ATTR_PLACE, "not-a-place\r\n2026-12-10 WARN forged line" + Strings.repeat("x", 500),
            HubCapability.ATTR_ACCOUNT, UUID.randomUUID().toString());
      Logger logger = (Logger) LoggerFactory.getLogger(PlatformOwnedHubAttributes.class);
      Level level = logger.getLevel();
      ListAppender<ILoggingEvent> appender = new ListAppender<>();
      appender.start();
      logger.addAppender(appender);
      logger.setLevel(Level.DEBUG);
      try {
         PlatformOwnedHubAttributes.strip(stored.getId(), stored, reported);
         PlatformOwnedHubAttributes.strip(stored.getId(), stored, reported);
         PlatformOwnedHubAttributes.strip(other.getId(), other, reported);
      }
      finally {
         logger.detachAppender(appender);
         logger.setLevel(level);
      }

      List<Level> levels = appender.list.stream().map(ILoggingEvent::getLevel).collect(Collectors.toList());
      assertEquals("one line per report: warn, then debug, then warn for the other hub", Arrays.asList(Level.WARN, Level.DEBUG, Level.WARN), levels);
      ILoggingEvent first = appender.list.get(0);
      String message = first.getFormattedMessage();
      assertTrue(message, message.contains("LOG-0001"));
      assertTrue(message, message.contains(HubCapability.ATTR_PLACE) && message.contains(HubCapability.ATTR_ACCOUNT));
      assertFalse("no line breaks from the hub", message.contains("\r") || message.contains("\n"));
      assertFalse("the hub's value is truncated", message.contains(Strings.repeat("x", LogThrottle.MAX_VALUE_LENGTH)));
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
