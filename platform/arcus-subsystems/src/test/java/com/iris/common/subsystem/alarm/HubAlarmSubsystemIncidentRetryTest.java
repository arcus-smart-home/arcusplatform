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
import java.util.UUID;

import org.easymock.Capture;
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
import com.iris.messages.address.Address;
import com.iris.messages.capability.AlarmCapability;
import com.iris.messages.capability.AlarmIncidentCapability;
import com.iris.messages.capability.AlarmSubsystemCapability;
import com.iris.messages.capability.HubAlarmCapability;
import com.iris.messages.capability.LeakH2OCapability;
import com.iris.messages.capability.SafetySubsystemCapability;
import com.iris.messages.event.MessageReceivedEvent;
import com.iris.messages.event.ScheduledEvent;
import com.iris.messages.model.Model;
import com.iris.messages.model.serv.AlarmModel;
import com.iris.messages.type.IncidentTrigger;

/**
 * A hub alarm whose incident can't be created must still shut off valves and handle the other
 * alarms, and the incident must be retried until it exists or the alarm is cancelled.
 */
public class HubAlarmSubsystemIncidentRetryTest extends HubAlarmSubsystemTestCase {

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
      expectAddAlertAndFail(WaterAlarm.NAME);
      expectAddAlert(PanicAlarm.NAME, incidentAddress);
      expectUpdateIncident();
      stageDisarmed(ImmutableSet.<String>of());
      start();

      reportAlerts(
            waterAlert(trigger(WaterAlarm.NAME, IncidentTrigger.EVENT_LEAK, leak)),
            panicAlert(trigger(PanicAlarm.NAME, IncidentTrigger.EVENT_KEYPAD, keypad))
      );

