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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.apache.commons.lang3.StringUtils;

import com.google.common.collect.ImmutableMap;
import com.iris.common.subsystem.SubsystemContext;
import com.iris.common.subsystem.SubsystemUtils;
import com.iris.common.subsystem.alarm.incident.AlarmIncidentService;
import com.iris.messages.event.ScheduledEvent;
import com.iris.messages.model.serv.AlarmModel;
import com.iris.messages.model.subs.AlarmSubsystemModel;
import com.iris.util.IrisUUID;
import com.iris.util.TypeMarker;

/**
 * Tracks alarms that went off but whose incident could not be created, for example because of a
 * Cassandra timeout or a message bus error, and retries them until the incident exists or the
 * alarm is no longer alerting.
 * <p>
 * Each alarm still waiting has its own backoff: how many of its attempts have failed, how many
 * triggers it had at its last attempt, and when its next attempt is due. These are kept in a
 * subsystem variable, so they survive later messages and are restored when the subsystem starts
 * again. One timer serves every alarm and is set for the earliest attempt due. Recording a
 * failure only ever moves it earlier, so one alarm failing can't delay another alarm's attempt,
 * unless its time has already passed without it firing, in which case it is treated as lost and
 * replaced. When it fires, the alarms that are due are retried and it is set for the next one.
 * <p>
 * Each attempt goes back through {@link AlarmIncidentService#addAlert}, which adds the alarm to
 * the current incident if it can read one. When it can't, the new incident gets the ID reserved
 * in {@link AlarmIncidentService#VAR_NEW_INCIDENT_ID} (on the hub path the hub's incident ID),
 * so an attempt whose write landed even though the call failed is written again under the same
 * ID rather than duplicated.
 * <p>
 * Retrying stops when the alarm is cancelled or disarmed, or once the alarm is no longer alerting
 * (see {@link #retry}), but not because an incident completed: an incident cancelled earlier can
 * complete while a new alarm is still waiting for its own.
 */
final class AlarmIncidentRetry {

   static final String VAR_PENDING = "incidentRetryPending";
   static final String TO_RETRY = "incidentRetry";

   static final long INITIAL_DELAY_MS = TimeUnit.SECONDS.toMillis(5);
   static final long MAX_DELAY_MS = TimeUnit.SECONDS.toMillis(30);

   private AlarmIncidentRetry() {
   }

   static Set<String> getPending(SubsystemContext<AlarmSubsystemModel> context) {
      return getPendingAlarms(context).keySet();
   }

   static boolean isPending(SubsystemContext<AlarmSubsystemModel> context, String alarm) {
      return getPending(context).contains(alarm);
   }

   static boolean hasPending(SubsystemContext<AlarmSubsystemModel> context) {
      return !getPending(context).isEmpty();
   }

   /**
    * True if the alarm is waiting for its incident and has triggered again since the last attempt.
    */
   static boolean hasNewTriggers(SubsystemContext<AlarmSubsystemModel> context, String alarm) {
      PendingAlarm pending = getPendingAlarms(context).get(alarm);
      return pending != null && getTriggerCount(context, alarm) > pending.getTriggers();
   }

   /**
    * Reserves the ID a new incident will get, unless one is already reserved. Call before every
    * attempt to create the incident on the platform alarm path. The ID is kept while any alarm is
    * waiting for its incident, so every attempt for that incident uses it.
    */
   static void reserveIncidentId(SubsystemContext<AlarmSubsystemModel> context) {
      if(StringUtils.isEmpty(context.getVariable(AlarmIncidentService.VAR_NEW_INCIDENT_ID).as(String.class))) {
         context.setVariable(AlarmIncidentService.VAR_NEW_INCIDENT_ID, IrisUUID.timeUUID().toString());
      }
   }

   /**
    * Records that the incident for the given alarm could not be created and schedules its next
    * attempt, after a delay that grows with that alarm's failed attempts. The retry timer is moved
    * earlier if that attempt is due before it, never later. The stack trace is only logged for an
    * alarm's first failure.
    */
   static void onFailed(SubsystemContext<AlarmSubsystemModel> context, String alarm, Exception cause) {
      recordFailure(context, alarm, cause);
      scheduleEarliest(context);
   }

