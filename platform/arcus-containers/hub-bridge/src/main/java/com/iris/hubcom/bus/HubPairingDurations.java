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
package com.iris.hubcom.bus;

import java.util.HashMap;
import java.util.Map;

import org.eclipse.jdt.annotation.Nullable;

import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.capability.HubCapability.PairingRequestRequest;
import com.iris.messages.capability.HubCapability.UnpairingRequestRequest;
import com.iris.messages.capability.HubZigbeeCapability.PairingInstallCodeRequest;
import com.iris.messages.capability.HubZigbeeCapability.PairingLinkKeyRequest;
import com.iris.platform.pairing.PairingDuration;

/**
 * The last bound on a pairing or unpairing duration before it reaches a hub. A
 * client may send hub:PairingRequest or hub:UnpairingRequest straight to its
 * hub, which no platform service sees, and a hub keeps its radios open for as
 * long as it is told to.
 */
final class HubPairingDurations {

   private HubPairingDurations() {
   }

   /** The message, or a copy of it with its duration held to PairingDuration's bounds. */
   static PlatformMessage clamp(PlatformMessage message) {
      String attribute = durationAttribute(message);
      if(attribute == null) {
         return message;
      }

      MessageBody body = message.getValue();
      Object requested = body.getAttributes().get(attribute);
      long clamped = PairingDuration.clamp(
            requested,
            message.getMessageType() + " from [" + message.getSource() + "] to [" + message.getDestination() + "]"
      );
      if(requested instanceof Number && ((Number) requested).doubleValue() == clamped) {
         return message;
      }

      Map<String, Object> attributes = new HashMap<>(body.getAttributes());
      attributes.put(attribute, clamped);
      String type = body.getMessageType();
      MessageBody bounded = MessageBody.buildMessage(type, attributes);
      // the serialized payload is copied along with the rest of the message, so replace both
      return PlatformMessage
            .builder(message)
            .withPayload(type, PlatformMessage.getSerializer(type).serialize(bounded))
            .create();
   }

   @Nullable
   private static String durationAttribute(PlatformMessage message) {
      switch(message.getMessageType()) {
      case PairingRequestRequest.NAME:
         // STOP_PAIRING carries a timeout too, which the hub ignores
         boolean startPairing = PairingRequestRequest.ACTIONTYPE_START_PAIRING.equals(message.getValue().getAttributes().get(PairingRequestRequest.ATTR_ACTIONTYPE));
         return startPairing ? PairingRequestRequest.ATTR_TIMEOUT : null;
      case UnpairingRequestRequest.NAME:
         // the same for STOP_UNPAIRING
         boolean startUnpairing = UnpairingRequestRequest.ACTIONTYPE_START_UNPAIRING.equals(message.getValue().getAttributes().get(UnpairingRequestRequest.ATTR_ACTIONTYPE));
         return startUnpairing ? UnpairingRequestRequest.ATTR_TIMEOUT : null;
      case PairingLinkKeyRequest.NAME:
         return PairingLinkKeyRequest.ATTR_TIMEOUT;
      case PairingInstallCodeRequest.NAME:
         return PairingInstallCodeRequest.ATTR_TIMEOUT;
      default:
         return null;
      }
   }
}