      assertTrue("valves should still be shut off", requestAddresses.getValues().contains(valve.getAddress()));
      assertTrue(AlarmIncidentRetry.isPending(context, WaterAlarm.NAME));
      assertFalse(AlarmIncidentRetry.isPending(context, PanicAlarm.NAME));
      assertTimeoutSet(AlarmIncidentRetry.TO_RETRY);
      verify();
   }

   @Test
   public void testRetryCreatesIncidentOnLaterAttempt() throws Exception {
      EasyMock
         .expect(incidentService.addAlert(EasyMock.eq(context), EasyMock.eq(WaterAlarm.NAME), EasyMock.<List<IncidentTrigger>>anyObject()))
         .andThrow(new RuntimeException("Cassandra timeout"))
         .andReturn(incidentAddress);
      Capture<List<IncidentTrigger>> history = expectUpdateIncident();
      stageDisarmed(ImmutableSet.<String>of());
      start();

      reportAlerts(waterAlert(trigger(WaterAlarm.NAME, IncidentTrigger.EVENT_LEAK, leak)));
      assertTrue(AlarmIncidentRetry.isPending(context, WaterAlarm.NAME));

      subsystem.onEvent(timeout(AlarmIncidentRetry.TO_RETRY), context);

      assertFalse(AlarmIncidentRetry.hasPending(context));
      assertTimeoutCleared(AlarmIncidentRetry.TO_RETRY);
      // the trigger that arrived while the incident was missing is recorded once it exists
      assertEquals(1, history.getValue().size());
      verify();
   }

   @Test
   public void testLaterReportWithNewTriggerCreatesMissingIncident() throws Exception {
      Capture<List<IncidentTrigger>> created = EasyMock.newCapture();
      EasyMock
         .expect(incidentService.addAlert(EasyMock.eq(context), EasyMock.eq(WaterAlarm.NAME), EasyMock.capture(created)))
         .andThrow(new RuntimeException("unavailable"))
         .andReturn(incidentAddress);
      expectUpdateIncident();
      stageDisarmed(ImmutableSet.<String>of());
      start();

      IncidentTrigger first = trigger(WaterAlarm.NAME, IncidentTrigger.EVENT_LEAK, leak);
      reportAlerts(waterAlert(first));
      assertTrue(AlarmIncidentRetry.isPending(context, WaterAlarm.NAME));

      // a report with nothing new doesn't retry early
      reportAlerts(waterAlert(first));
      assertTrue(AlarmIncidentRetry.isPending(context, WaterAlarm.NAME));

      Model leak2 = addLeakDetector(LeakH2OCapability.STATE_SAFE);
      reportAlerts(waterAlert(first, trigger(WaterAlarm.NAME, IncidentTrigger.EVENT_LEAK, leak2)));

      assertFalse(AlarmIncidentRetry.hasPending(context));
      assertEquals(2, created.getValue().size());
      verify();
   }

   @Test
   public void testNewTriggersForAWaitingAlarmDoNotDelayAnotherAlarmsRetry() throws Exception {
      EasyMock
         .expect(incidentService.addAlert(EasyMock.eq(context), EasyMock.eq(PanicAlarm.NAME), EasyMock.<List<IncidentTrigger>>anyObject()))
         .andThrow(new RuntimeException("Cassandra timeout"))
         .andReturn(incidentAddress);
      // WATER fails its first attempt and the attempt its next report makes
      EasyMock
         .expect(incidentService.addAlert(EasyMock.eq(context), EasyMock.eq(WaterAlarm.NAME), EasyMock.<List<IncidentTrigger>>anyObject()))
         .andThrow(new RuntimeException("Cassandra timeout")).times(2);
      expectUpdateIncident();
      stageDisarmed(ImmutableSet.<String>of());
      start();

      IncidentTrigger firstLeak = trigger(WaterAlarm.NAME, IncidentTrigger.EVENT_LEAK, leak);
      IncidentTrigger panic = trigger(PanicAlarm.NAME, IncidentTrigger.EVENT_KEYPAD, keypad);
      reportAlerts(waterAlert(firstLeak), panicAlert(panic));
      assertTrue(AlarmIncidentRetry.isPending(context, WaterAlarm.NAME));
      assertTrue(AlarmIncidentRetry.isPending(context, PanicAlarm.NAME));
      // 4 s pass, both retries are due in about 1 s
      advanceIncidentRetryClock(AlarmIncidentRetry.INITIAL_DELAY_MS - 1000);
      Date retry = context.getVariable(AlarmIncidentRetry.TO_RETRY).as(Date.class);

      // WATER triggers again and that attempt fails too
      Model leak2 = addLeakDetector(LeakH2OCapability.STATE_SAFE);
      reportAlerts(waterAlert(firstLeak, trigger(WaterAlarm.NAME, IncidentTrigger.EVENT_LEAK, leak2)), panicAlert(panic));
      assertEquals(2, AlarmIncidentRetry.getPendingAlarms(context).get(WaterAlarm.NAME).getFailures());
      assertEquals("a failed attempt on a new trigger must not move the timer later", retry, context.getVariable(AlarmIncidentRetry.TO_RETRY).as(Date.class));

      // PANIC is retried when it is due, WATER waits for its own backoff
      subsystem.onEvent(timeout(AlarmIncidentRetry.TO_RETRY), context);
      assertFalse(AlarmIncidentRetry.isPending(context, PanicAlarm.NAME));
      assertTrue(AlarmIncidentRetry.isPending(context, WaterAlarm.NAME));
      assertEquals(2, AlarmIncidentRetry.getPendingAlarms(context).get(WaterAlarm.NAME).getFailures());
      assertEquals(
            AlarmIncidentRetry.getPendingAlarms(context).get(WaterAlarm.NAME).getDue(),
            context.getVariable(AlarmIncidentRetry.TO_RETRY).as(Date.class).getTime()
      );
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
      assertTrue(AlarmIncidentRetry.isPending(context, SecurityAlarm.NAME));
      assertTimeoutSet(AlarmIncidentRetry.TO_RETRY);
      verify();
   }

   @Test
   public void testCompletedEarlierIncidentKeepsRetry() throws Exception {
      EasyMock
         .expect(incidentService.addAlert(EasyMock.eq(context), EasyMock.eq(WaterAlarm.NAME), EasyMock.<List<IncidentTrigger>>anyObject()))
         .andThrow(new RuntimeException("Cassandra timeout"))
         .andReturn(incidentAddress);
      expectUpdateIncident();
      stageDisarmed(ImmutableSet.<String>of());
      start();

      reportAlerts(waterAlert(trigger(WaterAlarm.NAME, IncidentTrigger.EVENT_LEAK, leak)));
      assertTrue(AlarmIncidentRetry.isPending(context, WaterAlarm.NAME));

      // an incident cancelled before this alarm went off completes while this one's is still missing
      Address earlier = Address.platformService(UUID.randomUUID(), AlarmIncidentCapability.NAMESPACE);
      PlatformMessage completed = PlatformMessage.broadcast().from(earlier).withPlaceId(context.getPlaceId())
            .withPayload(AlarmIncidentCapability.CompletedEvent.instance()).create();
      subsystem.onEvent(new MessageReceivedEvent(completed), context);
      commit();
      assertTrue(AlarmIncidentRetry.isPending(context, WaterAlarm.NAME));
      assertTimeoutSet(AlarmIncidentRetry.TO_RETRY);

      subsystem.onEvent(timeout(AlarmIncidentRetry.TO_RETRY), context);
      assertFalse(AlarmIncidentRetry.hasPending(context));
      assertTimeoutCleared(AlarmIncidentRetry.TO_RETRY);
      verify();
   }

   @Test
   public void testDisarmStopsRetry() throws Exception {
      expectAddAlertAndFail(WaterAlarm.NAME);
      stageDisarmed(ImmutableSet.<String>of());
      start();

      reportAlerts(waterAlert(trigger(WaterAlarm.NAME, IncidentTrigger.EVENT_LEAK, leak)));
      assertTrue(AlarmIncidentRetry.isPending(context, WaterAlarm.NAME));
      Date staleRetry = context.getVariable(AlarmIncidentRetry.TO_RETRY).as(Date.class);

      disarm();
      assertFalse(AlarmIncidentRetry.hasPending(context));
      assertTimeoutCleared(AlarmIncidentRetry.TO_RETRY);

      // the old wake up still fires but doesn't try to create anything
      subsystem.onEvent(new ScheduledEvent(model.getAddress(), staleRetry.getTime()), context);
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
