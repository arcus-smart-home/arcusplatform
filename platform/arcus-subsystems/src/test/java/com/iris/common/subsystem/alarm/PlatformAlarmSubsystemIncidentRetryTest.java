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
import java.util.concurrent.TimeUnit;

import org.easymock.Capture;
import org.easymock.EasyMock;
import org.junit.Before;
import org.junit.Test;

import com.iris.common.subsystem.SubsystemUtils;
import com.iris.common.subsystem.alarm.co.CarbonMonoxideAlarm;
import com.iris.common.subsystem.alarm.incident.AlarmIncidentService;
import com.iris.common.subsystem.alarm.smoke.SmokeAlarm;
import com.iris.common.subsystem.event.SubsystemLifecycleEvent;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.AlarmCapability;
import com.iris.messages.capability.AlarmIncidentCapability;
import com.iris.messages.capability.CarbonMonoxideCapability;
import com.iris.messages.capability.ClasspathDefinitionRegistry;
import com.iris.messages.capability.SafetySubsystemCapability;
import com.iris.messages.capability.SmokeCapability;
import com.iris.messages.capability.ThermostatCapability;
import com.iris.messages.event.MessageReceivedEvent;
import com.iris.messages.event.ScheduledEvent;
import com.iris.messages.model.Model;
import com.iris.messages.model.serv.AlarmModel;
import com.iris.messages.model.test.ModelFixtures;
import com.iris.messages.service.AlarmService;
import com.iris.messages.type.IncidentTrigger;

/**
 * An alarm whose incident can't be created must still alert, and the incident must be
 * retried until it exists or the alarm is cancelled.
 */
public class PlatformAlarmSubsystemIncidentRetryTest extends PlatformAlarmSubsystemTestCase {

   private Model smoke1;
   private Model smoke2;
   private Model smoke3;
   private Model co;
   private Model thermostat;

   @Before
   public void startSubsystem() throws Exception {
      smoke1 = addSmokeDevice(SmokeCapability.SMOKE_SAFE);
      smoke2 = addSmokeDevice(SmokeCapability.SMOKE_SAFE);
      smoke3 = addSmokeDevice(SmokeCapability.SMOKE_SAFE);
      co = addCODevice(CarbonMonoxideCapability.CO_SAFE);
      thermostat = addModel(
            ModelFixtures
               .buildDeviceAttributes(ThermostatCapability.NAMESPACE)
               .put(ThermostatCapability.ATTR_HVACMODE, ThermostatCapability.HVACMODE_COOL)
               .create()
      );
      init(subsystem);
   }

   @Test
   public void testAlarmStillAlertsAndShutsOffFansWhenIncidentCreationFails() {
      expectAddAlertAndFail(CarbonMonoxideAlarm.NAME);
      replay();

      trigger(co);

      assertAlerting(CarbonMonoxideAlarm.NAME);
      assertEquals("", context.model().getCurrentIncident());
      assertTrue(requestAddresses.getValues().contains(thermostat.getAddress()));
      assertRetryPending(CarbonMonoxideAlarm.NAME);
      verify();
   }

   @Test
   public void testRetryCreatesIncidentOnLaterAttempt() {
      Address incident = incidentAddress;
      Capture<List<IncidentTrigger>> triggers = EasyMock.newCapture();
      EasyMock
         .expect(incidentService.addAlert(EasyMock.eq(context), EasyMock.eq(SmokeAlarm.NAME), EasyMock.capture(triggers)))
         .andThrow(new RuntimeException("write timed out"))
         .andThrow(new RuntimeException("write timed out"))
         .andReturn(incident);
      expectUpdateIncident();
      replay();

      trigger(smoke1);
      assertAlerting(SmokeAlarm.NAME);
      assertRetryPending(SmokeAlarm.NAME);
      Date firstRetry = retryTime();
      assertTrue("first retry should be about 5 s out", firstRetry.getTime() - System.currentTimeMillis() <= AlarmIncidentRetry.INITIAL_DELAY_MS);

      fireRetry();
      assertRetryPending(SmokeAlarm.NAME);
      Date secondRetry = retryTime();
      assertTrue("second retry should back off", secondRetry.getTime() - System.currentTimeMillis() > AlarmIncidentRetry.INITIAL_DELAY_MS);

      fireRetry();
      assertEquals(incident.getRepresentation(), context.model().getCurrentIncident());
      assertNoRetryPending();
      assertAlerting(SmokeAlarm.NAME);
      assertEquals(1, triggers.getValue().size());
      assertEquals(smoke1.getAddress().getRepresentation(), triggers.getValue().get(0).getSource());
      verify();
   }

