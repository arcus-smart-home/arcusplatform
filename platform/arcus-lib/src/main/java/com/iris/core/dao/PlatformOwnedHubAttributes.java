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

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import org.eclipse.jdt.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.collect.ImmutableMap;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.HubCapability;
import com.iris.messages.model.Hub;
import com.iris.util.LogThrottle;

/**
 * Hub attributes that only the platform sets. The agent repeats some of them in its connect event
 * and reports, but nothing a hub sends may change them in its row:
 * <ul>
 *   <li>A hub's ID is the one its client certificate names. hub-bridge drops any message whose source
 *   address names another hub, so the row is the one the source address names, never one the body names
 *   (as hub:id or base:id).</li>
 *   <li>Its account, place and registration state are set when the account owner registers it, and by
 *   hub-bridge when it connects without a registration.</li>
 * </ul>
 * A hub that could set these could move itself into another account's place, and then be sent that
 * place's PIN hashes with its devices and be trusted to report for it, or overwrite another hub's row.
 */
public final class PlatformOwnedHubAttributes {
   private static final Logger logger = LoggerFactory.getLogger(PlatformOwnedHubAttributes.class);
   // a hub sends these in every report, so a hub that disagrees with its row is logged once an hour
   private static final LogThrottle WARNINGS = new LogThrottle(1, TimeUnit.HOURS);

   // with how to read each one from the row, to tell a hub repeating its value from one changing it
   private static final Map<String, Function<Hub, Object>> ATTRIBUTES = ImmutableMap.<String, Function<Hub, Object>>of(
         // the row's key: the attribute transformer maps it onto Hub.setId, so it would move the save to
         // another hub's row
         HubCapability.ATTR_ID, Hub::getId,
         // the transformer maps it onto Hub.setId too
         Capability.ATTR_ID, Hub::getId,
         // who owns the hub and can see and control it; only registration by the account owner sets it
         HubCapability.ATTR_ACCOUNT, Hub::getAccount,
         // the place the hub is sent devices and PIN hashes for, and reports for; set with the account
         HubCapability.ATTR_PLACE, Hub::getPlace,
         // set by registration and by hub-bridge's handshake; ORPHANED stops the hub being registered
         // until its next connect makes it UNREGISTERED, and REGISTERED is meant to come with an account
         // and place
         HubCapability.ATTR_REGISTRATIONSTATE, Hub::getRegistrationState
   );

   private PlatformOwnedHubAttributes() {
   }

   /**
    * True for an attribute only the platform sets.
    */
   public static boolean isPlatformOwned(String attribute) {
      return ATTRIBUTES.containsKey(attribute);
   }

   /**
    * Removes the platform-owned attributes from what a hub reported, logging those whose value
    * differs from the hub's row (at warn once an hour per hub, and at debug in between).
    *
    * @param hubId the hub that sent them, from the message's source address
    * @param stored the hub's row, or null if it doesn't have one yet
    * @param reported the attributes the hub sent; not changed
    * @return the attributes the hub may set, which may be {@code reported} itself
    */
   public static Map<String, Object> strip(String hubId, @Nullable Hub stored, @Nullable Map<String, Object> reported) {
      if(reported == null) {
         return Collections.emptyMap();
      }
      if(Collections.disjoint(reported.keySet(), ATTRIBUTES.keySet())) {
         return reported;
      }

      Map<String, Object> remaining = new HashMap<>(reported);
      List<String> differing = null;
      for(Map.Entry<String, Function<Hub, Object>> attribute : ATTRIBUTES.entrySet()) {
         if(!remaining.containsKey(attribute.getKey())) {
            continue;
         }
         Object value = remaining.remove(attribute.getKey());
         if(stored == null) {
            continue;
         }
         Object current = attribute.getValue().apply(stored);
         if(!Objects.equals(asString(current), asString(value))) {
            if(differing == null) {
               differing = new ArrayList<>(ATTRIBUTES.size());
            }
            differing.add(attribute.getKey() + " = [" + LogThrottle.clean(value) + "] (row has [" + LogThrottle.clean(current) + "])");
         }
      }
      if(differing != null) {
         String hub = LogThrottle.clean(hubId);
         WARNINGS.warn(logger, hub, "Ignoring attributes from hub [{}] that only the platform sets: {}", hub, differing);
      }
      return remaining;
   }

   // the row has UUIDs where the hub sends strings
   @Nullable
   private static String asString(@Nullable Object value) {
      return value == null ? null : value.toString();
   }
}
