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
package com.iris.platform.alarm.notification.strategy;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.easymock.EasyMock;
import org.junit.Test;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.inject.Inject;
import com.iris.common.alarm.AlertType;
import com.iris.core.messaging.memory.InMemoryPlatformMessageBus;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.DeviceCapability;
import com.iris.messages.capability.NotificationCapability;
import com.iris.messages.model.Fixtures;
import com.iris.messages.model.Person;
import com.iris.platform.alarm.incident.Trigger;
import com.iris.platform.alarm.notification.calltree.CallTreeExecutor;
import com.iris.platform.model.ModelEntity;

/**
 * Cancelling an incident must stop the sequential call tree whatever triggered the alarm. Uses a
 * real {@link CallTreeExecutor} with a one second delay between calls so a call tree that wasn't
 * stopped shows up as another notification.
 */
public class PremiumNotificationStrategyCancelTest extends NotificationStrategyTestCase {

   private static final long CALL_DELAY_SECS = 1;
   // long enough for the next call in the tree to have gone out had it not been stopped
   private static final long QUIET_PERIOD_MS = TimeUnit.SECONDS.toMillis(CALL_DELAY_SECS) * 2 + 500;

   @Inject
   private InMemoryPlatformMessageBus bus;

   private PremiumNotificationStrategy strategy;
   private Person cancelledBy;

   @Override
   public void setUp() throws Exception {
      super.setUp();
      NotificationStrategyConfig config = new NotificationStrategyConfig();
      config.setCallTreeSequentialTimeoutSecs(CALL_DELAY_SECS);
      strategy = new PremiumNotificationStrategy(config, new CallTreeExecutor(bus, mockPopulationCacheMgr), callTreeDao, modelLoader);
      cancelledBy = Fixtures.createPerson();
      cancelledBy.setId(UUID.randomUUID());
      EasyMock.expect(personDao.findById(cancelledBy.getId())).andReturn(cancelledBy).anyTimes();
      setupCallTree(2, callTreeEntry(UUID.randomUUID(), true), callTreeEntry(UUID.randomUUID(), true), callTreeEntry(UUID.randomUUID(), true));
   }

   @Test
   public void testCancelStopsRuleTriggeredPanic() throws Exception {
      Trigger trigger = setupRuleTrigger(placeId, 1, AlertType.PANIC, 1);
      replay();
      assertCancelStopsCallTree(trigger, String.format(NotificationConstants.KEY_TEMPLATE_FOR_TRIGGER_RULE, "panic"));
   }

   @Test
   public void testCancelStopsKeypadPanic() throws Exception {
      Trigger trigger = deviceTrigger(AlertType.PANIC, Trigger.Event.KEYPAD);
      replay();
      assertCancelStopsCallTree(trigger, NotificationConstants.PANIC_KEY);
   }

   @Test
   public void testCancelStopsVerifiedPanic() throws Exception {
      Trigger trigger = deviceTrigger(AlertType.PANIC, Trigger.Event.VERIFIED_ALARM);
      replay();
      assertCancelStopsCallTree(trigger, NotificationConstants.PANIC_KEY);
   }

   @Test
   public void testCancelStopsDeviceSecurity() throws Exception {
      Trigger trigger = deviceTrigger(AlertType.SECURITY, Trigger.Event.CONTACT);
      replay();
      assertCancelStopsCallTree(trigger, NotificationConstants.SECURITY_KEY);
   }

   @Test
   public void testCancelStopsVerifiedSecurity() throws Exception {
      Trigger trigger = deviceTrigger(AlertType.SECURITY, Trigger.Event.VERIFIED_ALARM);
      replay();
      assertCancelStopsCallTree(trigger, NotificationConstants.SECURITY_KEY);
   }

   @Test
   public void testAcknowledgeStopsRuleTriggeredPanic() throws Exception {
      Trigger trigger = setupRuleTrigger(placeId, 1, AlertType.PANIC, 1);
      replay();
      String msgKey = String.format(NotificationConstants.KEY_TEMPLATE_FOR_TRIGGER_RULE, "panic");
      strategy.execute(incidentAddress, placeId, ImmutableList.of(trigger));
      assertEquals(msgKey, msgKeyOf(bus.take()));

      strategy.acknowledge(incidentAddress, AlertType.PANIC);

      assertFalse("call tree kept going after it was acknowledged", drain().contains(msgKey));
   }

