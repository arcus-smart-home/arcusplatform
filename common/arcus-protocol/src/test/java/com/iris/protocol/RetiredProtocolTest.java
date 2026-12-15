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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.UUID;

import org.junit.Test;

import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.address.DeviceProtocolAddress;
import com.iris.messages.address.ProtocolDeviceId;
import com.iris.messages.capability.DeviceAdvancedCapability.RemovedDeviceEvent;
import com.iris.messages.service.DeviceService;
import com.iris.protocol.zwave.ZWaveProtocol;

public class RetiredProtocolTest {

   @Test
   public void testLeftoverIpcdProtocolIsFoundByNameAndNamespace() {
      assertSame(RetiredProtocol.IPCD, Protocols.getProtocolByName("IPCD"));
      assertSame(RetiredProtocol.IPCD, Protocols.getProtocolByName("Ipcd"));
      assertEquals("IPCD", RetiredProtocol.IPCD.getDefinition().getNamespace());
   }

   @Test
   public void testIsRetired() {
      assertTrue(RetiredProtocol.isRetired("IPCD"));
      assertFalse(RetiredProtocol.isRetired(ZWaveProtocol.NAMESPACE));
      assertFalse(RetiredProtocol.isRetired(null));
   }

   @Test
   public void testAddressIsNotTransient() {
      // a lost device keeps its protocol address
      assertFalse(RetiredProtocol.IPCD.isTransientAddress());
   }

   @Test(expected = UnsupportedOperationException.class)
   public void testCarriesNoMessages() {
      RetiredProtocol.IPCD.createDeserializer();
   }

   @Test
   public void testRemoveReportsTheRemovalItself() {
      // nothing is left to answer a removal, so it's reported straight to the device service
      UUID placeId = UUID.randomUUID();
      ProtocolDeviceId protocolId = ProtocolDeviceId.hashDeviceId("leftover");
      Address source = Address.platformService(placeId, "pairdev", 1);
      RemoveProtocolRequest request = new RemoveProtocolRequest();
      request.setPlaceId(placeId);
      request.setSourceAddress(source);
      request.setProtocolAddress((DeviceProtocolAddress) Address.protocolAddress("IPCD", protocolId));

      PlatformMessage message = RetiredProtocol.IPCD.remove(request);

      assertEquals(DeviceService.ADDRESS, message.getDestination());
      assertEquals(source, message.getSource());
      assertEquals(placeId.toString(), message.getPlaceId());
      assertFalse(message.isRequest());
      MessageBody body = message.getValue();
      assertEquals(RemovedDeviceEvent.NAME, body.getMessageType());
      assertEquals("IPCD", RemovedDeviceEvent.getProtocol(body));
      assertEquals(protocolId.getRepresentation(), RemovedDeviceEvent.getProtocolId(body));
      assertNull(RemovedDeviceEvent.getHubId(body));
      assertNull(RemovedDeviceEvent.getAccountId(body));
   }

}
