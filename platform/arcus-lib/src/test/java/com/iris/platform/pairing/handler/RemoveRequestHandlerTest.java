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
package com.iris.platform.pairing.handler;

import java.util.UUID;

import org.easymock.EasyMock;
import org.junit.Before;
import org.junit.Test;

import com.google.inject.Inject;
import com.iris.core.messaging.memory.InMemoryMessageModule;
import com.iris.core.messaging.memory.InMemoryPlatformMessageBus;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.address.DeviceProtocolAddress;
import com.iris.messages.address.ProtocolDeviceId;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.DeviceAdvancedCapability.RemovedDeviceEvent;
import com.iris.messages.capability.PairingDeviceCapability.ForceRemoveResponse;
import com.iris.messages.capability.PairingDeviceCapability.RemoveResponse;
import com.iris.messages.model.Place;
import com.iris.messages.service.DeviceService;
import com.iris.platform.model.PersistentModelWrapper;
import com.iris.platform.pairing.PairingDevice;
import com.iris.platform.pairing.PairingDeviceDao;
import com.iris.platform.pairing.ProductLoader;
import com.iris.protocol.RetiredProtocol;
import com.iris.test.IrisMockTestCase;
import com.iris.test.Mocks;
import com.iris.test.Modules;

/**
 * A pairing device that never became a device is removed through its protocol. A leftover one of
 * a retired protocol, such as IPCD, has nothing to answer that, so the removal is reported straight
 * away, and the pairing entry goes when the pairing service sees it.
 */
@Mocks({ PairingDeviceDao.class, ProductLoader.class })
@Modules({ InMemoryMessageModule.class })
public class RemoveRequestHandlerTest extends IrisMockTestCase {

   @Inject private InMemoryPlatformMessageBus platformBus;
   @Inject private PairingDeviceDao pairingDeviceDao;
   @Inject private RemoveRequestHandler handler;

   private Place place;
   private PairingDevice pairingDevice;
   private DeviceProtocolAddress protocolAddress;

   @Before
   public void createPairingDevice() {
      place = new Place();
      place.setId(UUID.randomUUID());
      place.setAccount(UUID.randomUUID());
      protocolAddress = (DeviceProtocolAddress) Address.protocolAddress(RetiredProtocol.IPCD.getNamespace(), ProtocolDeviceId.hashDeviceId("leftover"));
      pairingDevice = new PairingDevice();
      pairingDevice.setId(place.getId(), 1);
      pairingDevice.setProtocolAddress(protocolAddress);
   }

   private PersistentModelWrapper<PairingDevice> wrapper() {
      return new PersistentModelWrapper<>(platformBus, pairingDeviceDao, place.getId(), null, pairingDevice);
   }

   @Test
   public void testRemoveRetiredProtocolPairingDevice() throws Exception {
      replay();

      MessageBody response = handler.remove(place, wrapper());

      assertEquals(RemoveResponse.NAME, response.getMessageType());
      assertEquals(RemoveResponse.MODE_CLOUD, RemoveResponse.getMode(response));
      assertRemovedDeviceEvent(platformBus.take());
      assertNull(platformBus.poll());
      verify();
   }

   @Test
   public void testForceRemoveRetiredProtocolPairingDevice() throws Exception {
      pairingDeviceDao.delete(pairingDevice);
      EasyMock.expectLastCall();
      replay();

      MessageBody response = handler.forceRemove(place, wrapper());

      assertEquals(ForceRemoveResponse.instance(), response);
      assertRemovedDeviceEvent(platformBus.take());
      assertEquals(Capability.EVENT_DELETED, platformBus.take().getMessageType());
      assertNull(platformBus.poll());
      verify();
   }

   private void assertRemovedDeviceEvent(PlatformMessage message) {
      assertEquals(DeviceService.ADDRESS, message.getDestination());
      assertEquals(pairingDevice.getAddress(), message.getSource());
      assertEquals(place.getId().toString(), message.getPlaceId());
      assertFalse(message.isRequest());
      MessageBody body = message.getValue();
      assertEquals(RemovedDeviceEvent.NAME, body.getMessageType());
      assertEquals(place.getAccount().toString(), RemovedDeviceEvent.getAccountId(body));
      assertEquals(RetiredProtocol.IPCD.getNamespace(), RemovedDeviceEvent.getProtocol(body));
      assertEquals(protocolAddress.getProtocolDeviceId().getRepresentation(), RemovedDeviceEvent.getProtocolId(body));
      assertNull(RemovedDeviceEvent.getHubId(body));
   }

}
