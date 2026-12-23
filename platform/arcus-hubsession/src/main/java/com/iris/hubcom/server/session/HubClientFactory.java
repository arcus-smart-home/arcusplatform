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
package com.iris.hubcom.server.session;

import org.eclipse.jdt.annotation.Nullable;

import com.google.inject.Singleton;
import com.iris.bridge.server.client.Client;
import com.iris.bridge.server.client.ClientFactory;
import com.iris.util.HubID;

@Singleton
public class HubClientFactory implements ClientFactory {
   private static final String CN_PREFIX = "ih200-";
   // Matches ih200, ih30x
   private static final String CN_MATCHER = "ih[2,3]0[0,x]-([0-9A-F]{2}:){5}[0-9A-F]{2}";
   private static final int CN_MAC_START = CN_PREFIX.length();
   private static final int CN_MAC_END = "ih200-00:00:00:00:00:00".length();

   /**
    * The hub ID a hub certificate's subject names, or null if the subject isn't a hub's. The
    * subject's common name carries the hub's MAC address, and the hub ID is derived from it.
    */
   public static @Nullable String hubIdFor(@Nullable String principal) {
      if (principal == null) {
         return null;
      }

      int index = principal.indexOf("CN=");
      if (index == -1) {
         return null;
      }
      index += 3;
      if (principal.length() < index + CN_MAC_END || !principal.substring(index, index + CN_MAC_END).matches(CN_MATCHER)) {
         return null;
      }

      String mac = principal.substring(index + CN_MAC_START, index + CN_MAC_END);
      return HubID.fromMac(mac);
   }

   @Override
   public Client create() {
      return HubClient.unauthenticated();
   }

   @Override
   public Client load(String principal) {
      String hubId = hubIdFor(principal);
      return hubId == null ? null : new HubClient(hubId);
   }

}

