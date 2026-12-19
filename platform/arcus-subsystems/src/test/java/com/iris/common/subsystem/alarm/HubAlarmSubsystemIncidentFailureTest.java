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
import java.util.Map;

import org.easymock.EasyMock;
import org.junit.Before;
import org.junit.Test;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.iris.common.subsystem.SubsystemUtils;
import com.iris.common.subsystem.alarm.panic.PanicAlarm;
import com.iris.common.subsystem.alarm.security.SecurityAlarm;
import com.iris.common.subsystem.alarm.water.WaterAlarm;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.capability.AlarmCapability;
import com.iris.messages.capability.AlarmSubsystemCapability;
import com.iris.messages.capability.HubAlarmCapability;
import com.iris.messages.capability.LeakH2OCapability;
import com.iris.messages.capability.SafetySubsystemCapability;
import com.iris.messages.model.Model;
import com.iris.messages.model.serv.AlarmModel;
import com.iris.messages.type.IncidentTrigger;

/**
 * A hub alarm whose incident can't be created must still shut off valves, handle the other
 * alarms and, when the platform signals the alert for an offline hub, reach ALERTING.
 */
public class HubAlarmSubsystemIncidentFailureTest extends HubAlarmSubsystemTestCase {

   private Model leak;
   private Model valve;
   private Model contact;
   private Model keypad;

   @Before
   public void createDevices() {
      leak = addLeakDetector(LeakH2OCapability.STATE_SAFE);
      valve = addShutoffValve();
      contact = addContactDevice();
      keypad = addKeyPad();
      updateModel(safetySubsystem.getAddress(), ImmutableMap.<String, Object>of(SafetySubsystemCapability.ATTR_WATERSHUTOFF, true));
   }

   @Test
   public void testValveShutoffAndLaterAlarmsStillHandledWhenIncidentCreationFails() throws Exception {
      // with Cassandra down both creating the incident and adding triggers to it fail for WATER
      expectAddAlertAndFail(WaterAlarm.NAME);
      incidentService.updateIncident(EasyMock.eq(context), EasyMock.<List<IncidentTrigger>>anyObject());
      EasyMock.expectLastCall().andThrow(new RuntimeException("Cassandra timeout"));
      // PANIC is synced after WATER and must still get its incident
      expectAddAlert(PanicAlarm.NAME, incidentAddress);
      expectUpdateIncident();
      stageDisarmed(ImmutableSet.<String>of());
      start();

      reportAlerts(
            waterAlert(trigger(WaterAlarm.NAME, IncidentTrigger.EVENT_LEAK, leak)),
            panicAlert(trigger(PanicAlarm.NAME, IncidentTrigger.EVENT_KEYPAD, keypad))
      );

      assertTrue("valves should still be shut off", requestAddresses.getValues().contains(valve.getAddress()));
      verify();
   }

   @Test
   public void testPrealertTimeoutStillAlertsWhenIncidentCreationFails() throws Exception {
      stagePreAlert(AlarmSubsystemCapability.SECURITYMODE_ON, contact);
      expectAddAlertAndFail(SecurityAlarm.NAME);
      start();

      SubsystemUtils.setTimeout(1, context, HubAlarmSubsystem.TO_PREALERTTIMER);
      subsystem.onEvent(timeout(HubAlarmSubsystem.TO_PREALERTTIMER), context);

      assertEquals(AlarmSubsystemCapability.ALARMSTATE_ALERTING, context.model().getAlarmState());
      assertEquals(AlarmCapability.ALERTSTATE_ALERT, AlarmModel.getAlertState(SecurityAlarm.NAME, context.model()));
      verify();
   }

   private void expectAddAlertAndFail(String alarm) {
      EasyMock
         .expect(incidentService.addAlert(EasyMock.eq(context), EasyMock.eq(alarm), EasyMock.<List<IncidentTrigger>>anyObject()))
         .andThrow(new RuntimeException("Cassandra timeout"));
   }

   private IncidentTrigger trigger(String alarm, String event, Model source) {
      IncidentTrigger trigger = new IncidentTrigger();
      trigger.setAlarm(alarm);
      trigger.setEvent(event);
      trigger.setSource(source.getAddress().getRepresentation());
      trigger.setTime(new Date());
      return trigger;
   }

   private Map<String, Object> waterAlert(IncidentTrigger... triggers) {
      return ImmutableMap.<String, Object>of(
            HubAlarmCapability.ATTR_WATERALERTSTATE, HubAlarmCapability.WATERALERTSTATE_ALERT,
            HubAlarmCapability.ATTR_WATERTRIGGERS, triggersToMap(triggers)
      );
   }

   private Map<String, Object> panicAlert(IncidentTrigger... triggers) {
      return ImmutableMap.<String, Object>of(
            HubAlarmCapability.ATTR_PANICALERTSTATE, HubAlarmCapability.PANICALERTSTATE_ALERT,
            HubAlarmCapability.ATTR_PANICTRIGGERS, triggersToMap(triggers)
      );
   }

   @SafeVarargs
   private final void reportAlerts(Map<String, Object>... alerts) {
      List<String> active = new ArrayList<>();
      MessageBody.Builder report =
            buildReport()
               .withAttribute(HubAlarmCapability.ATTR_ALARMSTATE, HubAlarmCapability.ALARMSTATE_ALERTING)
               .withAttribute(HubAlarmCapability.ATTR_CURRENTINCIDENT, incidentAddress.getId().toString());
      for(Map<String, Object> alert: alerts) {
         report.withAttributes(alert);
         active.add(alert.containsKey(HubAlarmCapability.ATTR_WATERALERTSTATE) ? WaterAlarm.NAME : PanicAlarm.NAME);
      }
      report.withAttribute(HubAlarmCapability.ATTR_ACTIVEALERTS, ImmutableList.copyOf(active));
      context.models().update(PlatformMessage.createBroadcast(report.create(), hub.getAddress()));
      commit();
   }
}
