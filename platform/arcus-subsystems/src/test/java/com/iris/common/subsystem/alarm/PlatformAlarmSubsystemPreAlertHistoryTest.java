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
import java.util.UUID;

import org.easymock.Capture;
import org.easymock.EasyMock;
import org.junit.Before;
import org.junit.Test;

import com.google.common.collect.ImmutableSet;
import com.iris.common.subsystem.alarm.security.SecurityAlarm;
import com.iris.messages.address.Address;
import com.iris.messages.capability.AlarmIncidentCapability;
import com.iris.messages.capability.AlarmSubsystemCapability;
import com.iris.messages.model.Model;
import com.iris.messages.model.subs.SecurityAlarmModeModel;
import com.iris.messages.type.IncidentTrigger;

/**
 * A failure writing the incident history when the entry delay starts must not stop later
 * triggers during the entry delay from being recorded on the pre-alert incident.
 */
public class PlatformAlarmSubsystemPreAlertHistoryTest extends PlatformAlarmSubsystemTestCase {

   private Model contact1;
   private Model contact2;

   @Before
   public void createDevices() {
      contact1 = addContactDevice();
      contact2 = addContactDevice();
      SecurityAlarmModeModel.setDevices(
            AlarmSubsystemCapability.SECURITYMODE_ON,
            securitySubsystem,
            ImmutableSet.of(contact1.getAddress().getRepresentation(), contact2.getAddress().getRepresentation())
      );
      SecurityAlarmModeModel.setEntranceDelaySec(AlarmSubsystemCapability.SECURITYMODE_ON, securitySubsystem, 30);
      // without a hub the subsystem doesn't send it anything, which this test doesn't need
      removeModel(hub.getAddress());
   }

   @Test
   public void testHistoryFailureStillRecordsLaterEntryDelayTriggers() throws Exception {
      stageArmed(AlarmSubsystemCapability.SECURITYMODE_ON);
      Address prealert = Address.platformService(UUID.randomUUID(), AlarmIncidentCapability.NAMESPACE);
      EasyMock
         .expect(incidentService.addPreAlert(EasyMock.eq(context), EasyMock.eq(SecurityAlarm.NAME), EasyMock.isA(Date.class), EasyMock.<List<IncidentTrigger>>anyObject()))
         .andReturn(prealert);
      incidentService.updateIncidentHistory(EasyMock.eq(context), EasyMock.<List<IncidentTrigger>>anyObject());
      EasyMock.expectLastCall().andThrow(new RuntimeException("history write timed out"));
      Capture<List<IncidentTrigger>> later = expectUpdateIncidentHistory();
      start();

      trigger(contact1);
      assertEquals(AlarmSubsystemCapability.ALARMSTATE_PREALERT, context.model().getAlarmState());
      assertEquals(prealert.getRepresentation(), context.model().getCurrentIncident());

      // the next trigger during the entry delay is still recorded on the incident, on its own
      trigger(contact2);
      assertEquals(AlarmSubsystemCapability.ALARMSTATE_PREALERT, context.model().getAlarmState());
      assertTrue("the later trigger should be recorded", later.hasCaptured());
      assertEquals(1, later.getValue().size());
      assertEquals(contact2.getAddress().getRepresentation(), later.getValue().get(0).getSource());
      verify();
   }
}
