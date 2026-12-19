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
package com.iris.platform.alarm.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import java.util.List;
import java.util.UUID;

import org.easymock.EasyMock;
import org.junit.Before;
import org.junit.Test;

import com.google.common.collect.ImmutableList;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.AlarmIncidentCapability;
import com.iris.messages.capability.PersonCapability;
import com.iris.messages.errors.ErrorEventException;
import com.iris.messages.model.Fixtures;
import com.iris.messages.model.Place;
import com.iris.messages.service.AlarmService;
import com.iris.platform.alarm.notification.strategy.NotificationStrategy;
import com.iris.platform.alarm.notification.strategy.NotificationStrategyRegistry;

/**
 * A cancel must reach the notification strategy even when its method is missing, otherwise the
 * call tree keeps running and the incident never leaves CANCELLING. A method other than KEYPAD or
 * APP is rejected by the dispatcher before the handler is called, so it isn't tested here.
 */
public class CancelAlertHandlerTest {

   private static final List<String> ALARMS = ImmutableList.of("PANIC");

   private NotificationStrategyRegistry registry;
   private NotificationStrategy strategy;
   private CancelAlertHandler handler;
   private Place place;
   private Address incident;
   private Address actor;

   @Before
   public void setUp() {
      registry = EasyMock.createMock(NotificationStrategyRegistry.class);
      strategy = EasyMock.createMock(NotificationStrategy.class);
      handler = new CancelAlertHandler(registry);
      place = Fixtures.createPlace();
      place.setId(UUID.randomUUID());
      incident = Address.platformService(UUID.randomUUID(), AlarmIncidentCapability.NAMESPACE);
      actor = Address.platformService(UUID.randomUUID(), PersonCapability.NAMESPACE);
   }

   @Test
   public void testMissingMethodStillCancels() {
      assertCancelled(null);
   }

   @Test
   public void testAppMethodCancels() {
      assertCancelled(AlarmService.CancelAlertRequest.METHOD_APP);
   }

   @Test
   public void testKeypadMethodCancels() {
      assertCancelled(AlarmService.CancelAlertRequest.METHOD_KEYPAD);
   }

   @Test
   public void testMissingAlarmsIsStillRejected() {
      EasyMock.replay(registry, strategy);
      try {
         handler.cancelAlert(cancelRequest(ImmutableList.<String>of()), place, AlarmService.CancelAlertRequest.METHOD_APP, ImmutableList.<String>of());
         fail("expected the request to be rejected");
      }
      catch(ErrorEventException e) {
         // expected
      }
      EasyMock.verify(registry, strategy);
   }

   private void assertCancelled(String method) {
      EasyMock.expect(registry.forPlace(place)).andReturn(strategy);
      EasyMock.expect(strategy.cancel(incident, place.getId(), actor, ALARMS)).andReturn(true);
      EasyMock.replay(registry, strategy);

      MessageBody response = handler.cancelAlert(cancelRequest(ALARMS), place, method, ALARMS);

      assertEquals(AlarmService.CancelAlertResponse.instance().getMessageType(), response.getMessageType());
      EasyMock.verify(registry, strategy);
   }

   private PlatformMessage cancelRequest(List<String> alarms) {
      MessageBody body = AlarmService.CancelAlertRequest.builder().withAlarms(alarms).build();
      return PlatformMessage
            .buildRequest(body, incident, Address.platformService(AlarmService.NAMESPACE))
            .withActor(actor)
            .withPlaceId(place.getId())
            .create();
   }
}
