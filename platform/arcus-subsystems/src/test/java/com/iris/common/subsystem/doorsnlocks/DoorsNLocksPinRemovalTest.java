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
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.Test;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.iris.capability.util.Addresses;
import com.iris.common.subsystem.SubsystemUtils;
import com.iris.common.subsystem.event.SubsystemLifecycleEvent;
import com.iris.messages.MessageBody;
import com.iris.messages.address.Address;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.DoorLockCapability;
import com.iris.messages.capability.DoorsNLocksSubsystemCapability;
import com.iris.messages.capability.PersonCapability;
import com.iris.messages.event.ScheduledEvent;
import com.iris.messages.model.Model;
import com.iris.messages.type.LockAuthorizationOperation;
import com.iris.messages.type.LockAuthorizationState;
import com.iris.util.TypeMarker;

/**
 * A removed person's door code has to come off every lock, and stay tracked until the lock says it has.
 */
public class DoorsNLocksPinRemovalTest extends DoorsNLocksSubsystemTestCase {

   private String lockAddr;

   private String addPerson() {
      Map<String,Object> person = DoorsNLocksFixtures.createPersonAttributes();
      person.put(PersonCapability.ATTR_PLACESWITHPIN, ImmutableSet.of(context.getPlaceId().toString()));
      person.put(PersonCapability.ATTR_HASPIN, Boolean.TRUE);
      return addModel(person).getAddress().getRepresentation();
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

   private Map<String,String> slots(String... people) {
      ImmutableMap.Builder<String,String> slots = ImmutableMap.builder();
      for(int i = 0; i < people.length; i++) {
         slots.put(String.valueOf(i + 1), Addresses.getId(people[i]));
      }
      return slots.build();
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
      assertTrue(PinRemovals.isPending(new DoorsNLocksContextAdapter(context), lockAddr, person));
   }

   @Test
   public void testUnconfirmedRemovalIsRetriedWithBackoff() {
      String person = addPerson();
      addLock(person);
      start();
      removeModel(person);
      Date first = retryTime();
      assertBetween(first, PinRemovals.RETRY_DELAYS_MS[0]);
      clearRequests();

      subsystem.onEvent(timeout(PinRemovals.VAR_RETRY), context);

      assertDeauthorizeRequests(person);
      assertState(person, LockAuthorizationState.STATE_PENDING);
      // counted from when the retry ran
      assertEquals(first.getTime() + PinRemovals.RETRY_DELAYS_MS[1], retryTime().getTime());
   }

   @Test
   public void testConfirmationClearsTheRemoval() {
      String person = addPerson();
      addLock(person);
      start();
      removeModel(person);
      assertState(person, LockAuthorizationState.STATE_PENDING);

      subsystem.onEvent(event(personDeauthorized(person), Address.fromString(lockAddr)), context);

      assertNull(getAuthorization(person));
      assertFalse(PinRemovals.isPending(new DoorsNLocksContextAdapter(context), lockAddr, person));
      assertTimeoutCleared(PinRemovals.VAR_RETRY);
      assertContainsBroadcastEventWithAttrs(
            DoorsNLocksSubsystemCapability.PersonDeauthorizedEvent.NAME,
            ImmutableMap.<String,Object>of(DoorsNLocksSubsystemCapability.PersonDeauthorizedEvent.ATTR_PERSON, person)
      );

      // nothing left to retry
      clearRequests();
      subsystem.onEvent(new ScheduledEvent(context.model().getAddress(), System.currentTimeMillis() + PinRemovals.RETRY_DELAYS_MS[0]), context);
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
      assertTimeoutSet(PinRemovals.VAR_RETRY);
      assertNoRequests();

      subsystem.onEvent(timeout(PinRemovals.VAR_RETRY), context);
      assertDeauthorizeRequests(person);
   }

   @Test
   public void testFlaggedAfterTheLastAttempt() {
      String person = addPerson();
      addLock(person);
      start();
      removeModel(person);

      for(int attempt = 2; attempt <= PinRemovals.MAX_ATTEMPTS; attempt++) {
         clearRequests();
         subsystem.onEvent(timeout(PinRemovals.VAR_RETRY), context);
         assertDeauthorizeRequests(person);
         assertState(person, LockAuthorizationState.STATE_PENDING);
      }

      clearRequests();
      subsystem.onEvent(timeout(PinRemovals.VAR_RETRY), context);
      assertNoRequests();
      assertState(person, LockAuthorizationState.STATE_ERROR);
      assertTimeoutCleared(PinRemovals.VAR_RETRY);
      // still tracked, so a late confirmation clears it
      subsystem.onEvent(event(personDeauthorized(person), Address.fromString(lockAddr)), context);
      assertNull(getAuthorization(person));
   }

   @Test
   public void testAFailedClearIsFlaggedNotRetried() {
      String person = addPerson();
      addLock(person);
      start();
      removeModel(person);
      clearRequests();

      subsystem.onEvent(event(pinOperationFailed(person, "1", "received failure code 1"), Address.fromString(lockAddr)), context);

      assertState(person, LockAuthorizationState.STATE_ERROR);
      assertTimeoutCleared(PinRemovals.VAR_RETRY);
      assertNoRequests();
   }

   @Test
   public void testNoSlotOnTheLockCompletesTheRemoval() {
      String person = addPerson();
      addLock(person);
      start();
      removeModel(person);

      subsystem.onEvent(event(pinOperationFailed(person, "0", "No slot assigned to ${personId}"), Address.fromString(lockAddr)), context);

      assertNull(getAuthorization(person));
      assertFalse(PinRemovals.isPending(new DoorsNLocksContextAdapter(context), lockAddr, person));
   }

   @Test
   public void testAllPinsClearedCompletesTheRemoval() {
      String person = addPerson();
      String other = addPerson();
      addLock(person, other);
      start();
      removeModel(person);
      clearRequests();

      subsystem.onEvent(event(DoorLockCapability.AllPinsClearedEvent.instance(), Address.fromString(lockAddr)), context);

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
      assertState(person, LockAuthorizationState.STATE_PENDING);

      // removed before the lock answered; the driver has them in a slot by now
      updateModel(lockAddr, ImmutableMap.<String,Object>of(DoorLockCapability.ATTR_SLOTS, slots(person)));
      clearRequests();
      removeModel(person);
      assertDeauthorizeRequests(person);

      clearRequests();
      subsystem.onEvent(event(personAuthorized(person), Address.fromString(lockAddr)), context);
      assertDeauthorizeRequests(person);
      assertState(person, LockAuthorizationState.STATE_PENDING);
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

      assertFalse(PinRemovals.isPending(new DoorsNLocksContextAdapter(context), lockAddr, person));
      assertTimeoutCleared(PinRemovals.VAR_RETRY);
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
   public void testTheLockReportingItsCodesRetriesLeftoversOnly() {
      String removed = addPerson();
      String stays = addPerson();
      addLock(removed, stays);
      start();
      removeModel(removed);
      clearRequests();

      // too soon after the last request
      updateModel(lockAddr, ImmutableMap.<String,Object>of(DoorLockCapability.ATTR_SLOTS, slots(stays, removed)));
      assertNoRequests();

      backdateLastSent();
      updateModel(lockAddr, ImmutableMap.<String,Object>of(DoorLockCapability.ATTR_SLOTS, slots(removed, stays)));
      assertDeauthorizeRequests(removed);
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
   public void testStartingWithNothingPendingLeavesTheVariablesAlone() {
      String person = addPerson();
      addLock(person);

      start();

      assertNull(context.model().getAttribute("_subvars:" + PinRemovals.VAR_RETRY));
      assertNull(context.model().getAttribute("_subvars:" + PinRemovals.VAR_REMOVALS));
   }

   private void restart() {
      subsystem = new DoorsNLocksSubsystem();
      subsystem.setDelayAuthPersonInMSec(0);
      subsystem.onEvent(SubsystemLifecycleEvent.started(context.model().getAddress()), context);
   }

   private Date retryTime() {
      return SubsystemUtils.getTimeout(context, PinRemovals.VAR_RETRY).get();
   }

   private void assertBetween(Date retry, long delayMs) {
      long now = System.currentTimeMillis();
      assertTrue("retry too soon: " + retry, retry.getTime() > now + delayMs - 60000);
      assertTrue("retry too late: " + retry, retry.getTime() <= now + delayMs);
   }

   private void backdateLastSent() {
      String json = context.model().getAttribute(TypeMarker.string(), "_subvars:" + PinRemovals.VAR_REMOVALS, "null");
      context.model().setAttribute("_subvars:" + PinRemovals.VAR_REMOVALS, json.replaceAll("\"lastSent\":\\d+", "\"lastSent\":0"));
   }

   private void assertDeauthorizeRequests(String... people) {
      assertEquals(ids(people), requestedPeople(DoorLockCapability.DeauthorizePersonRequest.NAME));
   }

   private void assertAuthorizeRequests(String... people) {
      assertEquals(ids(people), requestedPeople(DoorLockCapability.AuthorizePersonRequest.NAME));
   }

   private List<String> ids(String... people) {
      List<String> ids = new ArrayList<>();
      for(String person : people) {
         ids.add(Addresses.getId(person));
      }
      return ids;
   }

   private List<String> requestedPeople(String type) {
      List<String> people = new ArrayList<>();
      for(MessageBody body : requests.getValues()) {
         if(type.equals(body.getMessageType())) {
            people.add(String.valueOf(body.getAttributes().get(DoorLockCapability.DeauthorizePersonRequest.ATTR_PERSONID)));
         }
      }
      return people;
   }

   private void assertState(String person, String state) {
      LockAuthorizationState auth = getAuthorization(person);
      assertNotNull("no entry for " + person, auth);
      assertEquals(state, auth.getState());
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

   private com.iris.messages.event.MessageReceivedEvent authorizePeople(LockAuthorizationOperation... ops) {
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
}
