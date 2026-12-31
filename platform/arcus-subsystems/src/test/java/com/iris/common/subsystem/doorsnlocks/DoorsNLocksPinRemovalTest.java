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

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.iris.annotation.Version;
import com.iris.capability.util.Addresses;
import com.iris.common.subsystem.SubsystemContext;
import com.iris.common.subsystem.annotation.Subsystem;
import com.iris.common.subsystem.event.SubsystemLifecycleEvent;
import com.iris.messages.MessageBody;
import com.iris.messages.address.Address;
import com.iris.messages.capability.AccountCapability;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.DoorLockCapability;
import com.iris.messages.capability.DoorsNLocksSubsystemCapability;
import com.iris.messages.capability.PersonCapability;
import com.iris.messages.event.AddressableEvent;
import com.iris.messages.event.MessageReceivedEvent;
import com.iris.messages.event.ScheduledEvent;
import com.iris.messages.model.subs.DoorsNLocksSubsystemModel;
import com.iris.messages.type.LockAuthorizationOperation;
import com.iris.messages.type.LockAuthorizationState;

/**
 * A removed person's door code has to come off every lock, and stay tracked until the lock says it
 * has, without getting in the way of other PIN operations on the lock.
 */
public class DoorsNLocksPinRemovalTest extends DoorsNLocksSubsystemTestCase {

   private static final long SECOND = TimeUnit.SECONDS.toMillis(1);
   private static final long MINUTE = TimeUnit.MINUTES.toMillis(1);

   private final MutableClock clock = new MutableClock(System.currentTimeMillis());
   private final Map<String, Map<String,Object>> people = new HashMap<>();
   private long t0;
   private String lockAddr;

   @Before
   public void useTestClock() {
      t0 = clock.millis();
      DoorsNLocksContextAdapter.clock = clock;
   }

   @After
   public void restoreClock() {
      DoorsNLocksContextAdapter.clock = Clock.systemUTC();
   }

   @Test
   public void testRemovalStaysPendingUntilTheLockConfirms() {
      String person = addPerson();
      addLock(person);
      start();
      assertState(person, LockAuthorizationState.STATE_AUTHORIZED);

      removeModel(person);

      assertState(person, LockAuthorizationState.STATE_PENDING);
      assertDeauthorizeRequests(person);
      assertTimeoutSet(PinRemovals.VAR_RETRY);
      assertTrue(isPending(person));
   }

   @Test
   public void testRetriesFollowTheScheduleThenTheEntryIsFlagged() {
      String person = addPerson();
      addLock(person);
      start();
      removeModel(person);
      assertEquals(1, deauthorizeCount(person));

      // after the first request at 0
      long[] sends = { 5 * MINUTE, 20 * MINUTE, 80 * MINUTE, 320 * MINUTE, 1040 * MINUTE };
      for(int i = 0; i < sends.length; i++) {
         runUntil(t0 + sends[i] - SECOND);
         assertEquals("before attempt " + (i + 2), i + 1, deauthorizeCount(person));
         runUntil(t0 + sends[i]);
         assertEquals("attempt " + (i + 2), i + 2, deauthorizeCount(person));
         assertState(person, LockAuthorizationState.STATE_PENDING);
      }

      runUntil(t0 + 2480 * MINUTE - SECOND);
      assertState(person, LockAuthorizationState.STATE_PENDING);
      runUntil(t0 + 2480 * MINUTE);
      assertState(person, LockAuthorizationState.STATE_ERROR);
      assertTimeoutCleared(PinRemovals.VAR_RETRY);

      runUntil(t0 + TimeUnit.DAYS.toMillis(10));
      assertEquals(PinRemovals.MAX_ATTEMPTS, deauthorizeCount(person));

      // still tracked, so a late confirmation clears it
      lockSends(personDeauthorized(person));
      assertNull(getAuthorization(person));
   }

   @Test
   public void testConfirmationClearsTheRemoval() {
      String person = addPerson();
      addLock(person);
      start();
      removeModel(person);
      assertState(person, LockAuthorizationState.STATE_PENDING);

      lockSends(personDeauthorized(person));

      assertNull(getAuthorization(person));
      assertFalse(isPending(person));
      assertTimeoutCleared(PinRemovals.VAR_RETRY);
      assertDeauthorizedBroadcast(person);

      clearRequests();
      runUntil(t0 + TimeUnit.DAYS.toMillis(3));
      assertNoRequests();
   }

   @Test
   public void testTheRetrySurvivesARestart() {
      String person = addPerson();
      String other = addPerson();
      addLock(person, other);
      start();
      removeModel(person);
      clearRequests();

      restart();

      assertState(person, LockAuthorizationState.STATE_PENDING);
      assertState(other, LockAuthorizationState.STATE_AUTHORIZED);
      // the wake-ups from before the restart are gone, so this one was scheduled by the start
      assertTimeoutSet(PinRemovals.VAR_RETRY);
      assertNoRequests();

      runUntil(t0 + 5 * MINUTE);
      assertDeauthorizeRequests(person);
   }

   @Test
   public void testALockGoneAtRestartDropsItsRemoval() {
      String person = addPerson();
      addLock(person);
      start();
      removeModel(person);

      // removed while this place's subsystems were not loaded
      subsystem = new NotLoaded();
      removeModel(lockAddr);
      restart();

      assertFalse(isPending(person));
      assertTimeoutCleared(PinRemovals.VAR_RETRY);
      assertTrue(context.getVariable(PinRemovals.VAR_REMOVALS).isNull());
      assertTrue(context.getVariable(DoorsNLocksContextAdapter.VAR_IN_FLIGHT).isNull());
   }

   @Test
   public void testAFailedClearIsFlaggedNotRetried() {
      String person = addPerson();
      addLock(person);
      start();
      removeModel(person);
      clearRequests();

      lockSends(pinOperationFailed(person, "1", "received failure code 1"));

      assertState(person, LockAuthorizationState.STATE_ERROR);
      assertTimeoutCleared(PinRemovals.VAR_RETRY);
      runUntil(t0 + TimeUnit.DAYS.toMillis(3));
      assertNoRequests();
   }

