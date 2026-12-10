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
package com.iris.driver.service.handler;

import static org.junit.Assert.fail;

import java.util.UUID;

import org.easymock.EasyMock;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.google.common.collect.ImmutableMap;
import com.google.common.util.concurrent.Futures;
import com.iris.driver.DeviceDriverContext;
import com.iris.driver.service.executor.DriverExecutor;
import com.iris.driver.service.executor.DriverExecutorRegistry;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.DeviceOtaCapability;
import com.iris.messages.capability.PlaceMonitorSubsystemCapability;
import com.iris.messages.capability.SchedulerCapability;
import com.iris.messages.capability.SwitchCapability;
import com.iris.messages.errors.UnauthorizedRequestException;
import com.iris.messages.services.PlatformConstants;

/**
 * A device downloads the firmware from the URL in devota:FirmwareUpdate and installs it, so the
 * driver only gets one from the place monitor subsystem, which takes the URL from the platform's
 * firmware catalog. Clients are refused by the bridges' authorizer; this covers whatever relays a
 * request for them, such as a scheduled command, and any other sender.
 */
public class MessageHandlerFirmwareUpdateTest {

   private final UUID devicePlace = UUID.randomUUID();
   private final Address device = Address.platformDriverAddress(UUID.randomUUID());
   // parsed the way it arrives off the bus; PlatformSubsystemContext sends from the subsystem's address
   private final Address placeMonitor = Address.fromString("SERV:" + PlaceMonitorSubsystemCapability.NAMESPACE + ":" + devicePlace);

   private DriverExecutorRegistry registry;
   private DriverExecutor executor;
   private DeviceDriverContext context;
   private MessageHandler handler;

   @Before
   public void setUp() {
      registry = EasyMock.createMock(DriverExecutorRegistry.class);
      executor = EasyMock.createMock(DriverExecutor.class);
      context = EasyMock.createMock(DeviceDriverContext.class);
      handler = new MessageHandler(registry);

      EasyMock.expect(registry.loadConsumer(device)).andReturn(executor).anyTimes();
      EasyMock.expect(executor.context()).andReturn(context).anyTimes();
      EasyMock.expect(context.getPlaceId()).andReturn(devicePlace).anyTimes();
   }

   @After
   public void tearDown() {
      EasyMock.verify(registry, executor, context);
   }

   private void replay() {
      EasyMock.replay(registry, executor, context);
   }

   private static MessageBody firmwareUpdate() {
      return DeviceOtaCapability.FirmwareUpdateRequest.builder()
            .withUrl("https://example.com/firmware.ota")
            .withPriority(DeviceOtaCapability.FirmwareUpdateRequest.PRIORITY_URGENT)
            .build();
   }

   private PlatformMessage request(MessageBody body, Address source) {
      return
            PlatformMessage
               .request(device)
               .from(source)
               .withPayload(body)
               .withPlaceId(devicePlace)
               .create();
   }

   private void assertRefused(PlatformMessage message) throws Exception {
      try {
         handler.handleMessage(message);
         fail("expected a firmware update from " + message.getSource() + " to be refused");
      }
      catch(UnauthorizedRequestException e) {
         // expected; the strict executor mock fails the test if the driver saw the message
      }
   }

   @Test
   public void testFirmwareUpdateFromThePlaceMonitorReachesTheDriver() throws Exception {
      PlatformMessage message = request(firmwareUpdate(), placeMonitor);
      EasyMock.expect(executor.fire(message)).andReturn(Futures.immediateFuture(null));
      replay();

      handler.handleMessage(message);
   }

   @Test
   public void testFirmwareUpdateFromAClientNeverReachesTheDriver() throws Exception {
      replay();
      assertRefused(request(firmwareUpdate(), Address.clientAddress("android", "1")));
   }

   // api-bridge sessions send from CLNT:api:<session>
   @Test
   public void testFirmwareUpdateFromAnApiKeySessionNeverReachesTheDriver() throws Exception {
      replay();
      assertRefused(request(firmwareUpdate(), Address.clientAddress("api", "1")));
   }

   // a client stores a scheduled command and the scheduler sends it as itself
   @Test
   public void testScheduledFirmwareUpdateNeverReachesTheDriver() throws Exception {
      replay();
      assertRefused(request(firmwareUpdate(), Address.platformService(UUID.randomUUID(), SchedulerCapability.NAMESPACE)));
   }

   @Test
   public void testFirmwareUpdateFromAnyOtherSenderNeverReachesTheDriver() throws Exception {
      replay();
      assertRefused(request(firmwareUpdate(), Address.platformService(PlatformConstants.SERVICE_RULE)));
      assertRefused(request(firmwareUpdate(), Address.platformService(devicePlace, "subsecurity")));
      assertRefused(request(firmwareUpdate(), Address.hubService("ABC-1234", "hub")));
   }

   @Test
   public void testOtherCommandsFromAClientStillReachTheDriver() throws Exception {
      Address client = Address.clientAddress("android", "1");
      PlatformMessage cancel = request(DeviceOtaCapability.FirmwareUpdateCancelRequest.instance(), client);
      PlatformMessage on = request(MessageBody.buildMessage(Capability.CMD_SET_ATTRIBUTES, ImmutableMap.of(SwitchCapability.ATTR_STATE, SwitchCapability.STATE_ON)), client);
      EasyMock.expect(executor.fire(cancel)).andReturn(Futures.immediateFuture(null));
      EasyMock.expect(executor.fire(on)).andReturn(Futures.immediateFuture(null));
      replay();

      handler.handleMessage(cancel);
      handler.handleMessage(on);
   }
}