   @Test
   public void testLaterTriggerCreatesMissingIncident() {
      Capture<List<IncidentTrigger>> triggers = EasyMock.newCapture();
      EasyMock
         .expect(incidentService.addAlert(EasyMock.eq(context), EasyMock.eq(SmokeAlarm.NAME), EasyMock.capture(triggers)))
         .andThrow(new RuntimeException("unavailable"))
         .andReturn(incidentAddress);
      expectUpdateIncident();
      replay();

      trigger(smoke1);
      assertRetryPending(SmokeAlarm.NAME);

      trigger(smoke2);
      assertEquals(incidentAddress.getRepresentation(), context.model().getCurrentIncident());
      assertNoRetryPending();
      // the incident is created with every trigger so far
      assertEquals(2, triggers.getValue().size());
      verify();
   }

   @Test
   public void testRetryContinuesAfterRestart() throws Exception {
      expectAddAlertAndFail(SmokeAlarm.NAME);
      replay();
      trigger(smoke1);
      assertRetryPending(SmokeAlarm.NAME);
      verify();

      // a new instance only has what was saved with the subsystem, and the timer was lost
      reset();
      context.setVariable(AlarmIncidentRetry.TO_RETRY, null);
      expectAddAlert(SmokeAlarm.NAME, incidentAddress);
      expectUpdateIncident();
      replay();

      PlatformAlarmSubsystem restarted = new PlatformAlarmSubsystem(incidentService, true);
      restarted.setDefinitionRegistry(ClasspathDefinitionRegistry.instance());
      restarted.onEvent(SubsystemLifecycleEvent.started(context.model().getAddress()), context);
      assertTimeoutSet(AlarmIncidentRetry.TO_RETRY);

      restarted.onEvent(timeout(AlarmIncidentRetry.TO_RETRY), context);
      assertEquals(incidentAddress.getRepresentation(), context.model().getCurrentIncident());
      assertNoRetryPending();
      verify();
   }

   @Test
   public void testLostTimerIsReplacedWithoutARestart() {
      EasyMock
         .expect(incidentService.addAlert(EasyMock.eq(context), EasyMock.eq(SmokeAlarm.NAME), EasyMock.<List<IncidentTrigger>>anyObject()))
         .andThrow(new RuntimeException("Cassandra timeout"))
         .andThrow(new RuntimeException("Cassandra timeout"))
         .andReturn(incidentAddress);
      expectUpdateIncident();
      replay();

      trigger(smoke1);
      assertRetryPending(SmokeAlarm.NAME);
      // a minute passes and the retry's wake-up never arrives, so the saved timer is in the past
      advanceIncidentRetryClock(TimeUnit.MINUTES.toMillis(1));
      Date lost = retryTime();
      assertTrue(lost.getTime() < System.currentTimeMillis() - SubsystemUtils.TIMEOUT_JITTER_MS);

      // SMOKE triggers again and that attempt fails too: no due time is earlier than the lost
      // timer, but it is replaced with SMOKE's next attempt
      trigger(smoke2);
      assertEquals(2, failures(SmokeAlarm.NAME));
      assertTrue(dueTime(SmokeAlarm.NAME) > System.currentTimeMillis());
      assertEquals("a lost timer must be replaced", dueTime(SmokeAlarm.NAME), retryTime().getTime());
      assertTimeoutSet(AlarmIncidentRetry.TO_RETRY);

      // and the timed retries carry on
      fireRetry();
      assertEquals(incidentAddress.getRepresentation(), context.model().getCurrentIncident());
      assertNoRetryPending();
      verify();
   }

