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

import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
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
import com.iris.messages.type.LockAuthorizationOperation;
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
 * the {@code pinremoval.stuck} metric, when the last wait runs out or when the driver drops the slot
 * after a failed clear (it can't be asked to clear that slot again).  SynchAuthorization, which clears
 * every code on the lock and adds back the people who should be there, is the way out of ERROR.
 * <p>
 * Only one PIN operation is sent to a lock at a time (see {@link DoorsNLocksContextAdapter.InFlight}):
 * a removal waits while any operation is in flight or the app's operations are queued, and the app's
 * operations queue behind any operation in flight, a removal included.
 * <p>
 * The records live in subsystem variables, so they and the retry survive a restart.  They are not aged
 * out: an ERROR record is the only trace that a removed person's code may still be on a lock.  There
 * is at most one per removed person and lock, and each goes when the lock confirms, when the lock is
 * removed, after SynchAuthorization, or when the person is authorized on the lock again.
 */
class PinRemovals {

   static final String VAR_REMOVALS = "pinRemovals";
   static final String VAR_RETRY = "pinRemovalRetry";
   static final String VAR_CLEAR_ALL = "pinClearAllPending";

   /**
    * How long to wait for a confirmation after attempt n (1-based) before trying again, so attempts go
    * out at 0, 5 min, 20 min, 1 h 20, 5 h 20 and 17 h 20, and the entry goes to ERROR at 41 h 20.
    * Locks are battery powered: a FLiRS lock answers within seconds, a sleepy one only when it next
    * wakes up and the hub hands it what was queued, so the waits run from minutes to a day.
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

   /** The least time between two requests for the same code outside the schedule above. */
   static final long MIN_RESEND_GAP_MS = TimeUnit.MINUTES.toMillis(5);
   /** The same, once a removal is in ERROR. */
   static final long STUCK_RESEND_GAP_MS = TimeUnit.HOURS.toMillis(24);
   /** How long a removal request counts as in flight if the lock doesn't answer it. */
   static final long ANSWER_WAIT_MS = TimeUnit.MINUTES.toMillis(2);

   // a request held back for another operation goes this long after that one is done
   private static final long DEFER_SLACK_MS = 5000;
   // a scheduled event may be delivered a little early
   private static final long DUE_SLACK_MS = 1000;

   // an authorization replacing the person's existing code, as after a pin change
   static final String REWRITE = "REWRITE";

   private static final TypeMarker<Map<String, Removal>> TYPE_REMOVALS = TypeMarker.mapOf(Removal.class);

   private static final IrisMetricSet METRICS = IrisMetrics.metrics("subsystem.doorsnlocks");
   private static final Counter STARTED = METRICS.counter("pinremoval.started");
   private static final Counter RETRIED = METRICS.counter("pinremoval.retried");
   private static final Counter CONFIRMED = METRICS.counter("pinremoval.confirmed");
   private static final Counter STUCK = METRICS.counter("pinremoval.stuck");

   /** What a lock's answer about a removed person means for the app's operation queue. */
   enum Outcome {
      /** No removal of theirs is pending on the lock. */
      NOT_PENDING,
      HANDLED,
      /** The answer ended the operation the queue was waiting on, so the next can go. */
      ADVANCE_QUEUE
   }

   /** The app's per-lock queue of operations, kept by {@link DoorsNLocksContextAdapter#getQueue}. */
   interface OperationQueue {
      /** Sends the lock's next waiting operation, if there is one and nothing is in flight. */
      void advance(DoorsNLocksContextAdapter adapter, Model lock);
   }

   static class Removal {
      private String lock;
      private String person;
      private int attempts;
      // 0 when no retry is scheduled
      private long nextAttempt;
      private long lastSent;
      private boolean stuck;
      private boolean slotLost;
      // the person's own operation that was in flight on the lock when they were removed, until it
      // is answered or the removal is sent: an answer for them before then is that operation's
      private String replacedOp;
      private boolean slotStateUnknown;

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
         return stuck || slotLost;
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
    *
    * @param replacedOp the person's own operation that was in flight on the lock, if any
    */
   static void start(DoorsNLocksContextAdapter adapter, Model lock, String person, String replacedOp) {
      Map<String, Removal> removals = load(adapter);
      String lockAddress = lock.getAddress().getRepresentation();
      String key = key(lockAddress, person);
      if(removals.containsKey(key)) {
         return;
      }

      long now = DoorsNLocksContextAdapter.now();
      Removal removal = new Removal(lockAddress, person);
      removal.replacedOp = replacedOp;
      removals.put(key, removal);
      boolean sent = trySend(adapter, lock, removal, now);
      if(!sent) {
         defer(adapter, lock, removal, now);
      }
      save(adapter, removals);
      schedule(adapter, removals, false, now);
      setEntryState(adapter, lock, person, removal.entryState());
      STARTED.inc();
      adapter.logger().info("removing the door code of {} from lock {}{}", person, lockAddress, sent ? "" : " once the operation in flight on it is done");
   }

   /** The lock reported the person's slot empty. */
   static Outcome lockConfirmed(DoorsNLocksContextAdapter adapter, Model lock, String person, boolean removalAnswered) {
      Removal removal = load(adapter).get(key(lock.getAddress().getRepresentation(), person));
      if(removal == null) {
         return Outcome.NOT_PENDING;
      }

      Outcome outcome = outcome(removal, removalAnswered);
      confirm(adapter, lock, person, "the lock reported the slot empty");
      return outcome;
   }

   /**
    * The driver reported a failed PIN operation for a person whose code is being removed.
    * <ul>
    * <li>Slot 0 or none: the driver has no slot for them, so nothing of theirs is on the lock as far
    * as it knows, unless a ClearAllPins it was asked for is unconfirmed (it empties its slot map
    * before the lock answers).  Only when it answers a removal request in flight on the lock: any
    * other such answer leaves the removal pending.</li>
    * <li>A real slot before any removal was sent, while their own authorization of a new code is
    * the latest thing sent for them: that code was never written.</li>
    * <li>Any other real slot: a clear failed, and every lock driver drops its record of the slot when
    * that happens, so asking it to deauthorize the person again can't reach the code.</li>
    * </ul>
    */
   static Outcome failed(DoorsNLocksContextAdapter adapter, Model lock, String person, String slot, boolean removalAnswered) {
      Map<String, Removal> removals = load(adapter);
      Removal removal = removals.get(key(lock.getAddress().getRepresentation(), person));
      if(removal == null) {
         return Outcome.NOT_PENDING;
      }

      Outcome outcome = outcome(removal, removalAnswered);
      String replaced = removal.replacedOp;
      removal.replacedOp = null;

      if(StringUtils.isBlank(slot) || "0".equals(slot.trim())) {
         if(isClearAllPending(adapter, lock)) {
            save(adapter, removals);
            adapter.logger().info(
                  "the driver of lock {} holds no slot for {}, but a ClearAllPins it was asked for is unconfirmed and emptied its slots first, so the removal stays pending",
                  lock.getAddress().getRepresentation(), person
            );
            return outcome;
         }
         if(removal.slotStateUnknown) {
            slotLost(adapter, removals, removal, lock,
                  "the lock answered the request with \"slot state not available\" and the driver dropped the slot, so the code can't be confirmed gone");
            return outcome;
         }
         if(!removalAnswered) {
            save(adapter, removals);
            adapter.logger().info(
                  "the driver of lock {} holds no slot for {}, but no removal request was waiting for an answer on it, so the removal stays pending",
                  lock.getAddress().getRepresentation(), person
            );
            return outcome;
         }
         confirm(adapter, lock, person, "the driver holds no slot for them");
         return outcome;
      }

      // before the removal is sent, a failure for them is their own operation's
      if(LockAuthorizationOperation.OPERATION_AUTHORIZE.equals(replaced)) {
         confirm(adapter, lock, person, "the authorization under way when they were removed failed, so its code was never written");
         return outcome;
      }

      slotLost(adapter, removals, removal, lock, "the lock reported a failure on slot " + slot + " and the driver no longer tracks that slot");
      return outcome;
   }

   private static void slotLost(DoorsNLocksContextAdapter adapter, Map<String, Removal> removals, Removal removal, Model lock, String why) {
      removal.slotLost = true;
      removal.nextAttempt = 0;
      save(adapter, removals);
      schedule(adapter, removals, false, DoorsNLocksContextAdapter.now());
      setEntryState(adapter, lock, removal.person, removal.entryState());
      STUCK.inc();
      adapter.logger().warn(
            "could not remove the door code of {} from lock {}: {}, so it can't be retried. "
            + "SynchAuthorization on the lock clears its codes and adds back the people who should be there",
            removal.person, lock.getAddress().getRepresentation(), why
      );
   }

   /**
    * The lock answered "slot state not available" (a Z-Wave 0xFE status), which the subsystem has
    * always ignored, and the driver dropped the slot.  The removal stays pending.  If the status
    * answered the person's own authorization of a new code (a Schlage duplicate PIN), that code was
    * never written, and the driver's "no slot" answer to the next request confirms the removal.
    * Otherwise it answered the removal, or a rewrite of an existing code, and what it means differs by
    * lock, so that "no slot" answer sends the entry to ERROR instead.
    */
   static Outcome slotStateUnknown(DoorsNLocksContextAdapter adapter, Model lock, String person, boolean removalAnswered) {
      Map<String, Removal> removals = load(adapter);
      Removal removal = removals.get(key(lock.getAddress().getRepresentation(), person));
      if(removal == null) {
         return Outcome.NOT_PENDING;
      }

      Outcome outcome = outcome(removal, removalAnswered);
      if(!LockAuthorizationOperation.OPERATION_AUTHORIZE.equals(removal.replacedOp)) {
         removal.slotStateUnknown = true;
      }
      removal.replacedOp = null;
      save(adapter, removals);
      adapter.logger().info("lock {} reported the slot state of {} as not available; the removal stays pending", lock.getAddress().getRepresentation(), person);
      return outcome;
   }

   /**
    * The lock reported that it holds a code for someone whose code is being removed.  It is asked
    * again, but not within {@link #MIN_RESEND_GAP_MS} of the last request: a report that soon was
    * most likely sent before the lock got that request.
    */
   static Outcome codeWritten(DoorsNLocksContextAdapter adapter, Model lock, String person, boolean removalAnswered) {
      Map<String, Removal> removals = load(adapter);
      Removal removal = removals.get(key(lock.getAddress().getRepresentation(), person));
      if(removal == null) {
         return Outcome.NOT_PENDING;
      }

      Outcome outcome = outcome(removal, removalAnswered);
      removal.replacedOp = null;
      long now = DoorsNLocksContextAdapter.now();
      if(now - removal.lastSent < resendGap(removal)) {
         adapter.logger().debug("lock {} reported a door code for {}; the last request to remove it is recent", lock.getAddress().getRepresentation(), person);
      }
      else if(trySend(adapter, lock, removal, now)) {
         adapter.logger().info("lock {} reported a door code for {}, who no longer has access; removing it", lock.getAddress().getRepresentation(), person);
      }
      else if(!removal.isStuck()) {
         defer(adapter, lock, removal, now);
      }
      save(adapter, removals);
      schedule(adapter, removals, false, now);
      return outcome;
   }

   /**
    * The app asked to deauthorize a person whose old code is still being removed, whether or not they
    * are back at the place: send the
    * request again now, at most every {@link #MIN_RESEND_GAP_MS}.  Not when the driver has dropped the
    * slot: it would answer "no slot", which proves nothing then.  Returns whether a request went out or
    * is scheduled.
    */
   static boolean retryNow(DoorsNLocksContextAdapter adapter, Model lock, String person) {
      Map<String, Removal> removals = load(adapter);
      Removal removal = removals.get(key(lock.getAddress().getRepresentation(), person));
      if(removal == null) {
         return false;
      }
      if(removal.slotLost) {
         adapter.logger().info("the removal of the door code of {} from lock {} can't be retried: the driver dropped the slot; SynchAuthorization clears the lock's codes", person, lock.getAddress().getRepresentation());
         return false;
      }
      long now = DoorsNLocksContextAdapter.now();
      if(now - removal.lastSent < MIN_RESEND_GAP_MS) {
         return false;
      }
      boolean sent = trySend(adapter, lock, removal, now);
      if(!sent && !removal.isStuck()) {
         defer(adapter, lock, removal, now);
      }
      save(adapter, removals);
      schedule(adapter, removals, false, now);
      adapter.logger().info("asked again to remove the door code of {} from lock {}", person, lock.getAddress().getRepresentation());
      return sent || !removal.isStuck();
   }

   /** Someone asked for the person to be authorized on the lock again, so the code should stay. */
   static void cancel(DoorsNLocksContextAdapter adapter, String lock, String person) {
      Map<String, Removal> removals = load(adapter);
      if(removals.remove(key(lock, person)) != null) {
         save(adapter, removals);
         schedule(adapter, removals, false, DoorsNLocksContextAdapter.now());
         adapter.logger().info("no longer removing the door code of {} from lock {}: they are being authorized on it again", person, lock);
      }
   }

   /** SynchAuthorization asked the lock to clear all its codes. */
   static void clearAllRequested(DoorsNLocksContextAdapter adapter, Model lock) {
      Set<String> locks = loadClearAll(adapter);
      if(locks.add(lock.getAddress().getRepresentation())) {
         saveClearAll(adapter, locks);
      }
   }

   static void allCleared(DoorsNLocksContextAdapter adapter, Model lock) {
      String lockAddress = lock.getAddress().getRepresentation();
      for(String person : forLock(adapter, lockAddress).keySet()) {
         confirm(adapter, lock, person, "all codes cleared");
      }
      Set<String> locks = loadClearAll(adapter);
      if(locks.remove(lockAddress)) {
         saveClearAll(adapter, locks);
      }
      DoorsNLocksContextAdapter.InFlight inFlight = adapter.getAllInFlight().get(lockAddress);
      if(inFlight != null && inFlight.isRemoval()) {
         adapter.clearInFlight(lockAddress);
      }
   }

   static void lockRemoved(DoorsNLocksContextAdapter adapter, String lock) {
      adapter.clearInFlight(lock);
      Set<String> locks = loadClearAll(adapter);
      if(locks.remove(lock)) {
         saveClearAll(adapter, locks);
      }
      Map<String, Removal> removals = load(adapter);
      if(removals.values().removeIf((removal) -> lock.equals(removal.lock))) {
         save(adapter, removals);
      }
      schedule(adapter, removals, false, DoorsNLocksContextAdapter.now());
   }

   /**
    * Sends what is due on locks with nothing else in flight, holds back what isn't, and gives up on
    * removals whose last wait has run out.  First lets go of an app queue left waiting behind an
    * operation that was never answered.
    */
   static void onScheduledEvent(DoorsNLocksContextAdapter adapter, OperationQueue queue, ScheduledEvent event) {
      long now = Math.max(DoorsNLocksContextAdapter.now(), event.getScheduledTimestamp());
      Map<String, Removal> removals = load(adapter);
      boolean changed = false;

      for(Model lock : adapter.getLocks()) {
         if(hasWaiting(adapter, lock) && adapter.getInFlight(lock, now) == null) {
            // the operation the queue waited on is over, including one a removal replaced
            for(Removal removal : removals.values()) {
               if(lock.getAddress().getRepresentation().equals(removal.lock) && removal.replacedOp != null) {
                  removal.replacedOp = null;
                  changed = true;
               }
            }
            queue.advance(adapter, lock);
         }
      }
      adapter.pruneInFlight(now);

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

         if(removal.attempts >= MAX_ATTEMPTS) {
            removal.stuck = true;
            removal.nextAttempt = 0;
            setEntryState(adapter, lock, removal.person, removal.entryState());
            STUCK.inc();
            adapter.logger().warn(
                  "lock {} still has not confirmed the door code of {} is off after {} attempts; retrying only when the lock reconnects or its driver's slots change. "
                  + "SynchAuthorization on the lock clears its codes and adds back the people who should be there",
                  removal.lock, removal.person, removal.attempts
            );
            continue;
         }

         boolean retry = removal.attempts > 0;
         if(trySend(adapter, lock, removal, now)) {
            if(retry) {
               RETRIED.inc();
               adapter.logger().info(
                     "lock {} has not confirmed the door code of {} is off; sent attempt {} of {}, next check in {} minutes",
                     removal.lock, removal.person, removal.attempts, MAX_ATTEMPTS, TimeUnit.MILLISECONDS.toMinutes(removal.nextAttempt - now)
               );
            }
         }
         else {
            defer(adapter, lock, removal, now);
         }
      }

      if(changed) {
         save(adapter, removals);
      }
      schedule(adapter, removals, false, now);
   }

   /**
    * The lock reconnected or its driver's slots changed, so it is listening now.  Asks again for a
    * removal whose person the driver still has in a slot, one at a time, and not within
    * {@link #MIN_RESEND_GAP_MS} of the last request (a day once the removal is in ERROR).
    */
   static void reconcile(DoorsNLocksContextAdapter adapter, Model lock) {
      Map<String, Removal> removals = load(adapter);
      if(removals.isEmpty()) {
         return;
      }

      String lockAddress = lock.getAddress().getRepresentation();
      Set<String> inSlots = new HashSet<>(DoorLockModel.getSlots(lock, ImmutableMap.<String, String>of()).values());
      long now = DoorsNLocksContextAdapter.now();
      for(Removal removal : removals.values()) {
         if(!lockAddress.equals(removal.lock) || !inSlots.contains(Addresses.getId(removal.person))) {
            continue;
         }
         if(now - removal.lastSent < resendGap(removal)) {
            continue;
         }
         if(trySend(adapter, lock, removal, now)) {
            save(adapter, removals);
            schedule(adapter, removals, false, now);
         }
         // either way nothing more can go to this lock now
         return;
      }
   }

   /**
    * Drops records for locks that are gone and puts the retry, and the end of each operation still
    * in flight, back on the clock, since scheduled wake-ups are not kept across a restart.
    */
   static void onStarted(DoorsNLocksContextAdapter adapter) {
      Set<String> clearAll = loadClearAll(adapter);
      if(clearAll.removeIf((lock) -> !isLock(adapter, lock))) {
         saveClearAll(adapter, clearAll);
      }
      for(String lock : adapter.getAllInFlight().keySet()) {
         if(!isLock(adapter, lock)) {
            adapter.clearInFlight(lock);
         }
      }

      Map<String, Removal> removals = load(adapter);
      if(removals.values().removeIf((removal) -> !isLock(adapter, removal.lock))) {
         save(adapter, removals);
      }
      if(!removals.isEmpty()) {
         long stuck = removals.values().stream().filter(Removal::isStuck).count();
         // each was logged at WARN when it got stuck
         adapter.logger().debug("{} door code removal(s) pending, {} of them in ERROR", removals.size(), stuck);
      }
      // also for operations in flight before the restart, whose timeouts were lost with it
      schedule(adapter, removals, true, DoorsNLocksContextAdapter.now());
   }

   private static boolean isLock(DoorsNLocksContextAdapter adapter, String address) {
      Model lock = adapter.getModel(address);
      return lock != null && DoorsNLocksPredicates.IS_DOORLOCK.apply(lock);
   }

   private static Outcome outcome(Removal removal, boolean removalAnswered) {
      return removalAnswered || removal.replacedOp != null ? Outcome.ADVANCE_QUEUE : Outcome.HANDLED;
   }

   private static long resendGap(Removal removal) {
      return removal.isStuck() ? STUCK_RESEND_GAP_MS : MIN_RESEND_GAP_MS;
   }

   /** When the lock will be free for a removal request: 0 if it is now. */
   private static long busyUntil(DoorsNLocksContextAdapter adapter, Model lock, long now) {
      DoorsNLocksContextAdapter.InFlight inFlight = adapter.getInFlight(lock, now);
      if(inFlight != null) {
         return inFlight.getUntil();
      }
      // the app's queued operations go first
      return hasWaiting(adapter, lock) ? now : 0;
   }

   private static boolean hasWaiting(DoorsNLocksContextAdapter adapter, Model lock) {
      return !adapter.getQueue(lock).isEmpty();
   }

   /** Sends the request if nothing else is in flight on the lock or queued for it, and counts it. */
   private static boolean trySend(DoorsNLocksContextAdapter adapter, Model lock, Removal removal, long now) {
      if(busyUntil(adapter, lock, now) != 0) {
         return false;
      }
      adapter.sendDeauthorize(Addresses.getId(removal.person), lock, now + ANSWER_WAIT_MS);
      // from now on an answer for them can be the removal's
      removal.replacedOp = null;
      removal.lastSent = now;
      removal.attempts++;
      if(!removal.isStuck()) {
         removal.nextAttempt = now + RETRY_DELAYS_MS[Math.min(removal.attempts, MAX_ATTEMPTS) - 1];
      }
      return true;
   }

   private static void defer(DoorsNLocksContextAdapter adapter, Model lock, Removal removal, long now) {
      removal.nextAttempt = Math.max(busyUntil(adapter, lock, now), now) + DEFER_SLACK_MS;
   }

   private static boolean confirm(DoorsNLocksContextAdapter adapter, Model lock, String person, String how) {
      Map<String, Removal> removals = load(adapter);
      Removal removal = removals.remove(key(lock.getAddress().getRepresentation(), person));
      if(removal == null) {
         return false;
      }

      save(adapter, removals);
      schedule(adapter, removals, false, DoorsNLocksContextAdapter.now());
      finishEntry(adapter, lock, person);
      adapter.emitDeauthorized(person, lock);
      CONFIRMED.inc();
      adapter.logger().info("the door code of {} is off lock {} ({}) after {} attempt(s)", person, lock.getAddress().getRepresentation(), how, removal.attempts);
      return true;
   }

   private static boolean isClearAllPending(DoorsNLocksContextAdapter adapter, Model lock) {
      return loadClearAll(adapter).contains(lock.getAddress().getRepresentation());
   }

   private static void schedule(DoorsNLocksContextAdapter adapter, Map<String, Removal> removals, boolean force, long now) {
      SubsystemContext<DoorsNLocksSubsystemModel> context = adapter.context();
      long earliest = 0;
      for(Removal removal : removals.values()) {
         earliest = earliest(earliest, removal.nextAttempt);
      }
      // when an operation stops counting as in flight, anything queued behind it can go: an app
      // operation's own timeout does that too, but that wake-up doesn't survive a restart
      for(DoorsNLocksContextAdapter.InFlight inFlight : adapter.getAllInFlight().values()) {
         if(inFlight.getUntil() > now) {
            earliest = earliest(earliest, inFlight.getUntil());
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

   private static long earliest(long earliest, long time) {
      return time > 0 && (earliest == 0 || time < earliest) ? time : earliest;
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

   private static Set<String> loadClearAll(DoorsNLocksContextAdapter adapter) {
      Set<String> locks = adapter.context().getVariable(VAR_CLEAR_ALL).as(SubsystemUtils.TYPE_STRING_SET);
      return locks == null ? new HashSet<>() : new HashSet<>(locks);
   }

   private static void saveClearAll(DoorsNLocksContextAdapter adapter, Set<String> locks) {
      adapter.context().setVariable(VAR_CLEAR_ALL, locks.isEmpty() ? null : locks);
   }
}
