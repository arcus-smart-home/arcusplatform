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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.UUID;

import org.easymock.EasyMock;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.codahale.metrics.Counter;
import com.google.common.collect.ImmutableMap;
import com.google.common.util.concurrent.Futures;
import com.google.gson.JsonObject;
import com.iris.device.attributes.AttributeMap;
import com.iris.driver.DeviceDriver;
import com.iris.driver.DeviceDriverContext;
import com.iris.driver.service.executor.DriverExecutor;
import com.iris.driver.service.executor.DriverExecutorRegistry;
import com.iris.io.json.JSON;
import com.iris.messages.ErrorEvent;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.DeviceOtaCapability;
import com.iris.messages.capability.PlaceMonitorSubsystemCapability;
import com.iris.messages.capability.SchedulerCapability;
import com.iris.messages.capability.SwitchCapability;
import com.iris.messages.errors.Errors;
import com.iris.messages.services.PlatformConstants;
import com.iris.metrics.IrisMetrics;

/**
 * A device downloads the firmware from the URL in devota:FirmwareUpdate and installs it, so the
 * driver only gets one from the place monitor subsystem of the device's own place, which takes the
 * URL from the platform's firmware catalog. Clients are refused by the bridges' authorizer; this
 * covers whatever relays a request for them, such as a scheduled command, and any other sender.
 */
public class MessageHandlerFirmwareUpdateTest {

   private static final String[] INSTANCED = {
         DeviceOtaCapability.FirmwareUpdateRequest.NAME + ":x",
         DeviceOtaCapability.FirmwareUpdateRequest.NAME + ":",
         DeviceOtaCapability.FirmwareUpdateRequest.NAME + ":x:y",
   };

   private final UUID devicePlace = UUID.randomUUID();
   private final Address device = Address.platformDriverAddress(UUID.randomUUID());
   // parsed the way it arrives off the bus; PlatformSubsystemContext sends from the subsystem's address
   private final Address placeMonitor = Address.fromString("SERV:" + PlaceMonitorSubsystemCapability.NAMESPACE + ":" + devicePlace);
   private final Counter refused = IrisMetrics.metrics("drivers").counter("refused.firmwareupdate");

   private DriverExecutorRegistry registry;
   private DriverExecutor executor;
   private DeviceDriverContext context;
   private DeviceDriver driver;
   private MessageHandler handler;

   @Before
   public void setUp() {
      registry = EasyMock.createMock(DriverExecutorRegistry.class);
      executor = EasyMock.createMock(DriverExecutor.class);
      context = EasyMock.createMock(DeviceDriverContext.class);
      driver = EasyMock.createMock(DeviceDriver.class);
      handler = new MessageHandler(registry);

      EasyMock.expect(registry.loadConsumer(device)).andReturn(executor).anyTimes();
      EasyMock.expect(executor.context()).andReturn(context).anyTimes();
      EasyMock.expect(executor.driver()).andReturn(driver).anyTimes();
      EasyMock.expect(context.getPlaceId()).andReturn(devicePlace).anyTimes();
      EasyMock.expect(driver.getBaseAttributes()).andReturn(AttributeMap.newMap()).anyTimes();
   }

   @After
   public void tearDown() {
      EasyMock.verify(registry, executor, context, driver);
   }

   private void replay() {
      EasyMock.replay(registry, executor, context, driver);
   }

   private static MessageBody firmwareUpdate() {
      return firmwareUpdate(DeviceOtaCapability.FirmwareUpdateRequest.NAME);
   }