   /**
    * Records that the incident for the given alarm now exists. Once no alarm is waiting, the
    * reserved incident ID is released so the next incident gets a new one.
    */
   static void onSucceeded(SubsystemContext<AlarmSubsystemModel> context, String alarm) {
      if(isPending(context, alarm)) {
         context.logger().info("Created the incident for alarm [{}] at place [{}] after an earlier failure", alarm, context.getPlaceId());
         remove(context, alarm);
      }
      else if(!hasPending(context)) {
         context.setVariable(AlarmIncidentService.VAR_NEW_INCIDENT_ID, null);
      }
   }

   /**
    * Stops retrying and releases the reserved incident ID, used once the alarm has been
    * cancelled or no alarm is waiting any more.
    */
   static void clear(SubsystemContext<AlarmSubsystemModel> context) {
      context.setVariable(VAR_PENDING, null);
      context.setVariable(AlarmIncidentService.VAR_NEW_INCIDENT_ID, null);
      SubsystemUtils.clearTimeout(context, TO_RETRY);
   }

   static boolean isRetryTimeout(ScheduledEvent event, SubsystemContext<AlarmSubsystemModel> context) {
      return SubsystemUtils.isMatchingTimeout(event, context, TO_RETRY);
   }

   /**
    * Re-arms the retry timer when the subsystem is loaded. If the timer was lost, or an alarm's
    * attempt is due before it, it is set for the earliest attempt due.
    */
   static void restore(SubsystemContext<AlarmSubsystemModel> context) {
      if(!hasPending(context)) {
         clear(context);
         return;
      }
      SubsystemUtils.restoreTimeout(context, TO_RETRY);
      scheduleEarliest(context);
   }

   /**
    * Called when the retry timer fires. Runs {@code createIncident} for every alarm whose next
    * attempt is due, drops any alarm that has stopped alerting, then sets the timer for the
    * earliest attempt still to come.
    */
   static void retryDue(SubsystemContext<AlarmSubsystemModel> context, ScheduledEvent event, Consumer<String> createIncident) {
      Map<String, PendingAlarm> pending = getPendingAlarms(context);
      if(pending.isEmpty()) {
         clear(context);
         return;
      }
      long now = Math.max(System.currentTimeMillis(), event.getScheduledTimestamp());
      for(Map.Entry<String, PendingAlarm> entry: ImmutableMap.copyOf(pending).entrySet()) {
         String alarm = entry.getKey();
         if(isDue(entry.getValue(), now) || !AlarmModel.isAlertStateALERT(alarm, context.model())) {
            attempt(context, alarm, createIncident);
         }
      }
      scheduleEarliest(context);
   }

   /**
    * Runs {@code createIncident} for one alarm straight away, if it is still waiting for its
    * incident and still alerting. Used when the alarm triggers again. An alarm that has stopped
    * alerting is dropped.
    */
   static void retry(SubsystemContext<AlarmSubsystemModel> context, String alarm, Consumer<String> createIncident) {
      attempt(context, alarm, createIncident);
      scheduleEarliest(context);
   }

   /**
    * The delay before the next attempt for an alarm whose attempts have failed {@code failures}
    * times before the latest one: 5 seconds after the first failure, doubling up to 30 seconds.
    */
   static long getDelayMs(int failures) {
      long delay = INITIAL_DELAY_MS;
      for(int i = 0; i < failures && delay < MAX_DELAY_MS; i++) {
         delay *= 2;
      }
      return Math.min(delay, MAX_DELAY_MS);
   }

   static Map<String, PendingAlarm> getPendingAlarms(SubsystemContext<AlarmSubsystemModel> context) {
      Map<String, PendingAlarm> pending = context.getVariable(VAR_PENDING).as(new TypeMarker<Map<String, PendingAlarm>>() {});
      return pending == null ? ImmutableMap.<String, PendingAlarm>of() : pending;
   }

   private static void attempt(SubsystemContext<AlarmSubsystemModel> context, String alarm, Consumer<String> createIncident) {
      if(!isPending(context, alarm)) {
         return;
      }
      if(!AlarmModel.isAlertStateALERT(alarm, context.model())) {
         context.logger().info("Alarm [{}] at place [{}] is no longer alerting, no longer retrying its incident", alarm, context.getPlaceId());
         remove(context, alarm);
         return;
      }
      try {
         createIncident.accept(alarm);
         onSucceeded(context, alarm);
      }
      catch(Exception e) {
         recordFailure(context, alarm, e);
      }
   }