   @Test
   public void testFirstFailureOfAnotherAlarmDoesNotDelayARetryThatIsDue() {
      // CO fails its first attempt and three retries, then succeeds
      EasyMock
         .expect(incidentService.addAlert(EasyMock.eq(context), EasyMock.eq(CarbonMonoxideAlarm.NAME), EasyMock.<List<IncidentTrigger>>anyObject()))
         .andThrow(new RuntimeException("Cassandra timeout")).times(4)
         .andReturn(incidentAddress);
      EasyMock
         .expect(incidentService.addAlert(EasyMock.eq(context), EasyMock.eq(SmokeAlarm.NAME), EasyMock.<List<IncidentTrigger>>anyObject()))
         .andThrow(new RuntimeException("Cassandra timeout"))
         .andReturn(incidentAddress);
      incidentService.updateIncident(EasyMock.eq(context), EasyMock.<List<IncidentTrigger>>anyObject());
      EasyMock.expectLastCall().times(2);
      replay();

      trigger(co);
      fireRetry();
      fireRetry();
      fireRetry();
      assertEquals(4, failures(CarbonMonoxideAlarm.NAME));
      // CO's next retry is 30 s out; once 28 s have passed it is due in 2 s
      advanceIncidentRetryClock(AlarmIncidentRetry.MAX_DELAY_MS - 2000);
      Date coRetry = retryTime();
      assertEquals(dueTime(CarbonMonoxideAlarm.NAME), coRetry.getTime());

      trigger(smoke1);
      assertRetryPending(SmokeAlarm.NAME);
      assertEquals("another alarm's failure must not move the timer later", coRetry, retryTime());
      // SMOKE backs off on its own count, not CO's
      assertEquals(1, failures(SmokeAlarm.NAME));
      assertTrue("SMOKE's first retry should be about 5 s out", dueTime(SmokeAlarm.NAME) - System.currentTimeMillis() <= AlarmIncidentRetry.INITIAL_DELAY_MS);

      // the timer fires for CO, and SMOKE isn't due yet
      fireRetry();
      assertFalse(AlarmIncidentRetry.isPending(context, CarbonMonoxideAlarm.NAME));
      assertRetryPending(SmokeAlarm.NAME);
      assertEquals(1, failures(SmokeAlarm.NAME));
      assertEquals("the timer moves on to SMOKE's first retry", dueTime(SmokeAlarm.NAME), retryTime().getTime());

      fireRetry();
      assertNoRetryPending();
      verify();
   }

   @Test
   public void testRepeatedTriggersOfAWaitingAlarmDoNotDelayAnotherAlarmsRetry() {
      EasyMock
         .expect(incidentService.addAlert(EasyMock.eq(context), EasyMock.eq(CarbonMonoxideAlarm.NAME), EasyMock.<List<IncidentTrigger>>anyObject()))
         .andThrow(new RuntimeException("Cassandra timeout"))
         .andReturn(incidentAddress);
      // SMOKE fails its first attempt and the attempt each later trigger makes
      EasyMock
         .expect(incidentService.addAlert(EasyMock.eq(context), EasyMock.eq(SmokeAlarm.NAME), EasyMock.<List<IncidentTrigger>>anyObject()))
         .andThrow(new RuntimeException("Cassandra timeout")).times(3);
      expectUpdateIncident();
      replay();

      trigger(co);
      // 4 s pass, CO's retry is due in about 1 s
      advanceIncidentRetryClock(AlarmIncidentRetry.INITIAL_DELAY_MS - 1000);
      Date coRetry = retryTime();

      trigger(smoke1);
      assertEquals(coRetry, retryTime());
      trigger(smoke2);
      assertEquals("a failed attempt on a new trigger must not move the timer later", coRetry, retryTime());
      trigger(smoke3);
      assertEquals("a failed attempt on a new trigger must not move the timer later", coRetry, retryTime());
      assertEquals(3, failures(SmokeAlarm.NAME));

      // CO is retried when it is due, SMOKE waits for its own backoff
      fireRetry();
      assertFalse(AlarmIncidentRetry.isPending(context, CarbonMonoxideAlarm.NAME));
      assertRetryPending(SmokeAlarm.NAME);
      assertEquals(3, failures(SmokeAlarm.NAME));
      assertEquals(dueTime(SmokeAlarm.NAME), retryTime().getTime());
      verify();
   }

