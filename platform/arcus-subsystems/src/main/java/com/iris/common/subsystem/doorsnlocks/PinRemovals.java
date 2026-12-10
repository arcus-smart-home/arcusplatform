/*
 * Copyright 2026 Arcus Project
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
package com.iris.common.subsystem.doorsnlocks;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.apache.commons.lang3.StringUtils;

import com.codahale.metrics.Counter;
import com.google.common.base.Optional;
import com.google.common.collect.ImmutableMap;
import com.iris.capability.util.Addresses;
import com.iris.common.subsystem.SubsystemContext;
import com.iris.common.subsystem.SubsystemUtils;
import com.iris.messages.event.ScheduledEvent;
import com.iris.messages.model.Model;
import com.iris.messages.model.dev.DoorLockModel;
import com.iris.messages.model.subs.DoorsNLocksSubsystemModel;
import com.iris.messages.type.LockAuthorizationState;
import com.iris.metrics.IrisMetricSet;
import com.iris.metrics.IrisMetrics;
import com.iris.util.TypeMarker;

/**
 * Door codes that have to come off a lock because their person no longer has access to the place.
 * <p>
 * The person's entry in {@code authorizationByLock} stays PENDING until the lock confirms the code is
 * gone: a {@code doorlock:PersonDeauthorized} or {@code doorlock:AllPinsCleared} from the driver, or a
 * {@code doorlock:PinOperationFailed} saying the driver holds no slot for that person.  The request
 * is sent again on a backoff while there is no confirmation.  The entry goes to ERROR, with a WARN and
 * the {@code pinremoval.stuck} metric, after {@link #MAX_ATTEMPTS} unconfirmed attempts or when the
 * driver drops the slot after a failed clear (it can't be asked to clear that slot again).
 * SynchAuthorization, which clears every code on the lock and adds back the people who should be
 * there, is the way out of ERROR.
 * <p>
 * The records live in a subsystem variable, so they and the retry survive a restart.
 */
class PinRemovals {

   static final String VAR_REMOVALS = "pinRemovals";
   static final String VAR_RETRY = "pinRemovalRetry";

   /**
    * How long to wait for a confirmation after attempt n (1-based) before trying again.  Locks are
    * battery powered: a FLiRS lock answers within seconds, a sleepy one only when it next wakes up and
    * the hub hands it what was queued, so the waits run from minutes to a day.
    */
   static final long[] RETRY_DELAYS_MS = {
      TimeUnit.MINUTES.toMillis(5),
      TimeUnit.MINUTES.toMillis(15),
      TimeUnit.HOURS.toMillis(1),
      TimeUnit.HOURS.toMillis(4),
      TimeUnit.HOURS.toMillis(12),
      TimeUnit.HOURS.toMillis(24)
   };
   static final int MAX_ATTEMPTS = RETRY_DELAYS_MS.length;

   /** The least time between two requests for the same code when a lock reconnects or reports its codes. */
   static final long MIN_RESEND_GAP_MS = TimeUnit.MINUTES.toMillis(5);

   // a scheduled event may be delivered a little early
   private static final long DUE_SLACK_MS = 1000;

   private static final TypeMarker<Map<String, Removal>> TYPE_REMOVALS = TypeMarker.mapOf(Removal.class);

   private static final IrisMetricSet METRICS = IrisMetrics.metrics("subsystem.doorsnlocks");
   private static final Counter STARTED = METRICS.counter("pinremoval.started");
   private static final Counter RETRIED = METRICS.counter("pinremoval.retried");
   private static final Counter CONFIRMED = METRICS.counter("pinremoval.confirmed");
   private static final Counter STUCK = METRICS.counter("pinremoval.stuck");

   static class Removal {
      private String lock;
      private String person;
      private int attempts;
      // 0 once automatic retries have stopped
      private long nextAttempt;
      private long lastSent;
      private boolean slotLost;

      Removal() {
      }

      Removal(String lock, String person) {
         this.lock = lock;
         this.person = person;
      }

      String getLock() {
         return lock;
      }

      String getPerson() {
         return person;
      }

      int getAttempts() {
         return attempts;
      }