   private static void recordFailure(SubsystemContext<AlarmSubsystemModel> context, String alarm, Exception cause) {
      Map<String, PendingAlarm> pending = new HashMap<>(getPendingAlarms(context));
      PendingAlarm previous = pending.get(alarm);
      int failures = previous == null ? 1 : previous.getFailures() + 1;
      long delayMs = getDelayMs(failures - 1);
      pending.put(alarm, new PendingAlarm(getTriggerCount(context, alarm), failures, System.currentTimeMillis() + delayMs));
      context.setVariable(VAR_PENDING, pending);
      if(previous == null) {
         context.logger().error(
               "Unable to create the incident for alarm [{}] at place [{}], will retry in [{}] ms",
               alarm, context.getPlaceId(), delayMs, cause
         );
      }
      else {
         context.logger().error(
               "Still unable to create the incident for alarm [{}] at place [{}] after [{}] attempts, will retry in [{}] ms: {}",
               alarm, context.getPlaceId(), failures, delayMs, String.valueOf(cause)
         );
      }
   }

   private static void remove(SubsystemContext<AlarmSubsystemModel> context, String alarm) {
      Map<String, PendingAlarm> pending = new HashMap<>(getPendingAlarms(context));
      pending.remove(alarm);
      if(pending.isEmpty()) {
         clear(context);
      }
      else {
         context.setVariable(VAR_PENDING, pending);
      }
   }

   /**
    * Sets the retry timer for the earliest attempt due, unless it is already set for that time or
    * earlier. A timer that fires with nothing due just sets the next one.
    * <p>
    * A saved timer whose time has passed is treated as lost and is replaced too. Firing clears it,
    * so it is only still saved if its wake-up hasn't arrived, and no due time can be earlier than
    * a time already past, so without this the retries would stop until the subsystem restarts. If
    * the old wake-up does arrive later, the timer no longer matches it unless the two are close.
    */
   private static void scheduleEarliest(SubsystemContext<AlarmSubsystemModel> context) {
      Map<String, PendingAlarm> pending = getPendingAlarms(context);
      if(pending.isEmpty()) {
         return;
      }
      long earliest = Long.MAX_VALUE;
      for(PendingAlarm alarm: pending.values()) {
         earliest = Math.min(earliest, alarm.getDue());
      }
      Date timer = context.getVariable(TO_RETRY).as(Date.class);
      if(timer == null || earliest < timer.getTime() || isLost(timer, System.currentTimeMillis())) {
         SubsystemUtils.setTimeout(new Date(earliest), context, TO_RETRY);
      }
   }

   private static boolean isLost(Date timer, long now) {
      // allow the same jitter SubsystemUtils allows a timeout, so a wake-up that has only just
      // come due isn't replaced while it is on its way
      return timer.getTime() < now - SubsystemUtils.TIMEOUT_JITTER_MS;
   }

   private static boolean isDue(PendingAlarm pending, long now) {
      // allow the same jitter SubsystemUtils allows a timeout that fires slightly early
      return pending.getDue() - now < SubsystemUtils.TIMEOUT_JITTER_MS;
   }

   private static int getTriggerCount(SubsystemContext<AlarmSubsystemModel> context, String alarm) {
      List<Map<String, Object>> triggers = AlarmModel.getTriggers(alarm, context.model());
      return triggers == null ? 0 : triggers.size();
   }

   /**
    * What is saved for each alarm still waiting for its incident.
    */
   static final class PendingAlarm {
      /** How many triggers the alarm had at its last attempt. */
      private int triggers;
      /** How many attempts have failed, which sets the delay before the next one. */
      private int failures;
      /** When the next attempt is due, in milliseconds since the epoch. */
      private long due;

      PendingAlarm() {
         // for JSON
      }

      PendingAlarm(int triggers, int failures, long due) {
         this.triggers = triggers;
         this.failures = failures;
         this.due = due;
      }

      int getTriggers() {
         return triggers;
      }

      int getFailures() {
         return failures;
      }

      long getDue() {
         return due;
      }
   }
}