   @Test
   public void testRestartKeepsEachAlarmsBackoff() throws Exception {
      EasyMock
         .expect(incidentService.addAlert(EasyMock.eq(context), EasyMock.eq(CarbonMonoxideAlarm.NAME), EasyMock.<List<IncidentTrigger>>anyObject()))
         .andThrow(new RuntimeException("Cassandra timeout")).anyTimes();
      EasyMock
         .expect(incidentService.addAlert(EasyMock.eq(context), EasyMock.eq(SmokeAlarm.NAME), EasyMock.<List<IncidentTrigger>>anyObject()))
         .andThrow(new RuntimeException("Cassandra timeout")).anyTimes();
      replay();

      trigger(co);
      fireRetry();
      fireRetry();
      trigger(smoke1);
      assertEquals(3, failures(CarbonMonoxideAlarm.NAME));
      assertEquals(1, failures(SmokeAlarm.NAME));
      long coDue = dueTime(CarbonMonoxideAlarm.NAME);
      long smokeDue = dueTime(SmokeAlarm.NAME);
      assertTrue(smokeDue < coDue);

      // a new instance only has what was saved with the subsystem, and the timer was lost
      context.setVariable(AlarmIncidentRetry.TO_RETRY, null);
      PlatformAlarmSubsystem restarted = new PlatformAlarmSubsystem(incidentService, true);
      restarted.setDefinitionRegistry(ClasspathDefinitionRegistry.instance());
      restarted.onEvent(SubsystemLifecycleEvent.started(context.model().getAddress()), context);
      assertEquals(3, failures(CarbonMonoxideAlarm.NAME));
      assertEquals(1, failures(SmokeAlarm.NAME));
      assertEquals(coDue, dueTime(CarbonMonoxideAlarm.NAME));
      assertEquals("the timer is set for the earliest attempt due", smokeDue, retryTime().getTime());
      assertTimeoutSet(AlarmIncidentRetry.TO_RETRY);

      // only SMOKE is due
      restarted.onEvent(timeout(AlarmIncidentRetry.TO_RETRY), context);
      commit();
      assertEquals(2, failures(SmokeAlarm.NAME));
      assertEquals(3, failures(CarbonMonoxideAlarm.NAME));
      assertEquals(coDue, dueTime(CarbonMonoxideAlarm.NAME));

      // CO carries on backing off from its own count before the restart: 20 s, then 30 s
      advanceIncidentRetryClock(coDue - System.currentTimeMillis());
      restarted.onEvent(new ScheduledEvent(model.getAddress(), dueTime(CarbonMonoxideAlarm.NAME)), context);
      commit();
      assertEquals(4, failures(CarbonMonoxideAlarm.NAME));
      assertTrue("CO should back off to 30 s", dueTime(CarbonMonoxideAlarm.NAME) - System.currentTimeMillis() > AlarmIncidentRetry.getDelayMs(2));
      verify();
   }

