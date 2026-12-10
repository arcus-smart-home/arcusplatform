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

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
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
 * the transformer's warnings about names it doesn't know can't be one line per name.
 */
public class ReflectiveBeanAttributesTransformerWarningsTest {

   @Test
   public void warnsOnceAMinutePerKindWithTheNamesCleaned() {
      ReflectiveBeanAttributesTransformer<Hub> transformer = new ReflectiveBeanAttributesTransformer<Hub>(
            new DefinitionTransformCapabilityRegistry(ClasspathDefinitionRegistry.instance()),
            new HashSet<String>(Arrays.asList("hub", "hubadv", "base")),
            Hub.class);
      Map<String, Object> attributes = new HashMap<>();
      for(int i = 0; i < 50; i++) {
         attributes.put("nonamespace" + i + "\r\n2026-12-10 WARN forged", "x");
         attributes.put("hub:unknown" + i + "\n2026-12-10 WARN forged", "x");
      }
      attributes.put(HubAdvancedCapability.ATTR_AGENTVER, "2.13.0");
      Logger logger = (Logger) LoggerFactory.getLogger(ReflectiveBeanAttributesTransformer.class);
      Level level = logger.getLevel();
      ListAppender<ILoggingEvent> appender = new ListAppender<>();
      appender.start();
      logger.addAppender(appender);
      logger.setLevel(Level.DEBUG);
      Hub hub = new Hub();
      try {
         transformer.merge(hub, attributes);
         transformer.merge(hub, attributes);
      }
      finally {
         logger.detachAppender(appender);
         logger.setLevel(level);
      }

      int warnings = 0;
      for(ILoggingEvent event : appender.list) {
         if(event.getLevel() == Level.WARN) {
            warnings++;
         }
         String message = event.getFormattedMessage();
         assertFalse(message, message.contains("\r") || message.contains("\n"));
      }
      assertEquals("one for unnamespaced names and one for unknown attributes", 2, warnings);
      assertEquals(200, appender.list.size());
      // what it does know is still set
      assertEquals("2.13.0", hub.getAgentver());
   }
}