      long getNextAttempt() {
         return nextAttempt;
      }

      boolean isSlotLost() {
         return slotLost;
      }

      boolean isStuck() {
         return slotLost || nextAttempt == 0;
      }

      String entryState() {
         return isStuck() ? LockAuthorizationState.STATE_ERROR : LockAuthorizationState.STATE_PENDING;
      }
   }

   private PinRemovals() {
   }

   static boolean isPending(DoorsNLocksContextAdapter adapter, String lock, String person) {
      return load(adapter).containsKey(key(lock, person));
   }

   static Map<String, Removal> forLock(DoorsNLocksContextAdapter adapter, String lock) {
      Map<String, Removal> byPerson = new HashMap<>();
      for(Removal removal : load(adapter).values()) {
         if(lock.equals(removal.lock)) {
            byPerson.put(removal.person, removal);
         }
      }
      return byPerson;
   }

   /**
    * Starts taking a person's code off a lock, unless that is already under way.  The caller
    * decides that the code may be there.
    */
   static void start(DoorsNLocksContextAdapter adapter, Model lock, String person) {
      Map<String, Removal> removals = load(adapter);
      String lockAddress = lock.getAddress().getRepresentation();
      String key = key(lockAddress, person);
      if(removals.containsKey(key)) {
         return;
      }

      long now = System.currentTimeMillis();
      Removal removal = new Removal(lockAddress, person);
      removals.put(key, removal);
      send(adapter, lock, removal, now);
      removal.attempts = 1;
      removal.nextAttempt = now + RETRY_DELAYS_MS[0];
      save(adapter, removals);
      schedule(adapter, removals, false);
      setEntryState(adapter, lock, person, removal.entryState());
      STARTED.inc();
      adapter.logger().info("removing the door code of {} from lock {}", person, lockAddress);
   }

   /** The lock confirmed the code is gone. */
   static boolean confirm(DoorsNLocksContextAdapter adapter, Model lock, String person, String how) {
      Map<String, Removal> removals = load(adapter);
      Removal removal = removals.remove(key(lock.getAddress().getRepresentation(), person));
      if(removal == null) {
         return false;
      }

      save(adapter, removals);
      schedule(adapter, removals, false);
      finishEntry(adapter, lock, person);
      CONFIRMED.inc();
      adapter.logger().info("the door code of {} is off lock {} ({}) after {} attempt(s)", person, lock.getAddress().getRepresentation(), how, removal.attempts);
      return true;
   }

   /**
    * The driver reported a failed PIN operation for a person whose code is being removed.  Slot 0 or
    * none means the driver has no slot for them, so nothing of theirs is on the lock as far as it
    * knows.  A real slot means a write or clear failed, and every lock driver drops its record of the
    * slot when that happens, so asking it to deauthorize the person again can't reach the code.
    */
   static boolean failed(DoorsNLocksContextAdapter adapter, Model lock, String person, String slot) {
      Map<String, Removal> removals = load(adapter);
      Removal removal = removals.get(key(lock.getAddress().getRepresentation(), person));
      if(removal == null) {
         return false;
      }

      if(StringUtils.isBlank(slot) || "0".equals(slot.trim())) {
         return confirm(adapter, lock, person, "the driver holds no slot for them");
      }

      removal.slotLost = true;
      removal.nextAttempt = 0;
      save(adapter, removals);
      schedule(adapter, removals, false);
      setEntryState(adapter, lock, person, removal.entryState());
      STUCK.inc();
      adapter.logger().warn(
            "could not remove the door code of {} from lock {}: the lock reported a failure on slot {} and the driver no longer tracks that slot, so it can't be retried. "
            + "SynchAuthorization on the lock clears its codes and adds back the people who should be there",
            person, lock.getAddress().getRepresentation(), slot
      );
      return true;
   }

   /** The lock reported that it holds a code for someone whose code is being removed. */
   static boolean codeWritten(DoorsNLocksContextAdapter adapter, Model lock, String person) {
      Map<String, Removal> removals = load(adapter);
      Removal removal = removals.get(key(lock.getAddress().getRepresentation(), person));
      if(removal == null) {
         return false;
      }

      adapter.logger().info("lock {} reported a door code for {}, who no longer has access; removing it", lock.getAddress().getRepresentation(), person);
      send(adapter, lock, removal, System.currentTimeMillis());
      save(adapter, removals);
      return true;
   }