   @Test
   public void testCompletedEarlierIncidentKeepsRetry() {
      EasyMock
         .expect(incidentService.addAlert(EasyMock.eq(context), EasyMock.eq(SmokeAlarm.NAME), EasyMock.<List<IncidentTrigger>>anyObject()))
         .andThrow(new RuntimeException("Cassandra timeout"))
         .andReturn(incidentAddress);
      expectUpdateIncident();
      replay();

      trigger(smoke1);
      assertRetryPending(SmokeAlarm.NAME);

      // an incident cancelled before this alarm went off completes while this one's is still missing
      subsystem.onEvent(new MessageReceivedEvent(completed(Address.platformService(UUID.randomUUID(), AlarmIncidentCapability.NAMESPACE))), context);
      commit();
      assertEquals(AlarmCapability.ALERTSTATE_ALERT, AlarmModel.getAlertState(SmokeAlarm.NAME, context.model()));
      assertRetryPending(SmokeAlarm.NAME);

      fireRetry();
      assertEquals(incidentAddress.getRepresentation(), context.model().getCurrentIncident());
      assertNoRetryPending();
      verify();
   }

   @Test
   public void testHistoryFailureAfterAlarmAddedDoesNotAddItAgain() {
      // addAlert sends the alarm to the alarm service, so it must only happen once
      expectAddAlert(SmokeAlarm.NAME, incidentAddress);
      incidentService.updateIncident(EasyMock.eq(context), EasyMock.<List<IncidentTrigger>>anyObject());
      EasyMock.expectLastCall().andThrow(new RuntimeException("read timed out"));
      Capture<List<IncidentTrigger>> later = expectUpdateIncident();
      replay();

      trigger(smoke1);
      assertEquals(incidentAddress.getRepresentation(), context.model().getCurrentIncident());
      assertAlerting(SmokeAlarm.NAME);
      assertNoRetryPending();

      // the alarm still counts as added, so a later trigger is recorded on the incident
      trigger(smoke2);
      assertEquals(1, later.getValue().size());
      assertEquals(smoke2.getAddress().getRepresentation(), later.getValue().get(0).getSource());
      verify();
   }

   @Test
   public void testRetryUsesTheIncidentIdOfTheFailedAttempt() {
      List<String> ids = new ArrayList<>();
      EasyMock
         .expect(incidentService.addAlert(EasyMock.eq(context), EasyMock.eq(SmokeAlarm.NAME), EasyMock.<List<IncidentTrigger>>anyObject()))
         .andAnswer(() -> {
            ids.add(reservedIncidentId());
            throw new RuntimeException("write timed out");
         })
         .andAnswer(() -> {
            ids.add(reservedIncidentId());
            return incidentAddress;
         });
      expectUpdateIncident();
      replay();

      trigger(smoke1);
      assertRetryPending(SmokeAlarm.NAME);
      fireRetry();

      assertEquals(2, ids.size());
      assertNotNull(ids.get(0));
      assertEquals("the retry must write the same incident as the failed attempt", ids.get(0), ids.get(1));
      assertNoRetryPending();
      assertNull("the next incident must get a new ID", reservedIncidentId());
      verify();
   }

   @Test
   public void testIncidentIdIsReleasedWhenTheFirstAttemptSucceeds() {
      List<String> ids = new ArrayList<>();
      EasyMock
         .expect(incidentService.addAlert(EasyMock.eq(context), EasyMock.eq(SmokeAlarm.NAME), EasyMock.<List<IncidentTrigger>>anyObject()))
         .andAnswer(() -> {
            ids.add(reservedIncidentId());
            return incidentAddress;
         });
      expectUpdateIncident();
      replay();

      trigger(smoke1);

      assertNotNull(ids.get(0));
      assertNull("the next incident must get a new ID", reservedIncidentId());
      verify();
   }

   @Test
   public void testDisarmStopsRetry() {
      expectAddAlertAndFail(SmokeAlarm.NAME);
      EasyMock
         .expect(incidentService.cancel(EasyMock.eq(context), EasyMock.anyObject(Address.class), EasyMock.eq(AlarmService.CancelAlertRequest.METHOD_APP)))
         .andReturn(null);
      replay();

      trigger(smoke1);
      assertRetryPending(SmokeAlarm.NAME);

      disarm();
      assertNoRetryPending();
      assertNull(reservedIncidentId());
      verify();
   }

