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
package com.iris.platform.hubbridge;

import java.util.Map;
import java.util.Set;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.iris.capability.definition.AttributeType;
import com.iris.capability.definition.AttributeTypes;

public class HeartbeatMessage {
   public static final String NAME = "hubbridge:Heartbeat";
   public static final String ATTR_CONNECTED_HUB_IDS = "connectedHubIds";
   public static final AttributeType TYPE_CONNECTED_HUB_IDS = AttributeTypes.setOf(AttributeTypes.stringType());
   /**
    * The connected hubs whose session is authorized, a subset of {@link #ATTR_CONNECTED_HUB_IDS}.
    * The connected hubs also include sessions that are still registering or were refused,
    * which mustn't be taken for online. A hub-bridge from before this attribute doesn't
    * send it, which is different from sending an empty set: see
    * {@link #reportsAuthorizedHubIds(Map)}. Receivers from before it never read it.
    */
   public static final String ATTR_AUTHORIZED_HUB_IDS = "authorizedHubIds";
   public static final AttributeType TYPE_AUTHORIZED_HUB_IDS = AttributeTypes.setOf(AttributeTypes.stringType());
   
   public static Set<String> getConnectedHubIds(Map<String, Object> attributes) {
      return (Set<String>) TYPE_CONNECTED_HUB_IDS.coerce(attributes.get(ATTR_CONNECTED_HUB_IDS));
   }

   /**
    * @return the hubs reported as authorized, empty if the bridge didn't report any or
    *    doesn't report them at all
    */
   public static Set<String> getAuthorizedHubIds(Map<String, Object> attributes) {
      Set<String> authorized = (Set<String>) TYPE_AUTHORIZED_HUB_IDS.coerce(attributes.get(ATTR_AUTHORIZED_HUB_IDS));
      return authorized != null ? authorized : ImmutableSet.of();
   }

   /**
    * @return false for a heartbeat from a hub-bridge that doesn't say which hubs are
    *    authorized, so a hub missing from {@link #getAuthorizedHubIds(Map)} isn't known
    *    to be unauthorized
    */
   public static boolean reportsAuthorizedHubIds(Map<String, Object> attributes) {
      return attributes.get(ATTR_AUTHORIZED_HUB_IDS) != null;
   }
   
   public static Builder builder() {
      return new Builder();
   }
   
   public static Builder builder(com.iris.messages.MessageBody body) {
      return new Builder(body);
   }
   
   public static class Builder {
      
      private Set<String> connectedHubIds = ImmutableSet.of();
      // null: not reported
      private Set<String> authorizedHubIds;

      Builder() {
      }

      Builder(com.iris.messages.MessageBody body) {
          this(body != null ? body.getAttributes() : null);
      }

      Builder(java.util.Map<String, Object> attributes) {
         if(attributes != null) {
           this.connectedHubIds = HeartbeatMessage.getConnectedHubIds(attributes);
           if(HeartbeatMessage.reportsAuthorizedHubIds(attributes)) {
              this.authorizedHubIds = HeartbeatMessage.getAuthorizedHubIds(attributes);
           }
         }
      }

      
      public Set<String> getConnectedHubIds() {
         return connectedHubIds;
      }

      public Builder withConnectedHubIds(Set<String> value) {
         this.connectedHubIds = value;
         return this;
      }
      
      /** Empty if not reported, see {@link HeartbeatMessage#reportsAuthorizedHubIds(Map)}. */
      public Set<String> getAuthorizedHubIds() {
         return authorizedHubIds != null ? authorizedHubIds : ImmutableSet.of();
      }

      /**
       * @param value the connected hubs that are authorized, which may be empty; null
       *    leaves the attribute out, as an older hub-bridge would
       */
      public Builder withAuthorizedHubIds(Set<String> value) {
         this.authorizedHubIds = value;
         return this;
      }

      public com.iris.messages.MessageBody build() {
         if(authorizedHubIds == null) {
            return com.iris.messages.MessageBody.buildMessage(NAME, ImmutableMap.of(ATTR_CONNECTED_HUB_IDS, connectedHubIds));
         }
         return com.iris.messages.MessageBody.buildMessage(NAME, ImmutableMap.of(
               ATTR_CONNECTED_HUB_IDS, connectedHubIds,
               ATTR_AUTHORIZED_HUB_IDS, authorizedHubIds
         ));
      }
   }
}

