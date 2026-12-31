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
package com.iris.common.subsystem.alarm;

import java.util.Date;
import java.util.List;

import org.easymock.EasyMock;
import org.junit.Test;

import com.google.common.collect.ImmutableSet;
import com.iris.common.subsystem.alarm.co.CarbonMonoxideAlarm;
import com.iris.common.subsystem.alarm.security.SecurityAlarm;
import com.iris.common.subsystem.alarm.smoke.SmokeAlarm;
import com.iris.messages.address.Address;
import com.iris.messages.capability.AlarmCapability;
import com.iris.messages.capability.AlarmSubsystemCapability;
import com.iris.messages.capability.CarbonMonoxideCapability;
import com.iris.messages.capability.SmokeCapability;
import com.iris.messages.capability.ThermostatCapability;
import com.iris.messages.model.Model;
import com.iris.messages.model.serv.AlarmModel;
import com.iris.messages.model.subs.SecurityAlarmModeModel;
import com.iris.messages.model.test.ModelFixtures;
import com.iris.messages.service.AlarmService;
import com.iris.messages.type.IncidentTrigger;

/**
 * An alarm whose incident can't be created must still alert and run its actions, and it must
 * still be possible to stop it.
 */
public class PlatformAlarmSubsystemIncidentFailureTest extends PlatformAlarmSubsystemTestCase {

   @Test
   public void testAlarmStillAlertsAndShutsOffFansWhenIncidentCreationFails() throws Exception {
      Model co = addCODevice(CarbonMonoxideCapability.CO_SAFE);
      Model thermostat = addModel(
            ModelFixtures
               .buildDeviceAttributes(ThermostatCapability.NAMESPACE)
               .put(ThermostatCapability.ATTR_HVACMODE, ThermostatCapability.HVACMODE_COOL)
               .create()
      );
      expectAddAlertAndFail(CarbonMonoxideAlarm.NAME);
      start();

      trigger(co);

      assertAlerting(CarbonMonoxideAlarm.NAME);
      assertEquals("", context.model().getCurrentIncident());
      assertTrue("fans should still be shut off", requestAddresses.getValues().contains(thermostat.getAddress()));
      verify();
   }

   @Test
   public void testDisarmCancelsAnAlarmAlertingWithoutAnIncident() throws Exception {
      Model smoke = addSmokeDevice(SmokeCapability.SMOKE_SAFE);
      expectAddAlertAndFail(SmokeAlarm.NAME);
      EasyMock
         .expect(incidentService.cancel(EasyMock.eq(context), EasyMock.anyObject(Address.class), EasyMock.eq(AlarmService.CancelAlertRequest.METHOD_APP)))
         .andReturn(null);
      start();

      trigger(smoke);
      assertAlerting(SmokeAlarm.NAME);

      disarm();

      assertFalse(AlarmCapability.ALERTSTATE_ALERT.equals(AlarmModel.getAlertState(SmokeAlarm.NAME, context.model())));
      assertFalse(AlarmSubsystemCapability.ALARMSTATE_ALERTING.equals(context.model().getAlarmState()));
      verify();
   }

   @Test
   public void testEntranceDelayStillStartsWhenPreAlertIncidentCreationFails() throws Exception {
      Model contact = addContactDevice();
      SecurityAlarmModeModel.setDevices(
            AlarmSubsystemCapability.SECURITYMODE_ON,
            securitySubsystem,
            ImmutableSet.of(contact.getAddress().getRepresentation())
      );
      SecurityAlarmModeModel.setEntranceDelaySec(AlarmSubsystemCapability.SECURITYMODE_ON, securitySubsystem, 30);
      // without a hub the subsystem doesn't send it anything, which this test doesn't need
      removeModel(hub.getAddress());
      stageArmed(AlarmSubsystemCapability.SECURITYMODE_ON);
      EasyMock
         .expect(incidentService.addPreAlert(EasyMock.eq(context), EasyMock.eq(SecurityAlarm.NAME), EasyMock.isA(Date.class), EasyMock.<List<IncidentTrigger>>anyObject()))
         .andThrow(new RuntimeException("Cassandra timeout"));
      start();

      trigger(contact);

      assertEquals(AlarmSubsystemCapability.ALARMSTATE_PREALERT, context.model().getAlarmState());
      assertEquals(AlarmCapability.ALERTSTATE_PREALERT, AlarmModel.getAlertState(SecurityAlarm.NAME, context.model()));
      verify();
   }

   private void expectAddAlertAndFail(String alarm) {
      EasyMock
         .expect(incidentService.addAlert(EasyMock.eq(context), EasyMock.eq(alarm), EasyMock.<List<IncidentTrigger>>anyObject()))
         .andThrow(new RuntimeException("Cassandra timeout"));
   }
}
