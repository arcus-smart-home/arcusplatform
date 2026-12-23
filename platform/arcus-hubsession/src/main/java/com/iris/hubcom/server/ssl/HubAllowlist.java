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

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import org.eclipse.jdt.annotation.Nullable;

import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableSet;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.google.inject.name.Named;

/**
 * The hubs hub-bridge accepts, from {@value #PROP_ALLOWED_HUBS}: a comma-separated list of hub
 * IDs. Left empty, the default, every hub whose certificate the truststore accepts may connect.
 * Otherwise only the hubs listed may, and any other is refused during the TLS handshake.
 */
@Singleton
public class HubAllowlist {
   public static final String PROP_ALLOWED_HUBS = "hub.bridge.allowed.hubs";

   private static final Pattern HUB_ID = Pattern.compile("[A-Z]{3}-[0-9]{4}");

   private Set<String> allowed = ImmutableSet.of();

   public HubAllowlist() {
   }

   public HubAllowlist(@Nullable String allowedHubs) {
      setAllowedHubs(allowedHubs);
   }

   /**
    * @throws IllegalArgumentException if an entry isn't a hub ID, so a mistyped list stops
    *    hub-bridge from starting instead of shutting a hub out
    */
   @Inject(optional = true)
   public void setAllowedHubs(@Named(PROP_ALLOWED_HUBS) @Nullable String allowedHubs) {
      if (allowedHubs == null) {
         allowed = ImmutableSet.of();
         return;
      }

      ImmutableSet.Builder<String> hubs = ImmutableSet.builder();
      for (String entry : Splitter.on(',').trimResults().omitEmptyStrings().split(allowedHubs)) {
         String hubId = entry.toUpperCase(Locale.ROOT);
         if (!HUB_ID.matcher(hubId).matches()) {
            throw new IllegalArgumentException(PROP_ALLOWED_HUBS + " has [" + entry + "], which isn't a hub ID like ABC-1234");
         }
         hubs.add(hubId);
      }
      allowed = hubs.build();
   }

   /** Whether a list was configured; if not, every hub is allowed. */
   public boolean isEnabled() {
      return !allowed.isEmpty();
   }

   public int size() {
      return allowed.size();
   }

   /** Whether the hub may connect: always, if no list was configured. */
   public boolean isAllowed(@Nullable String hubId) {
      return allowed.isEmpty() || (hubId != null && allowed.contains(hubId));
   }
}
