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

import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.easymock.EasyMock;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.Futures;
import com.iris.device.attributes.AttributeMap;
import com.iris.driver.DeviceDriver;
import com.iris.driver.DeviceDriverContext;
import com.iris.driver.service.executor.DriverExecutor;
import com.iris.driver.service.executor.DriverExecutorRegistry;
import com.iris.messages.ErrorEvent;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.ButtonCapability;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.DoorLockCapability;
import com.iris.messages.capability.SwitchCapability;
import com.iris.messages.errors.Errors;

/**
 * A driver handles an instanced message type, such as base:SetAttributes:x, with its handler for
 * that instance if it has one and otherwise with the handler for the named type. Checks before the
 * driver compare exact types, so an instance the device doesn't have would get the named type's
 * behaviour without its checks. Only a capability instance the driver declares can be addressed.
 */
public class MessageHandlerInstanceTest {

   private final UUID devicePlace = UUID.randomUUID();
   private final Address device = Address.platformDriverAddress(UUID.randomUUID());
   private final Address client = Address.clientAddress("android", "1");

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

      // a two gang switch: instances sw1 and sw2 of swit
      AttributeMap attributes = AttributeMap.newMap();
      attributes.set(Capability.KEY_INSTANCES, ImmutableMap.<String, Set<String>>of(
            "sw1", ImmutableSet.of(SwitchCapability.NAMESPACE),
            "sw2", ImmutableSet.of(SwitchCapability.NAMESPACE)));

      EasyMock.expect(registry.loadConsumer(device)).andReturn(executor).anyTimes();
      EasyMock.expect(executor.context()).andReturn(context).anyTimes();
      EasyMock.expect(executor.driver()).andReturn(driver).anyTimes();
      EasyMock.expect(context.getPlaceId()).andReturn(devicePlace).anyTimes();
      EasyMock.expect(driver.getBaseAttributes()).andReturn(attributes).anyTimes();
   }

   @After
   public void tearDown() {
      EasyMock.verify(registry, executor, context, driver);
   }

   private void replay() {
      EasyMock.replay(registry, executor, context, driver);
   }

   private PlatformMessage request(String type, Map<String, Object> attributes) {
      return
            PlatformMessage
               .request(device)
               .from(client)
               .withPayload(MessageBody.buildMessage(type, attributes))
               .withPlaceId(devicePlace)
               .create();
   }

   // the strict executor mock fails the test if the driver saw the message
   private void assertUnsupported(PlatformMessage message) throws Exception {
      MessageBody response = handler.handleMessage(message);
      assertTrue(message.getMessageType() + " should be refused", response instanceof ErrorEvent);
      assertEquals(Errors.CODE_UNSUPPORTED_TYPE, ((ErrorEvent) response).getCode());
   }

   // base:SetAttributes:x would reach the driver's attribute writes while the authorizer checked it
   // as a base method rather than a write to each attribute
   @Test
   public void testInstancedSetAttributesNeverReachesTheDriver() throws Exception {
      replay();
      Map<String, Object> unlock = ImmutableMap.of(DoorLockCapability.ATTR_LOCKSTATE, DoorLockCapability.LOCKSTATE_UNLOCKED);
      assertUnsupported(request(Capability.CMD_SET_ATTRIBUTES + ":x", unlock));
      assertUnsupported(request(Capability.CMD_SET_ATTRIBUTES + ":", unlock));
      assertUnsupported(request(Capability.CMD_SET_ATTRIBUTES + ":x:y", unlock));
      // base isn't a multi-instance capability, whatever instances the device has
      assertUnsupported(request(Capability.CMD_SET_ATTRIBUTES + ":sw1", unlock));
   }

   @Test
   public void testInstanceOfAnotherCapabilityNeverReachesTheDriver() throws Exception {
      replay();
      assertUnsupported(request(ButtonCapability.NAMESPACE + ":Press:sw1", ImmutableMap.of()));
      assertUnsupported(request(SwitchCapability.NAMESPACE + ":Toggle:sw3", ImmutableMap.of()));
   }

   @Test
   public void testInstanceTheDriverDeclaresReachesTheDriver() throws Exception {
      PlatformMessage message = request(SwitchCapability.NAMESPACE + ":Toggle:sw2", ImmutableMap.of());
      EasyMock.expect(executor.fire(message)).andReturn(Futures.immediateFuture(null));
      replay();

      assertNull(handler.handleMessage(message));
   }

   // and instanced attributes in a named write are the driver's to check, as before
   @Test
   public void testNamedSetAttributesWithAnInstancedAttributeReachesTheDriver() throws Exception {
      PlatformMessage message = request(Capability.CMD_SET_ATTRIBUTES, ImmutableMap.of(SwitchCapability.ATTR_STATE + ":sw1", SwitchCapability.STATE_ON));
      EasyMock.expect(executor.fire(message)).andReturn(Futures.immediateFuture(null));
      replay();

      assertNull(handler.handleMessage(message));
   }
}