   @Test
   public void testClearStopsRetry() {
      expectAddAlertAndFail(SmokeAlarm.NAME);
      EasyMock
         .expect(incidentService.cancel(EasyMock.eq(context), EasyMock.anyObject(Address.class), EasyMock.eq(AlarmService.CancelAlertRequest.METHOD_APP)))
         .andReturn(null);
      replay();

      trigger(smoke1);
      assertRetryPending(SmokeAlarm.NAME);
      Date staleRetry = retryTime();

      sendRequest(request(SafetySubsystemCapability.ClearRequest.instance()));
      assertNoRetryPending();

      // the old wake up still fires but doesn't create anything
      subsystem.onEvent(new ScheduledEvent(model.getAddress(), staleRetry.getTime()), context);
      verify();
   }

   @Test
   public void testRetryStopsWhenAlarmIsNoLongerAlerting() {
      expectAddAlertAndFail(SmokeAlarm.NAME);
      replay();

      trigger(smoke1);
      assertRetryPending(SmokeAlarm.NAME);

      // simulate the alarm leaving ALERT without a cancel reaching the subsystem
      AlarmModel.setAlertState(SmokeAlarm.NAME, context.model(), AlarmCapability.ALERTSTATE_CLEARING);
      fireRetry();
      assertNoRetryPending();
      verify();
   }

   @Test
   public void testDelayBacksOffToMaximum() {
      assertEquals(AlarmIncidentRetry.INITIAL_DELAY_MS, AlarmIncidentRetry.getDelayMs(0));
      assertEquals(2 * AlarmIncidentRetry.INITIAL_DELAY_MS, AlarmIncidentRetry.getDelayMs(1));
      assertEquals(AlarmIncidentRetry.MAX_DELAY_MS, AlarmIncidentRetry.getDelayMs(10));
      assertEquals(AlarmIncidentRetry.MAX_DELAY_MS, AlarmIncidentRetry.getDelayMs(Integer.MAX_VALUE));
   }

   private void expectAddAlertAndFail(String alarm) {
      EasyMock
         .expect(incidentService.addAlert(EasyMock.eq(context), EasyMock.eq(alarm), EasyMock.<List<IncidentTrigger>>anyObject()))
         .andThrow(new RuntimeException("Cassandra timeout"));
   }

   private PlatformMessage completed(Address incident) {
      return PlatformMessage
            .broadcast()
            .from(incident)
            .withPlaceId(context.getPlaceId())
            .withPayload(AlarmIncidentCapability.CompletedEvent.instance())
            .create();
   }

   private String reservedIncidentId() {
      return context.getVariable(AlarmIncidentService.VAR_NEW_INCIDENT_ID).as(String.class);
   }

   private void fireRetry() {
      subsystem.onEvent(timeout(AlarmIncidentRetry.TO_RETRY), context);
      commit();
   }

   private Date retryTime() {
      return context.getVariable(AlarmIncidentRetry.TO_RETRY).as(Date.class);
   }

   private int failures(String alarm) {
      return AlarmIncidentRetry.getPendingAlarms(context).get(alarm).getFailures();
   }

   private long dueTime(String alarm) {
      return AlarmIncidentRetry.getPendingAlarms(context).get(alarm).getDue();
   }

   private void assertRetryPending(String alarm) {
      assertTrue(AlarmIncidentRetry.isPending(context, alarm));
      assertTimeoutSet(AlarmIncidentRetry.TO_RETRY);
   }

   private void assertNoRetryPending() {
      assertFalse(AlarmIncidentRetry.hasPending(context));
      assertTimeoutCleared(AlarmIncidentRetry.TO_RETRY);
   }
}
