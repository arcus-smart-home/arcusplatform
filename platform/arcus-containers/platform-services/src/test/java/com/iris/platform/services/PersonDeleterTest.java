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
package com.iris.platform.services;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.easymock.EasyMock;
import org.easymock.IMocksControl;
import org.junit.Before;
import org.junit.Test;

import com.codahale.metrics.Counter;
import com.datastax.oss.driver.api.core.DriverTimeoutException;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.iris.core.dao.AccountDAO;
import com.iris.core.dao.AuthorizationGrantDAO;
import com.iris.core.dao.PersonDAO;
import com.iris.core.dao.PlaceDAO;
import com.iris.core.dao.PreferencesDAO;
import com.iris.core.messaging.memory.InMemoryPlatformMessageBus;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.NotificationCapability;
import com.iris.messages.capability.PersonCapability;
import com.iris.messages.errors.ErrorEventException;
import com.iris.messages.errors.Errors;
import com.iris.messages.model.Account;
import com.iris.messages.model.Person;
import com.iris.messages.model.Place;
import com.iris.metrics.IrisMetrics;
import com.iris.population.PlacePopulationCacheManager;
import com.iris.security.authz.AuthorizationGrant;

/**
 * Whether a removal takes a person's last place, and so deletes them, is decided from their grants as
 * they are once this place's grant is gone, not from a list read earlier.
 *
 * The grant and person DAOs share one strict control, so their calls must come in the order recorded.
 * Two orders matter: the grants are read again only after this place's grant is removed, and a deleted
 * person's grants are swept only after the person is deleted.  Once the person is deleted, a failed
 * sweep no longer fails the removal.
 *
 * A removal that stops part way, after this place's grant is gone, can be tried again: the retry
 * finishes it if the person still has a pin here, or, without a login, has this as their place.
 * Anyone else without a grant here is not found.  When the person keeps other places, the pin here is
 * cleared only after the emails and events, so a failure in those leaves the retry its signal.  A
 * retry deletes only a person without a login: someone with a login and no grants left keeps the
 * login, and the retry finishes the rest as for a place that wasn't their last.
 */
public class PersonDeleterTest {

   private IMocksControl daos;
   private AuthorizationGrantDAO grantDao;
   private PersonDAO personDao;
   private PreferencesDAO preferencesDao;
   private InMemoryPlatformMessageBus bus;
   private PersonDeleter deleter;

   private Account account;
   private Place placeA;
   private Place placeB;
   private Place placeC;
   private Place placeD;
   private Person person;

   @Before
   public void setUp() throws Exception {
      account = new Account();
      account.setId(UUID.randomUUID());
      account.setOwner(UUID.randomUUID());
      placeA = place(account);
      placeB = place(account);
      placeC = place(account);
      placeD = place(account);

      person = new Person();
      person.setId(UUID.randomUUID());
      person.setHasLogin(true);
      person.setOwner(false);

      daos = EasyMock.createStrictControl();
      grantDao = daos.createMock(AuthorizationGrantDAO.class);
      personDao = daos.createMock(PersonDAO.class);
      preferencesDao = EasyMock.createMock(PreferencesDAO.class);
      AccountDAO accountDao = EasyMock.createMock(AccountDAO.class);
      EasyMock.expect(accountDao.findById(account.getId())).andReturn(account).anyTimes();
      PlacePopulationCacheManager populationCacheMgr = EasyMock.createMock(PlacePopulationCacheManager.class);
      EasyMock.expect(populationCacheMgr.getPopulationByPlaceId(EasyMock.anyObject(UUID.class))).andReturn("general").anyTimes();
      EasyMock.replay(accountDao, populationCacheMgr);
      bus = new InMemoryPlatformMessageBus();

      deleter = new PersonDeleter(accountDao, personDao, EasyMock.createMock(PlaceDAO.class), grantDao, preferencesDao, bus, populationCacheMgr);
   }