   @Test
   public void testNoSlotOnTheLockCompletesTheRemoval() {
      String person = addPerson();
      addLock(person);
      start();
      removeModel(person);

      lockSends(pinOperationFailed(person, "0", "No slot assigned to ${personId}"));

      assertNull(getAuthorization(person));
      assertFalse(isPending(person));
      // so history records it
      assertDeauthorizedBroadcast(person);
   }

   @Test
   public void testNoSlotWithNoRemovalRequestInFlightLeavesTheRemovalPending() {
      String person = addPerson();
      addLock(person);
      start();
      removeModel(person);
      // the removal request goes unanswered, and its time runs out
      runUntil(t0 + 3 * MINUTE);
      assertEquals(1, deauthorizeCount(person));

      // not the answer to a request of ours, e.g. a late answer to an older operation
      lockSends(pinOperationFailed(person, "0", "No slot assigned to ${personId}"));

      assertState(person, LockAuthorizationState.STATE_PENDING);
      assertTrue(isPending(person));

      // the same answer to the next request confirms it
      runUntil(t0 + 5 * MINUTE);
      assertEquals(2, deauthorizeCount(person));
      lockSends(pinOperationFailed(person, "0", "No slot assigned to ${personId}"));
      assertNull(getAuthorization(person));
      assertFalse(isPending(person));
   }

   @Test
   public void testSlotStateNotAvailableOnTheRemovalEndsInError() {
      String person = addPerson();
      addLock(person);
      start();
      removeModel(person);

      lockSends(pinOperationFailed(person, "1", "slot state not available"));

      assertState(person, LockAuthorizationState.STATE_PENDING);
      assertTimeoutSet(PinRemovals.VAR_RETRY);
      runUntil(t0 + 5 * MINUTE);
      assertEquals(2, deauthorizeCount(person));

      // the driver dropped the slot with that status, so this proves nothing
      lockSends(pinOperationFailed(person, "0", "No slot assigned to ${personId}"));
      assertState(person, LockAuthorizationState.STATE_ERROR);
   }