   private static MessageBody firmwareUpdate(String type) {
      MessageBody update = DeviceOtaCapability.FirmwareUpdateRequest.builder()
            .withUrl("https://example.com/firmware.ota")
            .withPriority(DeviceOtaCapability.FirmwareUpdateRequest.PRIORITY_URGENT)
            .build();
      return MessageBody.buildMessage(type, update.getAttributes());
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

   // answered as not found, like a device at another place, without throwing, so the bus doesn't
   // log the request and its URL again; the strict executor mock fails the test if the driver saw it
   private void assertRefused(PlatformMessage message) throws Exception {
      long before = refused.getCount();
      MessageBody response = handler.handleMessage(message);
      assertTrue(message.getMessageType() + " from " + message.getSource() + " should be refused", response instanceof ErrorEvent);
      assertEquals(Errors.CODE_NOT_FOUND, ((ErrorEvent) response).getCode());
      assertEquals(before + 1, refused.getCount());
   }

   @Test
   public void testFirmwareUpdateFromThePlaceMonitorReachesTheDriver() throws Exception {
      PlatformMessage message = request(firmwareUpdate(), placeMonitor);
      EasyMock.expect(executor.fire(message)).andReturn(Futures.immediateFuture(null));
      replay();

      assertNull(handler.handleMessage(message));
   }

   @Test
   public void testFirmwareUpdateFromAnotherPlacesMonitorNeverReachesTheDriver() throws Exception {
      replay();
      assertRefused(request(firmwareUpdate(), Address.platformService(UUID.randomUUID(), PlaceMonitorSubsystemCapability.NAMESPACE)));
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

   // the driver falls back from an instanced type to onFirmwareUpdate
   @Test
   public void testInstancedFirmwareUpdateNeverReachesTheDriver() throws Exception {
      replay();
      for(String type : INSTANCED) {
         assertRefused(request(firmwareUpdate(type), Address.clientAddress("android", "1")));
         assertRefused(request(firmwareUpdate(type), Address.platformService(UUID.randomUUID(), SchedulerCapability.NAMESPACE)));
      }
   }

   // the device has no devota instance, so even the place monitor can't use one
   @Test
   public void testInstancedFirmwareUpdateFromThePlaceMonitorNeverReachesTheDriver() throws Exception {
      replay();
      for(String type : INSTANCED) {
         MessageBody response = handler.handleMessage(request(firmwareUpdate(type), placeMonitor));
         assertTrue(type, response instanceof ErrorEvent);
         assertEquals(type, Errors.CODE_UNSUPPORTED_TYPE, ((ErrorEvent) response).getCode());
      }
   }

   // as it arrives off the bus, with the type field outside the payload replaced
   private static PlatformMessage received(PlatformMessage message, String envelopeType) {
      JsonObject json = JSON.fromJson(JSON.toJson(message), JsonObject.class);
      assertEquals(message.getMessageType(), json.get("type").getAsString());
      json.addProperty("type", envelopeType);
      return JSON.fromJson(JSON.toJson(json), PlatformMessage.class);
   }

   // The handler checks the message's type and the driver dispatches on the payload's. A message
   // read off the bus takes its type from the payload, whatever the field beside it says, so the
   // two can't differ and there is nothing for the handler to compare.
   @Test
   public void testMessageTypeIsThePayloadsWhateverTheEnvelopeSays() throws Exception {
      PlatformMessage update = received(request(firmwareUpdate(), Address.hubService("ABC-1234", "hub")), DeviceOtaCapability.FirmwareUpdateCancelRequest.NAME);
      PlatformMessage cancel = received(request(DeviceOtaCapability.FirmwareUpdateCancelRequest.instance(), Address.hubService("ABC-1234", "hub")), DeviceOtaCapability.FirmwareUpdateRequest.NAME);
      assertEquals(DeviceOtaCapability.FirmwareUpdateRequest.NAME, update.getMessageType());
      assertEquals(update.getMessageType(), update.getValue().getMessageType());
      assertEquals(DeviceOtaCapability.FirmwareUpdateCancelRequest.NAME, cancel.getMessageType());
      assertEquals(cancel.getMessageType(), cancel.getValue().getMessageType());
      EasyMock.expect(executor.fire(cancel)).andReturn(Futures.immediateFuture(null));
      replay();

      assertRefused(update);
      assertNull(handler.handleMessage(cancel));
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
