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
package com.iris.protocol;

import com.iris.capability.definition.Definitions;
import com.iris.capability.definition.ProtocolDefinition;
import com.iris.io.Deserializer;
import com.iris.io.Serializer;
import com.iris.messages.PlatformMessage;

/**
 * A protocol the platform no longer supports, whose devices and pairing devices can still be in
 * the database of an install that used it. {@link Protocols} still finds it by name, so code that
 * looks up a device's protocol doesn't fail on a leftover. It carries no messages. Nothing is left
 * to answer for its devices, so removing one completes on the platform: the device service deletes
 * it straight away, and {@link #remove} reports the removal itself, as a mock device's does.
 */
public enum RetiredProtocol implements Protocol<Object> {
   /** Wi-Fi devices that connected to the platform through ipcd-bridge */
   IPCD("Ipcd", "IPCD");

   private final String protocolName;
   private final String namespace;
   private final ProtocolDefinition definition;

   RetiredProtocol(String protocolName, String namespace) {
      this.protocolName = protocolName;
      this.namespace = namespace;
      this.definition =
            Definitions
               .protocolBuilder()
               .withName(protocolName)
               .withNamespace(namespace)
               .withDescription(protocolName + " Protocol, no longer supported")
               .withVersion("1.0")
               .build();
   }

   /**
    * Whether the protocol namespace, such as a device's protocol, names a retired protocol.
    */
   public static boolean isRetired(String namespace) {
      for(RetiredProtocol protocol: values()) {
         if(protocol.namespace.equals(namespace)) {
            return true;
         }
      }
      return false;
   }

   @Override
   public String getName() {
      return protocolName;
   }

   @Override
   public String getNamespace() {
      return namespace;
   }

   @Override
   public ProtocolDefinition getDefinition() {
      return definition;
   }

   @Override
   public Serializer<Object> createSerializer() {
      throw new UnsupportedOperationException(protocolName + " is no longer supported");
   }

   @Override
   public Deserializer<Object> createDeserializer() {
      throw new UnsupportedOperationException(protocolName + " is no longer supported");
   }

   @Override
   public boolean isTransientAddress() {
      return false;
   }

   @Override
   public PlatformMessage remove(RemoveProtocolRequest req) {
      return Protocols.removeBridgeChild(req);
   }

}