   /** Someone asked for the person to be authorized on the lock again, so the code should stay. */
   static void cancel(DoorsNLocksContextAdapter adapter, String lock, String person) {
      Map<String, Removal> removals = load(adapter);
      if(removals.remove(key(lock, person)) != null) {
         save(adapter, removals);
         schedule(adapter, removals, false);
         adapter.logger().info("no longer removing the door code of {} from lock {}: they are being authorized on it again", person, lock);
      }
   }

   static void allCleared(DoorsNLocksContextAdapter adapter, Model lock) {
      for(String person : forLock(adapter, lock.getAddress().getRepresentation()).keySet()) {
         confirm(adapter, lock, person, "all codes cleared");
      }
   }

   static void lockRemoved(DoorsNLocksContextAdapter adapter, String lock) {
      Map<String, Removal> removals = load(adapter);
      if(removals.values().removeIf((removal) -> lock.equals(removal.lock))) {
         save(adapter, removals);
         schedule(adapter, removals, false);
      }
   }

   /** Retries what is due, and gives up on what has had all its attempts. */
   static void onScheduledEvent(DoorsNLocksContextAdapter adapter, ScheduledEvent event) {
      Map<String, Removal> removals = load(adapter);
      if(removals.isEmpty()) {
         return;
      }

      long now = Math.max(System.currentTimeMillis(), event.getScheduledTimestamp());
      boolean changed = false;
      Iterator<Removal> it = removals.values().iterator();
      while(it.hasNext()) {
         Removal removal = it.next();
         if(removal.nextAttempt == 0 || removal.nextAttempt > now + DUE_SLACK_MS) {
            continue;
         }

         changed = true;
         Model lock = adapter.getModel(removal.lock);
         if(lock == null) {
            it.remove();
            continue;
         }

         if(removal.attempts < MAX_ATTEMPTS) {
            send(adapter, lock, removal, now);
            removal.attempts++;
            long wait = RETRY_DELAYS_MS[removal.attempts - 1];
            removal.nextAttempt = now + wait;
            RETRIED.inc();
            adapter.logger().info(
                  "lock {} has not confirmed the door code of {} is off; sent attempt {} of {}, next check in {} minutes",
                  removal.lock, removal.person, removal.attempts, MAX_ATTEMPTS, TimeUnit.MILLISECONDS.toMinutes(wait)
            );
         }
         else {
            removal.nextAttempt = 0;
            setEntryState(adapter, lock, removal.person, removal.entryState());
            STUCK.inc();
            adapter.logger().warn(
                  "lock {} still has not confirmed the door code of {} is off after {} attempts; retrying only when the lock reconnects or reports its codes. "
                  + "SynchAuthorization on the lock clears its codes and adds back the people who should be there",
                  removal.lock, removal.person, removal.attempts
            );
         }
      }

      if(changed) {
         save(adapter, removals);
      }
      schedule(adapter, removals, false);
   }

   /**
    * A lock reconnected or reported its codes, so it is listening now.  Ask again for any removal
    * whose person the driver still has in a slot, unless that was asked within the last few minutes.
    */
   static void reconcile(DoorsNLocksContextAdapter adapter, Model lock) {
      Map<String, Removal> removals = load(adapter);
      if(removals.isEmpty()) {
         return;
      }

      String lockAddress = lock.getAddress().getRepresentation();
      Set<String> inSlots = new HashSet<>(DoorLockModel.getSlots(lock, ImmutableMap.<String, String>of()).values());
      long now = System.currentTimeMillis();
      boolean changed = false;
      for(Removal removal : removals.values()) {
         if(!lockAddress.equals(removal.lock) || removal.slotLost || !inSlots.contains(Addresses.getId(removal.person))) {
            continue;
         }
         if(now - removal.lastSent < MIN_RESEND_GAP_MS) {
            continue;
         }
         send(adapter, lock, removal, now);
         changed = true;
      }
      if(changed) {
         save(adapter, removals);
      }
   }