   @Test
   public void testOtherPlaceRemovedMeanwhileMakesThisTheLastPlace() throws Exception {
      // read first with both places; the other place's removal finished before this one re-read
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grants(placeA, placeB));
      grantDao.removeGrant(person.getId(), placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(ImmutableList.<AuthorizationGrant>of());
      personDao.delete(person);
      grantDao.removeGrantsForEntity(person.getId());
      expectPreferencesDeleted(placeA);
      replay();

      deleter.removePersonFromPlace(placeA, person, null, false);

      verify();
      assertEquals(Arrays.asList(Capability.EVENT_DELETED), sentTypes());
   }

   @Test
   public void testPlaceGainedMeanwhileKeepsThePerson() throws Exception {
      // read first with only this place; they accepted an invitation to another before the re-read
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grants(placeA));
      grantDao.removeGrant(person.getId(), placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grants(placeB));
      expectPreferencesDeleted(placeA);
      replay();

      deleter.removePersonFromPlace(placeA, person, null, false);

      verify();
      assertEquals(Arrays.asList(PersonCapability.AuthorizationRemovedEvent.NAME, Capability.EVENT_DELETED), sentTypes());
   }

   @Test
   public void testThisPlaceStillInTheReReadIsNotCountedAsAnotherPlace() throws Exception {
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grants(placeA));
      grantDao.removeGrant(person.getId(), placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grants(placeA));
      personDao.delete(person);
      grantDao.removeGrantsForEntity(person.getId());
      expectPreferencesDeleted(placeA);
      replay();

      deleter.removePersonFromPlace(placeA, person, null, false);

      verify();
      assertEquals(Arrays.asList(Capability.EVENT_DELETED), sentTypes());
   }

   @Test
   public void testThePinChangeGoesToThePlacesTheyHaveNowAndTheOneTheyLeft() throws Exception {
      // they had A, B and D; by the re-read D was removed and C added
      person.setPinAtPlace(placeA.getId(), "1111");
      person.setPinAtPlace(placeB.getId(), "2222");
      Person withoutPin = person.copy();
      withoutPin.clearPin(placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grants(placeA, placeB, placeD));
      grantDao.removeGrant(person.getId(), placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grants(placeB, placeC));
      EasyMock.expect(personDao.deletePinAtPlace(person, placeA.getId())).andReturn(withoutPin);
      expectPreferencesDeleted(placeA);
      replay();

      deleter.removePersonFromPlace(placeA, person, null, false);

      verify();
      List<PlatformMessage> sent = sent();
      Set<UUID> told = new LinkedHashSet<>();
      for(PlatformMessage message : sent) {
         if(Capability.EVENT_VALUE_CHANGE.equals(message.getMessageType())) {
            assertEquals(ImmutableSet.of(placeB.getId().toString()), ImmutableSet.copyOf((Iterable<?>) message.getValue().getAttributes().get(PersonCapability.ATTR_PLACESWITHPIN)));
            told.add(UUID.fromString(message.getPlaceId()));
         }
      }
      // not D, which they no longer have
      assertEquals(ImmutableSet.of(placeB.getId(), placeC.getId(), placeA.getId()), told);
      assertEquals(5, sent.size());
   }

   @Test
   public void testTheReReadMustComeAfterTheGrantIsRemoved() throws Exception {
      // Read again before removing this place's grant, two removals from a person's last two places
      // could each still see the other place, and neither would delete the person.  Recorded in that
      // order, the deleter must be refused, or the tests above would not catch it.
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grants(placeA, placeB));
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grants(placeB));
      grantDao.removeGrant(person.getId(), placeA.getId());
      expectPreferencesDeleted(placeA);
      replay();

      assertRefused("AuthorizationGrantDAO.removeGrant");
   }

   @Test
   public void testTheSweepMustComeAfterTheDelete() throws Exception {
      // Swept before the delete, a grant written between the sweep and the delete would be left for a
      // person who no longer exists.  Recorded in that order, the deleter must be refused.
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grants(placeA));
      grantDao.removeGrant(person.getId(), placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(ImmutableList.<AuthorizationGrant>of());
      grantDao.removeGrantsForEntity(person.getId());
      personDao.delete(person);
      expectPreferencesDeleted(placeA);
      replay();

      assertRefused("PersonDAO.delete");
   }

   @Test
   public void testASweepFailureAfterTheDeleteStillBootsTheirSessions() throws Exception {
      // the person is gone, so the removal can't be tried again: the failure is counted, and the
      // deleted event that closes their sessions still goes out
      long failuresBefore = sweepFailures();
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grants(placeA));
      grantDao.removeGrant(person.getId(), placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(ImmutableList.<AuthorizationGrant>of());
      personDao.delete(person);
      grantDao.removeGrantsForEntity(person.getId());
      EasyMock.expectLastCall().andThrow(new DriverTimeoutException("Query timed out after PT2S"));
      expectPreferencesDeleted(placeA);
      replay();

      deleter.removePersonFromPlace(placeA, person, null, false);

      verify();
      List<PlatformMessage> sent = sent();
      assertEquals(1, sent.size());
      assertEquals(Capability.EVENT_DELETED, sent.get(0).getMessageType());
      assertEquals(Boolean.TRUE, sent.get(0).getValue().getAttributes().get("bootSession"));
      assertEquals(failuresBefore + 1, sweepFailures());
   }

   @Test
   public void testAFailureBeforeThePersonIsDeletedStillFailsTheRemoval() throws Exception {
      long failuresBefore = sweepFailures();
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grants(placeA));
      grantDao.removeGrant(person.getId(), placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(ImmutableList.<AuthorizationGrant>of());
      personDao.delete(person);
      EasyMock.expectLastCall().andThrow(new DriverTimeoutException("Query timed out after PT2S"));
      expectPreferencesDeleted(placeA);
      replay();

      try {
         deleter.removePersonFromPlace(placeA, person, null, false);
         fail("expected the delete's failure to fail the removal");
      }
      catch(DriverTimeoutException expected) {
         // no sweep, no events
      }

      verify();
      assertEquals(Collections.emptyList(), sent());
      assertEquals(failuresBefore, sweepFailures());
   }

   @Test
   public void testARetryAfterAFailedReReadFinishesTheRemoval() throws Exception {
      // the first attempt removed this place's grant and then failed; the pin they still have here
      // says they were here, so the retry carries on instead of answering not found
      person.setPinAtPlace(placeA.getId(), "1111");
      Person withoutPin = person.copy();
      withoutPin.clearPin(placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grants(placeA, placeB));
      grantDao.removeGrant(person.getId(), placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andThrow(new DriverTimeoutException("Query timed out after PT2S"));
      // the retry
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grants(placeB));
      grantDao.removeGrant(person.getId(), placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grants(placeB));
      EasyMock.expect(personDao.deletePinAtPlace(person, placeA.getId())).andReturn(withoutPin);
      expectPreferencesDeleted(placeA, 2);
      replay();

      try {
         deleter.removePersonFromPlace(placeA, person, null, false);
         fail("expected the re-read's failure to fail the removal");
      }
      catch(DriverTimeoutException expected) {
         assertEquals(Collections.emptyList(), sent());
      }
      deleter.removePersonFromPlace(placeA, person, null, false);

      verify();
      List<PlatformMessage> sent = sent();
      assertEquals(Arrays.asList(PersonCapability.AuthorizationRemovedEvent.NAME, Capability.EVENT_DELETED, Capability.EVENT_VALUE_CHANGE, Capability.EVENT_VALUE_CHANGE), types(sent));
      // their sessions reload their grants, and lose this place
      assertEquals(placeA.getId().toString(), sent.get(0).getPlaceId());
      assertEquals(placeA.getId().toString(), sent.get(1).getPlaceId());
      assertEquals(Boolean.FALSE, sent.get(1).getValue().getAttributes().get("bootSession"));
      // the pin change goes to the place they still have and the one they left
      assertEquals(placeB.getId().toString(), sent.get(2).getPlaceId());
      assertEquals(placeA.getId().toString(), sent.get(3).getPlaceId());
   }

   @Test
   public void testARetryAfterAFailedNotificationSendsTheEvents() throws Exception {
      // Removed by someone else, whose lookup for the emails fails after this place's grant is gone.
      // The pin here is the only thing left that says they were here, so it must still be there for
      // the retry, which sends the emails and events and only then clears it.
      Person actor = new Person();
      actor.setId(UUID.randomUUID());
      Address actorAddress = Address.fromString(actor.getAddress());
      person.setPinAtPlace(placeA.getId(), "1111");
      Person withoutPin = person.copy();
      withoutPin.clearPin(placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grants(placeA, placeB));
      grantDao.removeGrant(person.getId(), placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grants(placeB));
      EasyMock.expect(personDao.findByAddress(actorAddress)).andThrow(new DriverTimeoutException("Query timed out after PT2S"));
      // the retry
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grants(placeB));
      grantDao.removeGrant(person.getId(), placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grants(placeB));
      EasyMock.expect(personDao.findByAddress(actorAddress)).andReturn(actor);
      EasyMock.expect(personDao.deletePinAtPlace(person, placeA.getId())).andReturn(withoutPin);
      expectPreferencesDeleted(placeA, 2);
      replay();

      try {
         deleter.removePersonFromPlace(placeA, person, actorAddress, true);
         fail("expected the actor lookup's failure to fail the removal");
      }
      catch(DriverTimeoutException expected) {
         assertEquals(Collections.emptyList(), sent());
      }
      deleter.removePersonFromPlace(placeA, person, actorAddress, true);

      verify();
      List<PlatformMessage> sent = sent();
      // an email to the person who removed them and one to the account owner, then the events, then
      // the pin change to the place they still have and the one they left
      assertEquals(Arrays.asList(
            NotificationCapability.NotifyRequest.NAME, NotificationCapability.NotifyRequest.NAME,
            PersonCapability.AuthorizationRemovedEvent.NAME, Capability.EVENT_DELETED,
            Capability.EVENT_VALUE_CHANGE, Capability.EVENT_VALUE_CHANGE
      ), types(sent));
      assertEquals(Boolean.FALSE, sent.get(3).getValue().getAttributes().get("bootSession"));
      assertEquals(placeB.getId().toString(), sent.get(4).getPlaceId());
      assertEquals(placeA.getId().toString(), sent.get(5).getPlaceId());
   }

   @Test
   public void testARetryAfterAFailedDeleteKeepsSomeoneWithALogin() throws Exception {
      // The retry can't tell this from someone who lost their grants another way and kept their login,
      // so it keeps the login and finishes the rest as for a place that wasn't their last
      person.setPinAtPlace(placeA.getId(), "1111");
      Person withoutPin = person.copy();
      withoutPin.clearPin(placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grants(placeA));
      grantDao.removeGrant(person.getId(), placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(ImmutableList.<AuthorizationGrant>of());
      personDao.delete(person);
      EasyMock.expectLastCall().andThrow(new DriverTimeoutException("Query timed out after PT2S"));
      // the retry: no delete and no sweep
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(ImmutableList.<AuthorizationGrant>of());
      grantDao.removeGrant(person.getId(), placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(ImmutableList.<AuthorizationGrant>of());
      EasyMock.expect(personDao.deletePinAtPlace(person, placeA.getId())).andReturn(withoutPin);
      expectPreferencesDeleted(placeA, 2);
      replay();

      try {
         deleter.removePersonFromPlace(placeA, person, null, false);
         fail("expected the delete's failure to fail the removal");
      }
      catch(DriverTimeoutException expected) {
         assertEquals(Collections.emptyList(), sent());
      }
      deleter.removePersonFromPlace(placeA, person, null, false);

      verify();
      assertRemovedButKept(placeA);
   }

   @Test
   public void testALeftoverPinDoesNotLetARemovalDeleteALogin() throws Exception {
      // An account owner who closed their account but kept their login has no grants.  A pin left at a
      // place they used to be a guest at makes a removal from there look like a retry, which must not
      // delete their login.
      person.setPinAtPlace(placeA.getId(), "1111");
      Person withoutPin = person.copy();
      withoutPin.clearPin(placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(ImmutableList.<AuthorizationGrant>of());
      grantDao.removeGrant(person.getId(), placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(ImmutableList.<AuthorizationGrant>of());
      EasyMock.expect(personDao.deletePinAtPlace(person, placeA.getId())).andReturn(withoutPin);
      expectPreferencesDeleted(placeA);
      replay();

      deleter.removePersonFromPlace(placeA, person, null, false);

      verify();
      assertRemovedButKept(placeA);
   }

   @Test
   public void testARetryAfterAFailedDeleteDeletesSomeoneWithoutALogin() throws Exception {
      person.setHasLogin(false);
      person.setCurrPlace(placeA.getId());
      person.setPinAtPlace(placeA.getId(), "1111");
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grants(placeA));
      grantDao.removeGrant(person.getId(), placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(ImmutableList.<AuthorizationGrant>of());
      personDao.delete(person);
      EasyMock.expectLastCall().andThrow(new DriverTimeoutException("Query timed out after PT2S"));
      // the retry: no grants anywhere now, so this is still their last place
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(ImmutableList.<AuthorizationGrant>of());
      grantDao.removeGrant(person.getId(), placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(ImmutableList.<AuthorizationGrant>of());
      personDao.delete(person);
      grantDao.removeGrantsForEntity(person.getId());
      expectPreferencesDeleted(placeA, 2);
      replay();

      try {
         deleter.removePersonFromPlace(placeA, person, null, false);
         fail("expected the delete's failure to fail the removal");
      }
      catch(DriverTimeoutException expected) {
         assertEquals(Collections.emptyList(), sent());
      }
      deleter.removePersonFromPlace(placeA, person, null, false);

      verify();
      assertBootedFrom(placeA);
   }

   @Test
   public void testARetryForSomeoneWithoutALoginFinishesTheirLastPlace() throws Exception {
      // no pin: their current place says they were here
      person.setHasLogin(false);
      person.setCurrPlace(placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grants(placeA));
      grantDao.removeGrant(person.getId(), placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andThrow(new DriverTimeoutException("Query timed out after PT2S"));
      // the retry
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(ImmutableList.<AuthorizationGrant>of());
      grantDao.removeGrant(person.getId(), placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(ImmutableList.<AuthorizationGrant>of());
      personDao.delete(person);
      grantDao.removeGrantsForEntity(person.getId());
      expectPreferencesDeleted(placeA, 2);
      replay();

      try {
         deleter.removePersonFromPlace(placeA, person, null, false);
         fail("expected the re-read's failure to fail the removal");
      }
      catch(DriverTimeoutException expected) {
         assertEquals(Collections.emptyList(), sent());
      }
      deleter.removePersonFromPlace(placeA, person, null, false);

      verify();
      assertBootedFrom(placeA);
   }

   @Test
   public void testSomeoneWhoWasNeverHereIsNotFound() throws Exception {
      // a pin at another place, and a current place here, which doesn't count for someone with a login
      person.setPinAtPlace(placeB.getId(), "2222");
      person.setCurrPlace(placeA.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grants(placeB));
      replay();

      assertNotFound();
   }

   @Test
   public void testSomeoneWithNoGrantsAnywhereIsNotFoundWithoutASignalForThisPlace() throws Exception {
      // existing is not enough: removing them would delete them
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(ImmutableList.<AuthorizationGrant>of());
      replay();

      assertNotFound();
   }

   @Test
   public void testSomeoneWithoutALoginFromAnotherPlaceIsNotFound() throws Exception {
      person.setHasLogin(false);
      person.setCurrPlace(placeB.getId());
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(ImmutableList.<AuthorizationGrant>of());
      replay();

      assertNotFound();
   }

   // nothing is removed or sent: the strict control and the preferences mock fail any other call
   private void assertNotFound() {
      try {
         deleter.removePersonFromPlace(placeA, person, null, false);
         fail("expected not found");
      }
      catch(ErrorEventException e) {
         assertEquals(Errors.CODE_NOT_FOUND, e.getCode());
      }
      verify();
      assertEquals(Collections.emptyList(), sent());
   }

   // the steps for a place that wasn't their last: their sessions reload their grants and lose this
   // place but aren't closed, and this place is told they no longer have a pin there
   private void assertRemovedButKept(Place place) {
      List<PlatformMessage> sent = sent();
      assertEquals(Arrays.asList(PersonCapability.AuthorizationRemovedEvent.NAME, Capability.EVENT_DELETED, Capability.EVENT_VALUE_CHANGE), types(sent));
      for(PlatformMessage message : sent) {
         assertEquals(place.getId().toString(), message.getPlaceId());
      }
      assertEquals(Boolean.FALSE, sent.get(1).getValue().getAttributes().get("bootSession"));
      assertEquals(ImmutableSet.of(), ImmutableSet.copyOf((Iterable<?>) sent.get(2).getValue().getAttributes().get(PersonCapability.ATTR_PLACESWITHPIN)));
   }

   private void assertBootedFrom(Place place) {
      List<PlatformMessage> sent = sent();
      assertEquals(1, sent.size());
      assertEquals(Capability.EVENT_DELETED, sent.get(0).getMessageType());
      assertEquals(place.getId().toString(), sent.get(0).getPlaceId());
      assertEquals(Boolean.TRUE, sent.get(0).getValue().getAttributes().get("bootSession"));
   }

   // 0 until the sweep's class is first loaded and registers the counter
   private static long sweepFailures() {
      Counter counter = IrisMetrics.registry().getCounters().get("service.platform.person.grantsweep.failed");
      return counter == null ? 0 : counter.getCount();
   }

   private void assertRefused(String call) {
      try {
         deleter.removePersonFromPlace(placeA, person, null, false);
      }
      catch(AssertionError e) {
         // "Unexpected method call EasyMock for interface ... -> AuthorizationGrantDAO.removeGrant(...)"
         String unexpected = e.getMessage().trim().split("\n")[0];
         assertTrue(e.getMessage(), unexpected.startsWith("Unexpected method call ") && unexpected.contains("-> " + call + "("));
         return;
      }
      fail("expected " + call + " to come out of order");
   }

   private void expectPreferencesDeleted(Place place) {
      expectPreferencesDeleted(place, 1);
   }

   private void expectPreferencesDeleted(Place place, int times) {
      preferencesDao.delete(person.getId(), place.getId());
      EasyMock.expectLastCall().times(times);
   }

   private void replay() {
      daos.replay();
      EasyMock.replay(preferencesDao);
   }

   private void verify() {
      daos.verify();
      EasyMock.verify(preferencesDao);
   }

   private List<PlatformMessage> sent() {
      List<PlatformMessage> sent = new ArrayList<>();
      PlatformMessage message;
      while((message = bus.poll()) != null) {
         sent.add(message);
      }
      return sent;
   }

   private List<String> sentTypes() {
      return types(sent());
   }

   private static List<String> types(List<PlatformMessage> messages) {
      List<String> types = new ArrayList<>();
      for(PlatformMessage message : messages) {
         types.add(message.getMessageType());
      }
      return types;
   }

   private List<AuthorizationGrant> grants(Place... places) {
      List<AuthorizationGrant> grants = new ArrayList<>();
      for(Place place : places) {
         AuthorizationGrant grant = new AuthorizationGrant();
         grant.setEntityId(person.getId());
         grant.setPlaceId(place.getId());
         grant.setAccountId(account.getId());
         grant.setAccountOwner(false);
         grants.add(grant);
      }
      return grants;
   }

   private static Place place(Account account) {
      Place place = new Place();
      place.setId(UUID.randomUUID());
      place.setAccount(account.getId());
      place.setPopulation("general");
      return place;
   }
}
