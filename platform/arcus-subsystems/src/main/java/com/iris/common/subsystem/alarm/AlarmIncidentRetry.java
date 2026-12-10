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

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.apache.commons.lang3.StringUtils;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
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
 * The alarms still waiting, how many triggers each had at its last attempt, and the time of the
 * next attempt are subsystem variables, so they survive later messages and are restored when the
 * subsystem starts again. Each attempt goes back through {@link AlarmIncidentService#addAlert},
 * which adds the alarm to the current incident if it can read one. When it can't, the new
 * incident gets the ID reserved in {@link AlarmIncidentService#VAR_NEW_INCIDENT_ID} (on the hub
 * path the hub's incident ID), so an attempt whose write landed even though the call failed is
 * written again under the same ID rather than duplicated.
 * <p>
 * Retrying stops when the alarm is cancelled or disarmed, or once the alarm is no longer alerting
 * (see {@link #retry}), but not because an incident completed: an incident cancelled earlier can
 * complete while a new alarm is still waiting for its own.
 */
final class AlarmIncidentRetry {

   static final String VAR_PENDING = "incidentRetryAlarms";
   static final String VAR_ATTEMPTS = "incidentRetryAttempts";
   static final String TO_RETRY = "incidentRetry";

   static final long INITIAL_DELAY_MS = TimeUnit.SECONDS.toMillis(5);
   static final long MAX_DELAY_MS = TimeUnit.SECONDS.toMillis(30);

   private AlarmIncidentRetry() {
   }

   static Set<String> getPending(SubsystemContext<AlarmSubsystemModel> context) {
      return getTriggerCounts(context).keySet();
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
      Integer attempted = getTriggerCounts(context).get(alarm);
      return attempted != null && getTriggerCount(context, alarm) > attempted;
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
    * Records that the incident for the given alarm could not be created and schedules
    * the next attempt. The stack trace is only logged for an alarm's first failure.
    */
   static void onFailed(SubsystemContext<AlarmSubsystemModel> context, String alarm, Exception cause) {
      boolean firstFailure = !isPending(context, alarm);
      Map<String, Integer> pending = new HashMap<>(getTriggerCounts(context));
      pending.put(alarm, getTriggerCount(context, alarm));
      context.setVariable(VAR_PENDING, pending);
      long delayMs = schedule(context);
      if(firstFailure) {
         context.logger().error(
               "Unable to create the incident for alarm [{}] at place [{}], will retry in [{}] ms",
               alarm, context.getPlaceId(), delayMs, cause
         );
      }
      else {
         context.logger().error(
               "Still unable to create the incident for alarm [{}] at place [{}], will retry in [{}] ms: {}",
               alarm, context.getPlaceId(), delayMs, String.valueOf(cause)
         );
      }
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
      context.setVariable(VAR_ATTEMPTS, null);
      context.setVariable(AlarmIncidentService.VAR_NEW_INCIDENT_ID, null);
      SubsystemUtils.clearTimeout(context, TO_RETRY);
   }

   static boolean isRetryTimeout(ScheduledEvent event, SubsystemContext<AlarmSubsystemModel> context) {
      return SubsystemUtils.isMatchingTimeout(event, context, TO_RETRY);
   }

   /**
    * Re-arms the retry timer when the subsystem is loaded, scheduling a new attempt if an alarm
    * is still waiting but the timer was lost.
    */
   static void restore(SubsystemContext<AlarmSubsystemModel> context) {
      if(!hasPending(context)) {
         clear(context);
         return;
      }
      if(!SubsystemUtils.restoreTimeout(context, TO_RETRY).isPresent()) {
         schedule(context);
      }
   }

   /**
    * Runs {@code createIncident} for every alarm still waiting for its incident.
    */
   static void retry(SubsystemContext<AlarmSubsystemModel> context, Consumer<String> createIncident) {
      Set<String> pending = getPending(context);
      if(pending.isEmpty()) {
         clear(context);
         return;
      }
      context.setVariable(VAR_ATTEMPTS, getAttempts(context) + 1);
      for(String alarm: ImmutableSet.copyOf(pending)) {
         retry(context, alarm, createIncident);
      }
   }

   /**
    * Runs {@code createIncident} for one alarm if it is still waiting for its incident and still
    * alerting. An alarm that has stopped alerting is dropped.
    */
   static void retry(SubsystemContext<AlarmSubsystemModel> context, String alarm, Consumer<String> createIncident) {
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
         onFailed(context, alarm, e);
      }
   }

   static long getDelayMs(int attempts) {
      long delay = INITIAL_DELAY_MS;
      for(int i = 0; i < attempts && delay < MAX_DELAY_MS; i++) {
         delay *= 2;
      }
      return Math.min(delay, MAX_DELAY_MS);
   }

   private static void remove(SubsystemContext<AlarmSubsystemModel> context, String alarm) {
      Map<String, Integer> pending = new HashMap<>(getTriggerCounts(context));
      pending.remove(alarm);
      if(pending.isEmpty()) {
         clear(context);
      }
      else {
         context.setVariable(VAR_PENDING, pending);
      }
   }

   private static long schedule(SubsystemContext<AlarmSubsystemModel> context) {
      long delayMs = getDelayMs(getAttempts(context));
      SubsystemUtils.setTimeout(delayMs, context, TO_RETRY);
      return delayMs;
   }

   private static Map<String, Integer> getTriggerCounts(SubsystemContext<AlarmSubsystemModel> context) {
      Map<String, Integer> pending = context.getVariable(VAR_PENDING).as(new TypeMarker<Map<String, Integer>>() {});
      return pending == null ? ImmutableMap.<String, Integer>of() : pending;
   }

   private static int getTriggerCount(SubsystemContext<AlarmSubsystemModel> context, String alarm) {
      List<Map<String, Object>> triggers = AlarmModel.getTriggers(alarm, context.model());
      return triggers == null ? 0 : triggers.size();
   }

   private static int getAttempts(SubsystemContext<AlarmSubsystemModel> context) {
      Integer attempts = context.getVariable(VAR_ATTEMPTS).as(Integer.class);
      return attempts == null ? 0 : attempts;
   }
}
