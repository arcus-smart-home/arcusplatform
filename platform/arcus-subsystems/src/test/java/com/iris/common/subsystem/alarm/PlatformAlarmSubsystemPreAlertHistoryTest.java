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

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import org.easymock.Capture;
import org.easymock.CaptureType;
import org.easymock.EasyMock;
import org.easymock.IExpectationSetters;
import org.junit.Before;
import org.junit.Test;

import com.google.common.collect.ImmutableSet;
import com.iris.common.subsystem.alarm.security.SecurityAlarm;
import com.iris.messages.address.Address;
import com.iris.messages.capability.AlarmCapability;
import com.iris.messages.capability.AlarmIncidentCapability;
import com.iris.messages.capability.AlarmSubsystemCapability;
import com.iris.messages.model.Model;
import com.iris.messages.model.subs.SecurityAlarmModeModel;
import com.iris.messages.type.IncidentTrigger;

/**
 * A failure writing the incident history when the entry delay starts must not stop later
 * triggers during the entry delay from being recorded on the pre-alert incident, and the
 * triggers in the failed write must be written again later.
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
   public void testHistoryFailureIsWrittenAgainByTheSameChange() throws Exception {
      stageArmed(AlarmSubsystemCapability.SECURITYMODE_ON);
      Address prealert = expectAddPreAlert(Address.platformService(UUID.randomUUID(), AlarmIncidentCapability.NAMESPACE));
      Capture<List<IncidentTrigger>> writes = expectHistoryWrites(false, true, true);
      start();

      // the write when the entry delay starts fails, and the trigger change that came with it
      // writes the trigger again
      trigger(contact1);
      assertEquals(AlarmSubsystemCapability.ALARMSTATE_PREALERT, context.model().getAlarmState());
      assertEquals(prealert.getRepresentation(), context.model().getCurrentIncident());
      assertEquals(2, writes.getValues().size());
      assertSources(writes.getValues().get(1), contact1);

      // the next trigger during the entry delay is recorded on its own
      trigger(contact2);
      assertEquals(3, writes.getValues().size());
      assertSources(writes.getValues().get(2), contact2);
      verify();
   }

   @Test
   public void testHistoryFailureStillRecordsLaterEntryDelayTriggers() throws Exception {
      stageArmed(AlarmSubsystemCapability.SECURITYMODE_ON);
      Address prealert = expectAddPreAlert(Address.platformService(UUID.randomUUID(), AlarmIncidentCapability.NAMESPACE));
      // the write when the entry delay starts and the one for the trigger change with it fail
      Capture<List<IncidentTrigger>> writes = expectHistoryWrites(false, false, true);
      start();

      trigger(contact1);
      assertEquals(AlarmSubsystemCapability.ALARMSTATE_PREALERT, context.model().getAlarmState());
      assertEquals(prealert.getRepresentation(), context.model().getCurrentIncident());
      assertEquals(2, writes.getValues().size());

      // the next trigger during the entry delay is still recorded on the incident, and the
      // trigger whose writes failed is written again with it
      trigger(contact2);
      assertEquals(AlarmSubsystemCapability.ALARMSTATE_PREALERT, context.model().getAlarmState());
      assertEquals(3, writes.getValues().size());
      assertSources(writes.getValues().get(2), contact1, contact2);
      verify();
   }

   @Test
   public void testHistoryFailureIsWrittenWhenTheAlarmGoesOff() throws Exception {
      stageArmed(AlarmSubsystemCapability.SECURITYMODE_ON);
      Address prealert = expectAddPreAlert(Address.platformService(UUID.randomUUID(), AlarmIncidentCapability.NAMESPACE));
      Capture<List<IncidentTrigger>> writes = expectHistoryWrites(false, false);
      expectAddAlert(SecurityAlarm.NAME, prealert);
      Capture<List<IncidentTrigger>> history = expectUpdateIncident();
      start();

      trigger(contact1);
      assertEquals(AlarmSubsystemCapability.ALARMSTATE_PREALERT, context.model().getAlarmState());
      assertEquals(2, writes.getValues().size());

      // the entry delay runs out
      subsystem.onEvent(timeout(SecurityAlarm.NAME + ":" + AlarmCapability.ALERTSTATE_PREALERT), context);
      commit();
      assertEquals(AlarmSubsystemCapability.ALARMSTATE_ALERTING, context.model().getAlarmState());
      assertEquals(prealert.getRepresentation(), context.model().getCurrentIncident());
      // the trigger that started the entry delay is written to the history now
      assertTrue("the triggers should be recorded", history.hasCaptured());
      assertSources(history.getValue(), contact1);
      verify();
   }

   private Address expectAddPreAlert(Address prealert) {
      EasyMock
         .expect(incidentService.addPreAlert(EasyMock.eq(context), EasyMock.eq(SecurityAlarm.NAME), EasyMock.isA(Date.class), EasyMock.<List<IncidentTrigger>>anyObject()))
         .andReturn(prealert);
      return prealert;
   }

   /**
    * Expects one incident history write for each result given, true for a write that succeeds
    * and false for one that fails, in that order, and captures the triggers of every write.
    */
   private Capture<List<IncidentTrigger>> expectHistoryWrites(boolean... results) {
      Capture<List<IncidentTrigger>> writes = EasyMock.newCapture(CaptureType.ALL);
      incidentService.updateIncidentHistory(EasyMock.eq(context), EasyMock.capture(writes));
      IExpectationSetters<Object> expectation = EasyMock.expectLastCall();
      for(boolean succeeds: results) {
         expectation = succeeds ? expectation.andVoid() : expectation.andThrow(new RuntimeException("history write timed out"));
      }
      return writes;
   }

   private void assertSources(List<IncidentTrigger> triggers, Model... devices) {
      List<String> sources = new ArrayList<>();
      for(IncidentTrigger trigger: triggers) {
         sources.add(trigger.getSource());
      }
      List<String> expected = new ArrayList<>();
      for(Model device: devices) {
         expected.add(device.getAddress().getRepresentation());
      }
      assertEquals(expected, sources);
   }
}