   @Test
   public void testSlotStateNotAvailableForANewCodeLetsTheRemovalComplete() {
      String person = addPerson();
      addLock();
      start();
      subsystem.onEvent(authorizePeople(op(person, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);
      removeModel(person);

      // a Schlage duplicate PIN: the new code was never written
      lockSends(pinOperationFailed(person, "1", "slot state not available"));
      assertState(person, LockAuthorizationState.STATE_PENDING);
      runUntil(t0 + 3 * MINUTE);
      assertEquals(1, deauthorizeCount(person));

      lockSends(pinOperationFailed(person, "0", "No slot assigned to ${personId}"));
      assertNull(getAuthorization(person));
   }

   @Test
   public void testAnAuthorizeOnlyAnswerAfterTheRemovalWasSentIsAFailedClear() {
      String person = addPerson();
      addLock();
      start();
      subsystem.onEvent(authorizePeople(op(person, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);
      updateModel(lockAddr, ImmutableMap.<String,Object>of(DoorLockCapability.ATTR_SLOTS, slots(person)));
      removeModel(person);
      // their authorization goes unanswered, so the removal goes once its time is up
      runUntil(t0 + 3 * MINUTE);
      assertEquals(1, deauthorizeCount(person));

      // the read-back of the removal's own clear
      lockSends(pinOperationFailed(person, "1", "slot reserved"));

      assertState(person, LockAuthorizationState.STATE_ERROR);
   }

   @Test
   public void testAFailureAfterTheirUnansweredAuthorizationIsAFailedClear() {
      String person = addPerson();
      addLock();
      start();
      subsystem.onEvent(authorizePeople(op(person, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);
      updateModel(lockAddr, ImmutableMap.<String,Object>of(DoorLockCapability.ATTR_SLOTS, slots(person)));
      removeModel(person);

      // their authorization goes unanswered, so the removal goes once its time is up
      runUntil(t0 + 3 * MINUTE);
      assertEquals(1, deauthorizeCount(person));
      lockSends(pinOperationFailed(person, "1", "received failure code 1"));

      assertState(person, LockAuthorizationState.STATE_ERROR);
   }

   @Test
   public void testAStaleOperationVariableIsNotTakenForTheirOperation() {
      String removed = addPerson();
      String other = addPerson();
      addLock(removed);
      start();
      // left by an operation whose timeout never ran
      context.setVariable(opVariable(removed), LockAuthorizationOperation.OPERATION_AUTHORIZE);
      subsystem.onEvent(authorizePeople(op(other, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);
      removeModel(removed);
      assertEquals(0, deauthorizeCount(removed));

      lockSends(pinOperationFailed(removed, "1", "received failure code 1"));

      assertState(removed, LockAuthorizationState.STATE_ERROR);
   }

   @Test
   public void testATimedOutOperationLeavesNothingBehind() {
      String y = addPerson();
      String z = addPerson();
      addLock();
      start();
      subsystem.onEvent(authorizePeople(op(y, LockAuthorizationOperation.OPERATION_AUTHORIZE), op(z, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);
      assertAuthorizeRequests(y);

      runUntil(t0 + 3 * MINUTE);

      assertState(y, LockAuthorizationState.STATE_UNAUTHORIZED);
      assertTrue(context.getVariable(opVariable(y)).isNull());
      assertAuthorizeRequests(y, z);
   }

   @Test
   public void testATimeoutSendsOnlyTheNextQueuedOperation() {
      String y = addPerson();
      String z = addPerson();
      String w = addPerson();
      addLock();
      start();
      subsystem.onEvent(authorizePeople(
            op(y, LockAuthorizationOperation.OPERATION_AUTHORIZE),
            op(z, LockAuthorizationOperation.OPERATION_AUTHORIZE),
            op(w, LockAuthorizationOperation.OPERATION_AUTHORIZE)
      ), context);
      // an answer that ends the request at the lock but not the operation
      lockSends(personDeauthorized(y));

      runUntil(t0 + 3 * MINUTE);

      assertAuthorizeRequests(y, z);
   }

   @Test
   public void testALateAnswerToATimedOutOperationWaitsForARemovalInFlight() {
      String y = addPerson();
      String removed = addPerson();
      String z = addPerson();
      addLock(removed);
      start();
      subsystem.onEvent(authorizePeople(op(y, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);
      runUntil(t0 + 3 * MINUTE);
      assertState(y, LockAuthorizationState.STATE_UNAUTHORIZED);
      removeModel(removed);
      subsystem.onEvent(authorizePeople(op(z, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);

      lockSends(personAuthorized(y));

      assertAuthorizeRequests(y);
      lockSends(personDeauthorized(removed));
      assertAuthorizeRequests(y, z);
   }

   @Test
   public void testAPinChangeWaitsForARemovalInFlight() {
      String removed = addPerson();
      String changed = addPerson();
      addLock(removed, changed);
      start();
      removeModel(removed);

      subsystem.onEvent(event(MessageBody.buildMessage(PersonCapability.PinChangedEventEvent.NAME, ImmutableMap.<String,Object>of()), Address.fromString(changed)), context);
      assertAuthorizeRequests();
      assertState(changed, LockAuthorizationState.STATE_PENDING);

      lockSends(personDeauthorized(removed));
      assertAuthorizeRequests(changed);
   }

   @Test
   public void testAQueuedPinChangeIsStillARewrite() {
      String removed = addPerson();
      String changed = addPerson();
      addLock(removed, changed);
      start();
      removeModel(removed);
      subsystem.onEvent(event(MessageBody.buildMessage(PersonCapability.PinChangedEventEvent.NAME, ImmutableMap.<String,Object>of()), Address.fromString(changed)), context);
      lockSends(personDeauthorized(removed));
      assertAuthorizeRequests(changed);

      removeModel(changed);
      // the old code may still be in the slot the driver has now dropped
      lockSends(pinOperationFailed(changed, "1", "duplicate PIN code"));

      assertState(changed, LockAuthorizationState.STATE_ERROR);
   }

   @Test
   public void testAnUnconfirmedClearAllKeepsANoSlotAnswerFromConfirming() {
      String person = addPerson();
      addLock(person);
      start();
      removeModel(person);

      // the driver empties its slots when asked, before the lock answers
      subsystem.onEvent(request(DoorsNLocksSubsystemCapability.SynchAuthorizationRequest.builder().withDevice(lockAddr).build()), context);
      lockSends(pinOperationFailed(person, "0", "No slot assigned to ${personId}"));
      assertState(person, LockAuthorizationState.STATE_PENDING);

      lockSends(DoorLockCapability.AllPinsClearedEvent.instance());
      assertNull(getAuthorization(person));
   }

   @Test
   public void testAllPinsClearedCompletesTheRemoval() {
      String person = addPerson();
      String other = addPerson();
      addLock(person, other);
      start();
      removeModel(person);
      clearRequests();

      lockSends(DoorLockCapability.AllPinsClearedEvent.instance());

      assertNull(getAuthorization(person));
      // only the person who still has access is put back
      assertAuthorizeRequests(other);
   }

   @Test
   public void testAnAuthorizationLandingAfterRemovalIsTakenOff() {
      String person = addPerson();
      addLock();
      start();
      subsystem.onEvent(authorizePeople(op(person, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);
      updateModel(lockAddr, ImmutableMap.<String,Object>of(DoorLockCapability.ATTR_SLOTS, slots(person)));
      clearRequests();

      removeModel(person);
      // waits for their own authorization, which is in flight
      assertNoRequests();
      assertState(person, LockAuthorizationState.STATE_PENDING);

      lockSends(personAuthorized(person));
      assertDeauthorizeRequests(person);
      assertState(person, LockAuthorizationState.STATE_PENDING);
   }

   @Test
   public void testAFailedAuthorizationOfANewCodeCompletesTheRemoval() {
      String person = addPerson();
      addLock();
      start();
      subsystem.onEvent(authorizePeople(op(person, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);
      clearRequests();
      removeModel(person);

      // a set-pin failure: the code was never written
      lockSends(pinOperationFailed(person, "1", "received failure code 1"));

      assertNull(getAuthorization(person));
      assertFalse(isPending(person));
      assertNoRequests();
   }

   @Test
   public void testAFailedRewriteAfterAPinChangeIsFlagged() {
      String person = addPerson();
      addLock(person);
      start();
      subsystem.onEvent(event(MessageBody.buildMessage(PersonCapability.PinChangedEventEvent.NAME, ImmutableMap.<String,Object>of()), Address.fromString(person)), context);
      assertAuthorizeRequests(person);
      removeModel(person);

      // the old code may still be in the slot the driver has now dropped
      lockSends(pinOperationFailed(person, "1", "duplicate PIN code"));

      assertState(person, LockAuthorizationState.STATE_ERROR);
   }

   @Test
   public void testRemovingAnUnauthorizedPersonSendsNothing() {
      String person = addPerson();
      addLock();
      start();
      assertState(person, LockAuthorizationState.STATE_UNAUTHORIZED);
      clearRequests();

      removeModel(person);

      assertNull(getAuthorization(person));
      assertNoRequests();
      assertTimeoutCleared(PinRemovals.VAR_RETRY);
   }

   @Test
   public void testRemovingTheLockDropsItsRemovals() {
      String person = addPerson();
      addLock(person);
      start();
      removeModel(person);

      removeModel(lockAddr);

      assertFalse(isPending(person));
      assertTimeoutCleared(PinRemovals.VAR_RETRY);
   }

   @Test
   public void testAPersonBackAtThePlaceKeepsThePendingEntry() {
      String person = addPerson();
      addLock(person);
      start();
      removeModel(person);

      addModel(people.get(person));

      assertState(person, LockAuthorizationState.STATE_PENDING);
      assertEquals(1, entriesFor(person));
      lockSends(personDeauthorized(person));
      assertState(person, LockAuthorizationState.STATE_UNAUTHORIZED);
   }

   @Test
   public void testAnErrorIsClearedByAuthorizingThePersonAgain() {
      String person = addPerson();
      addLock(person);
      start();
      removeModel(person);
      lockSends(pinOperationFailed(person, "1", "received failure code 1"));
      assertState(person, LockAuthorizationState.STATE_ERROR);
      addModel(people.get(person));
      assertState(person, LockAuthorizationState.STATE_ERROR);
      clearRequests();

      subsystem.onEvent(authorizePeople(op(person, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);

      assertFalse(isPending(person));
      assertAuthorizeRequests(person);
      lockSends(personAuthorized(person));
      assertState(person, LockAuthorizationState.STATE_AUTHORIZED);
      assertDeauthorizeRequests();
   }

   @Test
   public void testTheLockReportingACodeIsThrottledAndCounted() {
      String person = addPerson();
      addLock(person);
      start();
      removeModel(person);

      clock.set(t0 + 20 * SECOND);
      for(int i = 0; i < 10; i++) {
         lockSends(personAuthorized(person));
      }
      assertEquals(1, deauthorizeCount(person));

      clock.set(t0 + PinRemovals.MIN_RESEND_GAP_MS);
      lockSends(personAuthorized(person));
      assertEquals(2, deauthorizeCount(person));

      // counted as attempt 2, so the next one is 15 minutes on
      runUntil(t0 + 20 * MINUTE - SECOND);
      assertEquals(2, deauthorizeCount(person));
      runUntil(t0 + 20 * MINUTE);
      assertEquals(3, deauthorizeCount(person));
   }

   @Test
   public void testARetryWaitsForAnAuthorizationInFlight() {
      String removed = addPerson();
      String other = addPerson();
      addLock(removed);
      start();
      removeModel(removed);

      clock.set(t0 + 4 * MINUTE);
      subsystem.onEvent(authorizePeople(op(other, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);
      runUntil(t0 + 5 * MINUTE);
      assertEquals(1, deauthorizeCount(removed));

      clock.set(t0 + 5 * MINUTE + 30 * SECOND);
      lockSends(personAuthorized(other));
      runUntil(t0 + 7 * MINUTE);
      assertEquals(2, deauthorizeCount(removed));
   }

   @Test
   public void testASlotMapChangeRetriesLeftoversOnlyWhenTheLockIsFree() {
      String removed = addPerson();
      String stays = addPerson();
      String other = addPerson();
      addLock(removed, stays);
      start();
      removeModel(removed);
      clearRequests();

      // too soon after the last request
      updateModel(lockAddr, ImmutableMap.<String,Object>of(DoorLockCapability.ATTR_SLOTS, slots(stays, removed)));
      assertNoRequests();

      clock.set(t0 + PinRemovals.MIN_RESEND_GAP_MS);
      subsystem.onEvent(authorizePeople(op(other, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);
      updateModel(lockAddr, ImmutableMap.<String,Object>of(DoorLockCapability.ATTR_SLOTS, slots(stays, removed, other)));
      // the authorization is in flight
      assertDeauthorizeRequests();

      lockSends(personAuthorized(other));
      updateModel(lockAddr, ImmutableMap.<String,Object>of(DoorLockCapability.ATTR_SLOTS, slots(removed, stays, other)));
      assertDeauthorizeRequests(removed);
      assertState(stays, LockAuthorizationState.STATE_AUTHORIZED);
   }

   @Test
   public void testAReconnectRetriesALeftoverWhenTheLockIsFree() {
      String removed = addPerson();
      String other = addPerson();
      addLock(removed);
      start();
      removeModel(removed);

      clock.set(t0 + PinRemovals.MIN_RESEND_GAP_MS);
      subsystem.onEvent(authorizePeople(op(other, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);
      disconnect(Address.fromString(lockAddr));
      connect(Address.fromString(lockAddr));
      assertEquals(1, deauthorizeCount(removed));

      lockSends(personAuthorized(other));
      disconnect(Address.fromString(lockAddr));
      connect(Address.fromString(lockAddr));
      assertEquals(2, deauthorizeCount(removed));
   }

   @Test
   public void testTwoRemovalsOnOneLockGoOneAtATime() {
      String first = addPerson();
      String second = addPerson();
      addLock(first, second);
      start();
      clearRequests();

      removeModel(first);
      removeModel(second);
      assertDeauthorizeRequests(first);

      lockSends(personDeauthorized(first));
      assertDeauthorizeRequests(first);
      runUntil(t0 + PinRemovals.ANSWER_WAIT_MS + 10 * SECOND);
      assertDeauthorizeRequests(first, second);
   }

   @Test
   public void testAnUnansweredRemovalHoldsTheNextOneForItsWaitOnly() {
      String first = addPerson();
      String second = addPerson();
      addLock(first, second);
      start();
      clearRequests();

      removeModel(first);
      removeModel(second);
      runUntil(t0 + PinRemovals.ANSWER_WAIT_MS);
      assertDeauthorizeRequests(first);
      runUntil(t0 + PinRemovals.ANSWER_WAIT_MS + 10 * SECOND);
      assertDeauthorizeRequests(first, second);
   }

   @Test
   public void testARemovalConfirmationDoesNotSendTheNextQueuedOperation() {
      String removed = addPerson();
      String y = addPerson();
      String z = addPerson();
      addLock(removed);
      start();
      subsystem.onEvent(authorizePeople(op(y, LockAuthorizationOperation.OPERATION_AUTHORIZE), op(z, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);
      assertAuthorizeRequests(y);

      removeModel(removed);
      // held back: an authorization is in flight
      assertDeauthorizeRequests();
      lockSends(personDeauthorized(removed));
      assertNull(getAuthorization(removed));
      assertAuthorizeRequests(y);

      lockSends(personAuthorized(y));
      assertAuthorizeRequests(y, z);
   }

   @Test
   public void testQueuedOperationsWaitForARemovalInFlight() {
      String removed = addPerson();
      String other = addPerson();
      addLock(removed);
      start();
      removeModel(removed);

      subsystem.onEvent(authorizePeople(op(other, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);
      assertAuthorizeRequests();
      assertState(other, LockAuthorizationState.STATE_PENDING);

      lockSends(personDeauthorized(removed));
      assertAuthorizeRequests(other);
   }

   @Test
   public void testQueuedOperationsGoWhenARemovalIsUnanswered() {
      String removed = addPerson();
      String other = addPerson();
      addLock(removed);
      start();
      removeModel(removed);
      subsystem.onEvent(authorizePeople(op(other, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);

      runUntil(t0 + PinRemovals.ANSWER_WAIT_MS - SECOND);
      assertAuthorizeRequests();
      runUntil(t0 + PinRemovals.ANSWER_WAIT_MS);
      assertAuthorizeRequests(other);
   }

   @Test
   public void testReconcileRemovesTheLeftoverOfARemovedPersonOnly() {
      // removed while this place was not loaded: no model, but the lock still has their code
      String removed = newPersonAddress();
      String stays = addPerson();
      addLock(removed, stays);
      start();

      // missing from the models is not enough to remove a code
      assertNoRequests();
      assertState(stays, LockAuthorizationState.STATE_AUTHORIZED);

      subsystem.onEvent(event(MessageBody.buildMessage(Capability.EVENT_DELETED, ImmutableMap.<String,Object>of()), Address.fromString(removed)), context);

      assertDeauthorizeRequests(removed);
      assertState(removed, LockAuthorizationState.STATE_PENDING);
      assertState(stays, LockAuthorizationState.STATE_AUTHORIZED);
   }

   @Test
   public void testReconcileOnStartLeavesCodesOfUnknownPeople() {
      String unknown = newPersonAddress();
      String stays = addPerson();
      addLock(unknown, stays);

      start();

      assertNoRequests();
      assertNull(getAuthorization(unknown));
      assertState(stays, LockAuthorizationState.STATE_AUTHORIZED);
   }

   @Test
   public void testAPersonDeletedWhileLoadedIsHandledOnce() {
      String person = addPerson();
      addLock(person);
      start();
      clearRequests();

      // the deletion event reaches the subsystem before the model is removed
      subsystem.onEvent(event(MessageBody.buildMessage(Capability.EVENT_DELETED, ImmutableMap.<String,Object>of()), Address.fromString(person)), context);
      assertNoRequests();
      removeModel(person);
      assertDeauthorizeRequests(person);
   }

   @Test
   public void testQueuedOperationsGoAfterARestartWhenTheOneInFlightIsNeverAnswered() {
      String y = addPerson();
      String z = addPerson();
      addLock();
      start();
      subsystem.onEvent(authorizePeople(op(y, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);

      // restarted while that authorization is in flight, which takes its timeout with it
      clock.set(t0 + MINUTE);
      restart();
      subsystem.onEvent(authorizePeople(op(z, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);
      assertAuthorizeRequests(y);
      assertState(z, LockAuthorizationState.STATE_PENDING);

      runUntil(t0 + 60 * MINUTE);
      assertAuthorizeRequests(y, z);
   }

   @Test
   public void testAQueuedPinChangeSurvivesARestart() {
      String removed = addPerson();
      String changed = addPerson();
      addLock(removed, changed);
      start();
      removeModel(removed);
      subsystem.onEvent(event(MessageBody.buildMessage(PersonCapability.PinChangedEventEvent.NAME, ImmutableMap.<String,Object>of()), Address.fromString(changed)), context);
      assertAuthorizeRequests();
      // so only the queued operation can say it is a rewrite
      updateModel(lockAddr, ImmutableMap.<String,Object>of(DoorLockCapability.ATTR_SLOTS, slots(removed)));

      restart();

      assertState(changed, LockAuthorizationState.STATE_PENDING);
      assertAuthorizeRequests();
      runUntil(t0 + PinRemovals.ANSWER_WAIT_MS);
      assertAuthorizeRequests(changed);
      // still a rewrite
      removeModel(changed);
      lockSends(pinOperationFailed(changed, "1", "duplicate PIN code"));
      assertState(changed, LockAuthorizationState.STATE_ERROR);
   }

   @Test
   public void testAQueuedOperationForSomeoneGoneAtRestartIsDropped() {
      String y = addPerson();
      String z = addPerson();
      addLock();
      start();
      subsystem.onEvent(authorizePeople(op(y, LockAuthorizationOperation.OPERATION_AUTHORIZE), op(z, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);

      // removed while this place's subsystems were not loaded
      subsystem = new NotLoaded();
      removeModel(z);
      restart();

      runUntil(t0 + 5 * MINUTE);
      assertAuthorizeRequests(y);
      assertTrue(context.getVariable(DoorsNLocksContextAdapter.VAR_QUEUE).isNull());
   }

   @Test
   public void testAnAuthorizationAnswerDoesNotEndARemovalsWait() {
      String person = addPerson();
      String other = addPerson();
      addLock();
      start();
      subsystem.onEvent(authorizePeople(op(person, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);
      updateModel(lockAddr, ImmutableMap.<String,Object>of(DoorLockCapability.ATTR_SLOTS, slots(person)));
      removeModel(person);
      // their authorization goes unanswered, so the removal goes once its time is up
      runUntil(t0 + 3 * MINUTE);
      assertEquals(1, deauthorizeCount(person));
      subsystem.onEvent(authorizePeople(op(other, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);

      // the old authorization's answer, not the removal's
      lockSends(personAuthorized(person));

      assertAuthorizeRequests(person);
      runUntil(t0 + 5 * MINUTE);
      assertAuthorizeRequests(person, other);
   }

   @Test
   public void testAnAuthorizationIntoTheirExistingSlotIsARewrite() {
      String person = addPerson();
      addLock();
      start();
      subsystem.onEvent(authorizePeople(op(person, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);
      // written, and the driver keeps the slot, but the answer never comes
      updateModel(lockAddr, ImmutableMap.<String,Object>of(DoorLockCapability.ATTR_SLOTS, slots(person)));
      runUntil(t0 + 3 * MINUTE);
      assertState(person, LockAuthorizationState.STATE_UNAUTHORIZED);

      subsystem.onEvent(authorizePeople(op(person, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);
      removeModel(person);
      lockSends(pinOperationFailed(person, "1", "received failure code 1"));

      // the earlier copy of the code may still be in that slot
      assertState(person, LockAuthorizationState.STATE_ERROR);
   }

   @Test
   public void testASecondAuthorizePeopleWaitsForTheOperationInFlight() {
      String y = addPerson();
      String z = addPerson();
      addLock();
      start();
      subsystem.onEvent(authorizePeople(op(y, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);

      subsystem.onEvent(authorizePeople(op(z, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);

      assertAuthorizeRequests(y);
      lockSends(personAuthorized(y));
      assertAuthorizeRequests(y, z);
   }

   @Test
   public void testAPinChangeWaitsForAnAppOperationInFlight() {
      String y = addPerson();
      String changed = addPerson();
      addLock(changed);
      start();
      subsystem.onEvent(authorizePeople(op(y, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);

      subsystem.onEvent(event(MessageBody.buildMessage(PersonCapability.PinChangedEventEvent.NAME, ImmutableMap.<String,Object>of()), Address.fromString(changed)), context);

      assertAuthorizeRequests(y);
      lockSends(personAuthorized(y));
      assertAuthorizeRequests(y, changed);
   }

   @Test
   public void testTheOwnersAuthorizationWaitsForAnAppOperationInFlight() {
      String owner = addPerson();
      addModel(DoorsNLocksFixtures.buildServiceAttributes(AccountCapability.NAMESPACE).put(AccountCapability.ATTR_OWNER, Addresses.getId(owner)).create());
      String y = addPerson();
      start();
      subsystem.setDelayAuthPersonInMSec(30 * SECOND);
      addLock();
      subsystem.onEvent(authorizePeople(op(y, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);

      runUntil(t0 + 31 * SECOND);

      assertAuthorizeRequests(y);
      lockSends(personAuthorized(y));
      assertAuthorizeRequests(y, owner);
   }

   @Test
   public void testAnOperationInFlightAtARestartStillTimesOut() {
      String y = addPerson();
      addLock();
      start();
      subsystem.onEvent(authorizePeople(op(y, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);
      updateModel(lockAddr, ImmutableMap.<String,Object>of(DoorLockCapability.ATTR_SLOTS, slots(y)));

      clock.set(t0 + MINUTE);
      restart();

      // rebuilt from the slots as authorized, but the operation is still out
      assertState(y, LockAuthorizationState.STATE_PENDING);
      runUntil(t0 + 3 * MINUTE);
      assertState(y, LockAuthorizationState.STATE_UNAUTHORIZED);
      assertTrue(context.getVariable(opVariable(y)).isNull());
      assertEquals(ImmutableSet.of(), timeoutVariables());
   }

   @Test
   public void testAnOperationWhoseTimeoutPassedDuringARestartTimesOutOnStart() {
      String y = addPerson();
      String z = addPerson();
      addLock();
      start();
      subsystem.onEvent(authorizePeople(op(y, LockAuthorizationOperation.OPERATION_AUTHORIZE), op(z, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);

      clock.set(t0 + 5 * MINUTE);
      restart();

      assertState(y, LockAuthorizationState.STATE_UNAUTHORIZED);
      assertTrue(context.getVariable(opVariable(y)).isNull());
      assertAuthorizeRequests(y, z);
   }

   @Test
   public void testAQueuedDeauthorizationOutlivesThePersonsPinAcrossARestart() {
      String y = addPerson();
      String d = addPerson();
      String w = addPerson();
      addLock(d);
      start();
      subsystem.onEvent(authorizePeople(op(y, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);
      subsystem.onEvent(authorizePeople(op(d, LockAuthorizationOperation.OPERATION_DEAUTHORIZE)), context);
      subsystem.onEvent(authorizePeople(op(w, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);

      // their pin here is gone, but the driver still has them in a slot
      subsystem = new NotLoaded();
      updateModel(d, ImmutableMap.<String,Object>of(PersonCapability.ATTR_PLACESWITHPIN, ImmutableSet.<String>of()));
      restart();
      runUntil(t0 + 3 * MINUTE);
      assertDeauthorizeRequests(d);

      // they have no entry; the next operation still goes
      lockSends(pinOperationFailed(d, "1", "received failure code 1"));
      assertAuthorizeRequests(y, w);
   }

   @Test
   public void testATimedOutOperationForSomeoneWithoutAnEntryLetsTheQueueGo() {
      String y = addPerson();
      String d = addPerson();
      String w = addPerson();
      addLock(d);
      start();
      subsystem.onEvent(authorizePeople(op(y, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);
      subsystem.onEvent(authorizePeople(op(d, LockAuthorizationOperation.OPERATION_DEAUTHORIZE)), context);
      subsystem.onEvent(authorizePeople(op(w, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);
      subsystem = new NotLoaded();
      updateModel(d, ImmutableMap.<String,Object>of(PersonCapability.ATTR_PLACESWITHPIN, ImmutableSet.<String>of()));
      restart();
      runUntil(t0 + 3 * MINUTE);
      assertDeauthorizeRequests(d);

      // the deauthorization is never answered
      runUntil(t0 + 6 * MINUTE);

      assertAuthorizeRequests(y, w);
      assertTrue(context.getVariable(opVariable(d)).isNull());
   }

   @Test
   public void testAnAppRequestForARemovedPersonStaysWithTheRemoval() {
      String person = addPerson();
      addLock(person);
      start();
      removeModel(person);
      runUntil(t0 + 2480 * MINUTE);
      assertState(person, LockAuthorizationState.STATE_ERROR);

      subsystem.onEvent(authorizePeople(op(person, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);
      assertErrorResponse(DoorsNLocksSubsystem.ERROR_PERSON_REMOVED);
      assertAuthorizeRequests();

      // a manual retry of the removal, which keeps its ERROR until the lock confirms
      subsystem.onEvent(authorizePeople(op(person, LockAuthorizationOperation.OPERATION_DEAUTHORIZE)), context);
      assertEquals(PinRemovals.MAX_ATTEMPTS + 1, deauthorizeCount(person));
      runUntil(t0 + 2500 * MINUTE);
      assertState(person, LockAuthorizationState.STATE_ERROR);
      lockSends(personDeauthorized(person));
      assertNull(getAuthorization(person));
   }

   @Test
   public void testDeauthorizingAPersonBackAtThePlaceAsksTheRemovalAgain() {
      String person = addPerson();
      String other = addPerson();
      addLock(person);
      start();
      removeModel(person);
      runUntil(t0 + 2480 * MINUTE);
      addModel(people.get(person));
      assertState(person, LockAuthorizationState.STATE_ERROR);

      subsystem.onEvent(authorizePeople(op(person, LockAuthorizationOperation.OPERATION_DEAUTHORIZE)), context);
      subsystem.onEvent(authorizePeople(op(other, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);
      assertEquals(PinRemovals.MAX_ATTEMPTS + 1, deauthorizeCount(person));
      assertAuthorizeRequests();

      lockSends(personDeauthorized(person));

      assertState(person, LockAuthorizationState.STATE_UNAUTHORIZED);
      assertFalse(isPending(person));
      // the lock answered what the queue was waiting on
      assertAuthorizeRequests(other);
      assertTrue(context.getVariable(opVariable(person)).isNull());
   }

   @Test
   public void testAnUnansweredDeauthorizationKeepsTheErrorOfAPersonBackAtThePlace() {
      String person = addPerson();
      addLock(person);
      start();
      removeModel(person);
      runUntil(t0 + 2480 * MINUTE);
      addModel(people.get(person));

      subsystem.onEvent(authorizePeople(op(person, LockAuthorizationOperation.OPERATION_DEAUTHORIZE)), context);
      runUntil(t0 + 2490 * MINUTE);

      // not reverted to authorized: the code may still be on the lock
      assertState(person, LockAuthorizationState.STATE_ERROR);
      assertTrue(isPending(person));
   }

   @Test
   public void testDeauthorizingAPersonBackAtThePlaceAfterAFailedClearSendsNothing() {
      String person = addPerson();
      addLock(person);
      start();
      removeModel(person);
      lockSends(pinOperationFailed(person, "1", "received failure code 1"));
      addModel(people.get(person));
      clearRequests();

      subsystem.onEvent(authorizePeople(op(person, LockAuthorizationOperation.OPERATION_DEAUTHORIZE)), context);

      // the driver dropped the slot, so it could only answer "no slot", which proves nothing then
      assertDeauthorizeRequests();
      assertState(person, LockAuthorizationState.STATE_ERROR);
      assertTrue(isPending(person));
   }

   @Test
   public void testAuthorizingAPersonBackAtThePlaceWaitsForTheRemovalRequestInFlight() {
      String person = addPerson();
      addLock(person);
      start();
      removeModel(person);
      runUntil(t0 + 2480 * MINUTE);
      addModel(people.get(person));
      // the lock reconnects, so the stuck removal is asked again
      clock.set(t0 + 2490 * MINUTE);
      disconnect(Address.fromString(lockAddr));
      connect(Address.fromString(lockAddr));
      assertEquals(PinRemovals.MAX_ATTEMPTS + 1, deauthorizeCount(person));

      subsystem.onEvent(authorizePeople(op(person, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);

      // dropping the removal now would leave its answer to be taken for the authorization's
      assertErrorResponse("doorsnlocks.already.pending");
      assertTrue(isPending(person));
      assertAuthorizeRequests();

      lockSends(personDeauthorized(person));
      assertState(person, LockAuthorizationState.STATE_UNAUTHORIZED);
      subsystem.onEvent(authorizePeople(op(person, LockAuthorizationOperation.OPERATION_AUTHORIZE)), context);
      assertAuthorizeRequests(person);
      lockSends(personAuthorized(person));
      assertState(person, LockAuthorizationState.STATE_AUTHORIZED);
   }

   @Test
   public void testALateTimeoutDoesNotEndTheOperationSentAfterIt() {
      String y = addPerson();
      String z = addPerson();
      addLock();
      start();
      // the same operation twice for one person, which AuthorizePeople accepts
      subsystem.onEvent(authorizePeople(
            op(y, LockAuthorizationOperation.OPERATION_AUTHORIZE),
            op(y, LockAuthorizationOperation.OPERATION_AUTHORIZE),
            op(z, LockAuthorizationOperation.OPERATION_AUTHORIZE)
      ), context);
      assertAuthorizeRequests(y);

      // delivered after the operation stopped counting as in flight
      deliverNextWakeUpLate(10 * SECOND);

      // the second is in flight, so z waits for it
      assertAuthorizeRequests(y, y);
      assertFalse(context.getVariable(opVariable(y)).isNull());
      runUntil(clock.millis() + 5 * MINUTE);
      assertAuthorizeRequests(y, y, z);
   }

   @Test
   public void testStartingWithNothingPendingLeavesTheVariablesAlone() {
      String person = addPerson();
      addLock(person);

      start();

      assertNull(context.model().getAttribute("_subvars:" + PinRemovals.VAR_RETRY));
      assertNull(context.model().getAttribute("_subvars:" + PinRemovals.VAR_REMOVALS));
      assertNull(context.model().getAttribute("_subvars:" + DoorsNLocksContextAdapter.VAR_IN_FLIGHT));
      assertNull(context.model().getAttribute("_subvars:" + DoorsNLocksContextAdapter.VAR_QUEUE));
   }

   private String addPerson() {
      Map<String,Object> person = DoorsNLocksFixtures.createPersonAttributes();
      person.put(PersonCapability.ATTR_PLACESWITHPIN, ImmutableSet.of(context.getPlaceId().toString()));
      person.put(PersonCapability.ATTR_HASPIN, Boolean.TRUE);
      String address = addModel(person).getAddress().getRepresentation();
      people.put(address, person);
      return address;
   }

   private String newPersonAddress() {
      Map<String,Object> person = DoorsNLocksFixtures.createPersonAttributes();
      return Address.fromString((String) person.get(Capability.ATTR_ADDRESS)).getRepresentation();
   }

   private void addLock(String... peopleInSlots) {
      Map<String,Object> lock = DoorsNLocksFixtures.buildLock().create();
      lock.put(DoorLockCapability.ATTR_SLOTS, slots(peopleInSlots));
      lockAddr = addModel(lock).getAddress().getRepresentation();
   }

   private Map<String,String> slots(String... inSlots) {
      ImmutableMap.Builder<String,String> slots = ImmutableMap.builder();
      for(int i = 0; i < inSlots.length; i++) {
         slots.put(String.valueOf(i + 1), Addresses.getId(inSlots[i]));
      }
      return slots.build();
   }

   private void restart() {
      forgetScheduledWakeUps();
      subsystem = new DoorsNLocksSubsystem();
      subsystem.setDelayAuthPersonInMSec(0);
      subsystem.onEvent(SubsystemLifecycleEvent.started(context.model().getAddress()), context);
   }

   /**
    * Delivers every wake-up the subsystem scheduled up to the given time, in order, as the scheduler
    * would: removal retries and operation timeouts alike.
    */
   private void runUntil(long time) {
      for(int i = 0; i < 1000; i++) {
         Date next = takeWakeUp(time);
         if(next == null) {
            break;
         }
         clock.set(Math.max(clock.millis(), next.getTime()));
         subsystem.onEvent(new ScheduledEvent(context.model().getAddress(), next.getTime()), context);
      }
      clock.set(Math.max(clock.millis(), time));
   }

   /** Delivers the next scheduled wake-up this long after it was due, as a busy scheduler might. */
   private void deliverNextWakeUpLate(long by) {
      Date next = takeWakeUp(Long.MAX_VALUE);
      assertNotNull(next);
      clock.set(next.getTime() + by);
      subsystem.onEvent(new ScheduledEvent(context.model().getAddress(), next.getTime()), context);
   }

   private String opVariable(String person) {
      return "pending." + lockAddr + "." + person;
   }

   // an operation's timeout data is kept under the time it is due
   private Set<String> timeoutVariables() {
      Set<String> names = new HashSet<>();
      for(String key : context.model().keys()) {
         if(key.matches("_subvars:\\d+") && !context.getVariable(key.substring("_subvars:".length())).isNull()) {
            names.add(key);
         }
      }
      return names;
   }

   private boolean isPending(String person) {
      return PinRemovals.isPending(new DoorsNLocksContextAdapter(context), lockAddr, person);
   }

   private void lockSends(MessageBody body) {
      subsystem.onEvent(event(body, Address.fromString(lockAddr)), context);
   }

   private int deauthorizeCount(String person) {
      int count = 0;
      for(String requested : requestedPeople(DoorLockCapability.DeauthorizePersonRequest.NAME)) {
         if(requested.equals(Addresses.getId(person))) {
            count++;
         }
      }
      return count;
   }

   private void assertDeauthorizeRequests(String... inOrder) {
      assertEquals(ids(inOrder), requestedPeople(DoorLockCapability.DeauthorizePersonRequest.NAME));
   }

   private void assertAuthorizeRequests(String... inOrder) {
      assertEquals(ids(inOrder), requestedPeople(DoorLockCapability.AuthorizePersonRequest.NAME));
   }

   private void assertDeauthorizedBroadcast(String person) {
      assertContainsBroadcastEventWithAttrs(
            DoorsNLocksSubsystemCapability.PersonDeauthorizedEvent.NAME,
            ImmutableMap.<String,Object>of(DoorsNLocksSubsystemCapability.PersonDeauthorizedEvent.ATTR_PERSON, person)
      );
   }

   private List<String> ids(String... addresses) {
      List<String> ids = new ArrayList<>();
      for(String address : addresses) {
         ids.add(Addresses.getId(address));
      }
      return ids;
   }

   private List<String> requestedPeople(String type) {
      List<String> requested = new ArrayList<>();
      for(MessageBody body : requests.getValues()) {
         if(type.equals(body.getMessageType())) {
            requested.add(String.valueOf(body.getAttributes().get(DoorLockCapability.DeauthorizePersonRequest.ATTR_PERSONID)));
         }
      }
      return requested;
   }

   private void assertState(String person, String state) {
      LockAuthorizationState auth = getAuthorization(person);
      assertNotNull("no entry for " + person, auth);
      assertEquals(state, auth.getState());
   }

   private int entriesFor(String person) {
      int count = 0;
      for(Map<String,Object> auth : context.model().getAuthorizationByLock().get(lockAddr)) {
         if(person.equals(new LockAuthorizationState(auth).getPerson())) {
            count++;
         }
      }
      return count;
   }

   private LockAuthorizationState getAuthorization(String person) {
      Set<Map<String,Object>> auths = context.model().getAuthorizationByLock().get(lockAddr);
      if(auths == null) {
         return null;
      }
      for(Map<String,Object> auth : auths) {
         LockAuthorizationState state = new LockAuthorizationState(auth);
         if(person.equals(state.getPerson())) {
            return state;
         }
      }
      return null;
   }

   private MessageBody personDeauthorized(String person) {
      return DoorLockCapability.PersonDeauthorizedEvent.builder().withPersonId(Addresses.getId(person)).withSlot("1").build();
   }

   private MessageBody personAuthorized(String person) {
      return DoorLockCapability.PersonAuthorizedEvent.builder().withPersonId(Addresses.getId(person)).withSlot("1").build();
   }

   private MessageBody pinOperationFailed(String person, String slot, String message) {
      return DoorLockCapability.PinOperationFailedEvent.builder()
            .withPersonId(Addresses.getId(person))
            .withSlot(slot)
            .withMessage(message)
            .build();
   }

   private LockAuthorizationOperation op(String person, String operation) {
      LockAuthorizationOperation op = new LockAuthorizationOperation();
      op.setOperation(operation);
      op.setPerson(person);
      return op;
   }

   private MessageReceivedEvent authorizePeople(LockAuthorizationOperation... ops) {
      List<Map<String,Object>> opMaps = new ArrayList<>();
      for(LockAuthorizationOperation op : ops) {
         opMaps.add(op.toMap());
      }
      MessageBody body = DoorsNLocksSubsystemCapability.AuthorizePeopleRequest.builder()
            .withDevice(lockAddr)
            .withOperations(opMaps)
            .build();
      return request(body);
   }

   @Subsystem(DoorsNLocksSubsystemModel.class)
   @Version(1)
   private static class NotLoaded extends DoorsNLocksSubsystem {
      @Override
      public void onEvent(AddressableEvent event, SubsystemContext<DoorsNLocksSubsystemModel> context) {
      }
   }

   private static class MutableClock extends Clock {
      private long millis;

      MutableClock(long millis) {
         this.millis = millis;
      }

      void set(long millis) {
         this.millis = millis;
      }

      @Override
      public long millis() {
         return millis;
      }

      @Override
      public Instant instant() {
         return Instant.ofEpochMilli(millis);
      }

      @Override
      public ZoneId getZone() {
         return ZoneOffset.UTC;
      }

      @Override
      public Clock withZone(ZoneId zone) {
         return this;
      }
   }
}
