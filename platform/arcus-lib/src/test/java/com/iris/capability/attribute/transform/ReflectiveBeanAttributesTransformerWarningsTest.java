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
package com.iris.capability.attribute.transform;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.Test;
import org.slf4j.LoggerFactory;

import com.iris.capability.registry.DefinitionTransformCapabilityRegistry;
import com.iris.messages.capability.ClasspathDefinitionRegistry;
import com.iris.messages.capability.HubAdvancedCapability;
import com.iris.messages.model.Hub;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * A hub or client chooses the attribute names in what it sends, and how many there are, so
 * the transformer's warnings about names it doesn't know can't be one line per name per message.
 */
public class ReflectiveBeanAttributesTransformerWarningsTest {

   @Test
   public void warnsAboutEachUnknownNameOnceWithTheNameCleaned() {
      ReflectiveBeanAttributesTransformer<Hub> transformer = transformer();
      Map<String, Object> first = new HashMap<>();
      first.put("nonamespace\r\n2026-12-10 WARN forged", "x");
      first.put("hub:unknown\n2026-12-10 WARN forged", "x");
      first.put(HubAdvancedCapability.ATTR_AGENTVER, "2.13.0");
      Hub hub = new Hub();

      List<ILoggingEvent> logged = logged(() -> {
         transformer.merge(hub, first);
         transformer.merge(hub, first);
         // another name isn't hidden by the first ones
         transformer.merge(hub, Collections.singletonMap("hub:other", "x"));
      });

      assertEquals(Arrays.asList(Level.WARN, Level.WARN, Level.DEBUG, Level.DEBUG, Level.WARN), levels(logged));
      for(ILoggingEvent event : logged) {
         String message = event.getFormattedMessage();
         assertFalse(message, message.contains("\r") || message.contains("\n"));
      }
      // what it does know is still set
      assertEquals("2.13.0", hub.getAgentver());
   }

   @Test
   public void warnsAtMostTenTimesAMinuteHoweverManyNamesThereAre() {
      ReflectiveBeanAttributesTransformer<Hub> transformer = transformer();
      Map<String, Object> flood = new HashMap<>();
      for(int i = 0; i < 1000; i++) {
         flood.put("hub:unknown" + i, "x");
      }

      List<ILoggingEvent> logged = logged(() -> transformer.merge(new Hub(), flood));

      int warnings = 0;
      for(ILoggingEvent event : logged) {
         if(event.getLevel() == Level.WARN) {
            warnings++;
         }
      }
      assertEquals(ReflectiveBeanAttributesTransformer.MAX_WARNINGS_PER_MINUTE, warnings);
      assertEquals(1000, logged.size());
   }

   private static ReflectiveBeanAttributesTransformer<Hub> transformer() {
      return new ReflectiveBeanAttributesTransformer<Hub>(
            new DefinitionTransformCapabilityRegistry(ClasspathDefinitionRegistry.instance()),
            new HashSet<String>(Arrays.asList("hub", "hubadv", "base")),
            Hub.class);
   }

   private static List<Level> levels(List<ILoggingEvent> events) {
      List<Level> levels = new ArrayList<>();
      for(ILoggingEvent event : events) {
         levels.add(event.getLevel());
      }
      return levels;
   }

   private static List<ILoggingEvent> logged(Runnable run) {
      Logger logger = (Logger) LoggerFactory.getLogger(ReflectiveBeanAttributesTransformer.class);
      Level level = logger.getLevel();
      ListAppender<ILoggingEvent> appender = new ListAppender<>();
      appender.start();
      logger.addAppender(appender);
      logger.setLevel(Level.DEBUG);
      try {
         run.run();
      }
      finally {
         logger.detachAppender(appender);
         logger.setLevel(level);
      }
      return new ArrayList<>(appender.list);
   }
}