   /**
    * Drops records for locks that are gone and puts the retry back on the clock, since scheduled
    * wake-ups are not kept across a restart.
    */
   static void onStarted(DoorsNLocksContextAdapter adapter) {
      Map<String, Removal> removals = load(adapter);
      if(removals.isEmpty()) {
         clearRetry(adapter.context());
         return;
      }

      boolean changed = removals.values().removeIf((removal) -> {
         Model lock = adapter.getModel(removal.lock);
         return lock == null || !DoorsNLocksPredicates.IS_DOORLOCK.apply(lock);
      });
      if(changed) {
         save(adapter, removals);
      }

      List<String> stuck = new ArrayList<>();
      for(Removal removal : removals.values()) {
         if(removal.isStuck()) {
            stuck.add(removal.person + " on " + removal.lock);
         }
      }
      if(!stuck.isEmpty()) {
         adapter.logger().warn("door codes still not confirmed removed, retried only when their lock reconnects or reports its codes: {}", stuck);
      }
      schedule(adapter, removals, true);
   }

   private static void send(DoorsNLocksContextAdapter adapter, Model lock, Removal removal, long now) {
      adapter.sendDeauthorize(Addresses.getId(removal.person), lock);
      removal.lastSent = now;
   }

   private static void schedule(DoorsNLocksContextAdapter adapter, Map<String, Removal> removals, boolean force) {
      SubsystemContext<DoorsNLocksSubsystemModel> context = adapter.context();
      long earliest = 0;
      for(Removal removal : removals.values()) {
         if(removal.nextAttempt > 0 && (earliest == 0 || removal.nextAttempt < earliest)) {
            earliest = removal.nextAttempt;
         }
      }

      if(earliest == 0) {
         clearRetry(context);
         return;
      }

      Optional<Date> current = SubsystemUtils.getTimeout(context, VAR_RETRY);
      if(!force && current.isPresent() && current.get().getTime() == earliest) {
         return;
      }
      SubsystemUtils.setTimeout(new Date(earliest), context, VAR_RETRY);
   }

   // only when set, so a place with nothing pending isn't written on every start
   private static void clearRetry(SubsystemContext<DoorsNLocksSubsystemModel> context) {
      if(SubsystemUtils.getTimeout(context, VAR_RETRY).isPresent()) {
         SubsystemUtils.clearTimeout(context, VAR_RETRY);
      }
   }

   private static void setEntryState(DoorsNLocksContextAdapter adapter, Model lock, String person, String state) {
      Set<LockAuthorizationState> auths = adapter.getLockAuthorizations(lock);
      LockAuthorizationState auth = null;
      for(LockAuthorizationState candidate : auths) {
         if(person.equals(candidate.getPerson())) {
            auth = candidate;
            break;
         }
      }
      if(auth == null) {
         auth = new LockAuthorizationState();
         auth.setPerson(person);
         auths.add(auth);
      }
      auth.setState(state);
      adapter.updateLockAuthorizations(lock, auths);
   }

   // the person keeps an entry only if they are back at the place
   private static void finishEntry(DoorsNLocksContextAdapter adapter, Model lock, String person) {
      if(adapter.getAllPeople().contains(person)) {
         setEntryState(adapter, lock, person, LockAuthorizationState.STATE_UNAUTHORIZED);
         return;
      }

      Set<LockAuthorizationState> auths = adapter.getLockAuthorizations(lock);
      if(auths.removeIf((auth) -> person.equals(auth.getPerson()))) {
         adapter.updateLockAuthorizations(lock, auths);
      }
   }

   private static String key(String lock, String person) {
      return lock + "|" + person;
   }

   private static Map<String, Removal> load(DoorsNLocksContextAdapter adapter) {
      Map<String, Removal> removals = adapter.context().getVariable(VAR_REMOVALS).as(TYPE_REMOVALS);
      return removals == null ? new HashMap<>() : new HashMap<>(removals);
   }

   private static void save(DoorsNLocksContextAdapter adapter, Map<String, Removal> removals) {
      adapter.context().setVariable(VAR_REMOVALS, removals.isEmpty() ? null : removals);
   }
}