   @Test
   public void testCancelWithoutActorStillNotifies() throws Exception {
      Trigger trigger = deviceTrigger(AlertType.PANIC, Trigger.Event.KEYPAD);
      replay();
      strategy.execute(incidentAddress, placeId, ImmutableList.of(trigger));
      assertEquals(NotificationConstants.PANIC_KEY, msgKeyOf(bus.take()));

      // the platform clearing an incident the hub no longer has cancels without an actor
      assertTrue(strategy.cancel(incidentAddress, placeId, null, ImmutableList.of(AlertType.PANIC.name())));

      String cancelKey = String.format(NotificationConstants.KEY_TEMPLATE_FOR_CANCEL, "panic");
      List<PlatformMessage> cancels = new ArrayList<>();
      for(PlatformMessage message: drainMessages()) {
         if(cancelKey.equals(msgKeyOf(message))) {
            cancels.add(message);
         }
      }
      assertFalse("the cancel notification was not sent", cancels.isEmpty());
      for(PlatformMessage message: cancels) {
         Map<String, String> params = NotificationCapability.NotifyRequest.getMsgParams(message.getValue());
         assertEquals("", params.get(NotificationConstants.CancelParams.PARAM_CANCELL_BY_FIRSTNAME));
         assertEquals("", params.get(NotificationConstants.CancelParams.PARAM_CANCELL_BY_LASTNAME));
      }
   }

   private void assertCancelStopsCallTree(Trigger trigger, String msgKey) throws Exception {
      strategy.execute(incidentAddress, placeId, ImmutableList.of(trigger));
      // the first person in the call tree is notified straight away
      assertEquals(msgKey, msgKeyOf(bus.take()));

      assertTrue(strategy.cancel(incidentAddress, placeId, Address.fromString(cancelledBy.getAddress()), ImmutableList.of(trigger.getAlarm().name())));

      List<String> after = drain();
      assertFalse("call tree kept going after cancel: " + after, after.contains(msgKey));
      // the cancel itself is still sent to everyone
      assertTrue(after.contains(String.format(NotificationConstants.KEY_TEMPLATE_FOR_CANCEL, trigger.getAlarm().name().toLowerCase())));
   }

   private List<String> drain() throws InterruptedException {
      List<String> msgKeys = new ArrayList<>();
      for(PlatformMessage message: drainMessages()) {
         msgKeys.add(msgKeyOf(message));
      }
      return msgKeys;
   }

   private List<PlatformMessage> drainMessages() throws InterruptedException {
      List<PlatformMessage> messages = new ArrayList<>();
      long end = System.currentTimeMillis() + QUIET_PERIOD_MS;
      long remaining;
      while((remaining = end - System.currentTimeMillis()) > 0) {
         PlatformMessage message = bus.getMessageQueue().poll(remaining, TimeUnit.MILLISECONDS);
         if(message != null) {
            messages.add(message);
         }
      }
      return messages;
   }

   private String msgKeyOf(PlatformMessage message) {
      assertEquals(NotificationCapability.NotifyRequest.NAME, message.getMessageType());
      return NotificationCapability.NotifyRequest.getMsgKey(message.getValue());
   }

   private Trigger deviceTrigger(AlertType type, Trigger.Event event) {
      UUID deviceId = UUID.randomUUID();
      ModelEntity device = new ModelEntity(ImmutableMap.of(
            Capability.ATTR_ID, deviceId.toString(),
            Capability.ATTR_CAPS, ImmutableSet.of(Capability.NAMESPACE, DeviceCapability.NAMESPACE),
            Capability.ATTR_TYPE, DeviceCapability.NAMESPACE,
            DeviceCapability.ATTR_NAME, "Some Device",
            DeviceCapability.ATTR_DEVTYPEHINT, "Some Dev Type Hint"
      ));
      EasyMock.expect(deviceDao.modelById(deviceId)).andReturn(device).anyTimes();
      return Trigger.builder()
            .withSource(Address.platformDriverAddress(deviceId))
            .withTime(new Date())
            .withAlarm(type)
            .withEvent(event)
            .withSignalled(false)
            .build();
   }
}
