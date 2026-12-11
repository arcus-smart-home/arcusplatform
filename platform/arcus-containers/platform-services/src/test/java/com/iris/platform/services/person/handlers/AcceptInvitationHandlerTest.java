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
package com.iris.platform.services.person.handlers;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.easymock.Capture;
import org.easymock.EasyMock;
import org.junit.Test;

import com.datastax.oss.driver.api.core.DefaultConsistencyLevel;
import com.datastax.oss.driver.api.core.DriverTimeoutException;
import com.datastax.oss.driver.api.core.servererrors.DefaultWriteType;
import com.datastax.oss.driver.api.core.servererrors.ServerError;
import com.datastax.oss.driver.api.core.servererrors.UnavailableException;
import com.datastax.oss.driver.api.core.servererrors.WriteTimeoutException;
import com.google.inject.Inject;
import com.iris.capability.attribute.transform.AttributeMapTransformModule;
import com.iris.capability.attribute.transform.BeanAttributesTransformer;
import com.iris.core.dao.AuthorizationGrantDAO;
import com.iris.core.dao.InvitationDAO;
import com.iris.core.dao.PlaceDAO;
import com.iris.core.messaging.memory.InMemoryMessageModule;
import com.iris.core.messaging.memory.InMemoryPlatformMessageBus;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.PersonCapability;
import com.iris.messages.errors.ErrorEventException;
import com.iris.messages.errors.Errors;
import com.iris.messages.model.Person;
import com.iris.messages.model.Place;
import com.iris.messages.type.Invitation;
import com.iris.security.authz.AuthorizationGrant;
import com.iris.test.IrisMockTestCase;
import com.iris.test.Mocks;
import com.iris.test.Modules;

/**
 * person:AcceptInvitation lets a logged-in person in once per invitation, and only while the
 * person who sent the invitation still has access to the place. The DAO mocks fail on any call
 * they don't expect, and the refusal tests expect no writes, so a refused request that saved a
 * grant or an acceptance fails the test. Only the request that claims the invitation may grant
 * access, so the tests that expect a grant expect exactly one claim.
 */
@Mocks({InvitationDAO.class, PlaceDAO.class, AuthorizationGrantDAO.class})
@Modules({InMemoryMessageModule.class, AttributeMapTransformModule.class})
public class AcceptInvitationHandlerTest extends IrisMockTestCase {
   private static final String CODE = "abc123";
   private static final String INVITEE_EMAIL = "invitee@example.com";

   @Inject private InvitationDAO invitationDao;
   @Inject private PlaceDAO placeDao;
   @Inject private AuthorizationGrantDAO grantDao;
   @Inject private BeanAttributesTransformer<Person> personTransformer;
   @Inject private InMemoryPlatformMessageBus bus;

   private AcceptInvitationHandler handler;
   private Place place;
   private Person person;
   private UUID inviterId;
   private Invitation invite;

   @Override
   public void setUp() throws Exception {
      super.setUp();
      handler = new AcceptInvitationHandler(invitationDao, placeDao, grantDao, personTransformer, bus);

      place = new Place();
      place.setId(UUID.randomUUID());
      place.setAccount(UUID.randomUUID());
      place.setName("Test Place");
      place.setPopulation("general");

      person = new Person();
      person.setId(UUID.randomUUID());
      person.setEmail("someone@example.com");
      person.setHasLogin(true);

      inviterId = UUID.randomUUID();

      invite = new Invitation();
      invite.setCode(CODE);
      invite.setPlaceId(place.getId().toString());
      invite.setInviteeEmail(INVITEE_EMAIL);
      invite.setInviteeFirstName("Invitee");
      invite.setInviteeLastName("Person");
      invite.setInvitorId(inviterId.toString());
      invite.setPlaceOwnerId(inviterId.toString());
      invite.setCreated(new Date());
   }

   @Override
   public void tearDown() throws Exception {
      verify();
      super.tearDown();
   }

   @Test
   public void testAcceptsWhileInviterHasAccess() throws Exception {
      expectFindAndPlace();
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(Collections.emptyList());
      EasyMock.expect(grantDao.findForEntity(inviterId)).andReturn(grantAt(inviterId, place.getId())).anyTimes();
      EasyMock.expect(invitationDao.claim(invite, person.getId())).andReturn(new Date());
      Capture<AuthorizationGrant> grant = EasyMock.newCapture();
      grantDao.save(EasyMock.capture(grant));
      EasyMock.expectLastCall();
      replay();

      MessageBody response = handler.handleRequest(person, request(person));

      assertEquals(PersonCapability.AcceptInvitationResponse.instance(), response);
      assertEquals(person.getId(), grant.getValue().getEntityId());
      assertEquals(place.getId(), grant.getValue().getPlaceId());
   }

   @Test
   public void testSecondAcceptOfOneCodeIsRefused() throws Exception {
      // two logins accept one code. the second reads the invitation as pending too, as it would if
      // it read it before the first claimed it, so only the claim can refuse it
      Person other = otherPerson();
      EasyMock.expect(invitationDao.find(CODE)).andReturn(invite).times(2);
      EasyMock.expect(placeDao.findById(place.getId())).andReturn(place).times(2);
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(Collections.emptyList());
      EasyMock.expect(grantDao.findForEntity(other.getId())).andReturn(Collections.emptyList());
      EasyMock.expect(grantDao.findForEntity(inviterId)).andReturn(grantAt(inviterId, place.getId())).anyTimes();
      AtomicBoolean claimed = new AtomicBoolean();
      EasyMock.expect(invitationDao.claim(EasyMock.same(invite), EasyMock.anyObject(UUID.class)))
            .andAnswer(() -> claimed.compareAndSet(false, true) ? new Date() : null)
            .times(2);
      Capture<AuthorizationGrant> grant = EasyMock.newCapture();
      grantDao.save(EasyMock.capture(grant));
      EasyMock.expectLastCall();
      replay();

      handler.handleRequest(person, request(person));
      bus.getMessageQueue().clear();

      assertRefused(other, Errors.CODE_INVALID_REQUEST);
      assertEquals(person.getId(), grant.getValue().getEntityId());
   }

   @Test
   public void testConcurrentAcceptsOfOneCodeLetOnePersonIn() throws Exception {
      Person other = otherPerson();
      EasyMock.expect(placeDao.findById(place.getId())).andReturn(place).times(2);
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(Collections.emptyList());
      EasyMock.expect(grantDao.findForEntity(other.getId())).andReturn(Collections.emptyList());
      EasyMock.expect(grantDao.findForEntity(inviterId)).andReturn(grantAt(inviterId, place.getId())).anyTimes();
      grantDao.save(EasyMock.anyObject(AuthorizationGrant.class));
      EasyMock.expectLastCall();
      replay();
      // both requests read the invitation before either claims it
      AcceptInvitationHandler handler = new AcceptInvitationHandler(new ClaimOnce(invite, 2), placeDao, grantDao, personTransformer, bus);

      List<Throwable> refusals = runTogether(
            () -> handler.handleRequest(person, request(person)),
            () -> handler.handleRequest(other, request(other)));

      assertEquals(refusals.toString(), 1, refusals.size());
      assertEquals(Errors.CODE_INVALID_REQUEST, ((ErrorEventException) refusals.get(0)).getCode());
   }

   @Test
   public void testRefusesWhenTheInvitationIsGoneBeforeTheClaim() throws Exception {
      // cancelled after it was read: the claim's condition fails rather than writing it back
      expectFindAndPlace();
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(Collections.emptyList());
      EasyMock.expect(grantDao.findForEntity(inviterId)).andReturn(grantAt(inviterId, place.getId())).anyTimes();
      EasyMock.expect(invitationDao.claim(invite, person.getId())).andReturn(null);
      replay();

      assertRefused(Errors.CODE_INVALID_REQUEST);
   }

   @Test
   public void testPutsTheInvitationBackWhenTheGrantFailsBeforeWriting() throws Exception {
      IllegalStateException failure = new IllegalStateException("a check before the write");
      Date claimed = expectGrantToFail(failure);
      EasyMock.expect(invitationDao.unclaim(invite, claimed)).andReturn(true);
      replay();

      assertFailsWith(failure);
   }

   @Test
   public void testPutsTheInvitationBackWhenNoReplicaCouldTakeTheGrant() throws Exception {
      // the coordinator refuses an unavailable write before writing anything
      UnavailableException failure = new UnavailableException(null, DefaultConsistencyLevel.LOCAL_QUORUM, 2, 1);
      Date claimed = expectGrantToFail(failure);
      EasyMock.expect(invitationDao.unclaim(invite, claimed)).andReturn(true);
      replay();

      assertFailsWith(failure);
   }

   @Test
   public void testKeepsTheInvitationUsedWhenTheGrantBatchTimesOut() throws Exception {
      // the grant is in the batchlog and will be replayed, so a read now could miss it: no read,
      // and no unclaim
      WriteTimeoutException failure = new WriteTimeoutException(null, DefaultConsistencyLevel.LOCAL_QUORUM, 1, 2, DefaultWriteType.BATCH);
      expectGrantToFail(failure);
      replay();

      assertFailsWith(failure);
   }

   @Test
   public void testKeepsTheInvitationUsedWhenTheDriverGivesUpOnTheGrant() throws Exception {
      // the request may still reach Cassandra and be written
      DriverTimeoutException failure = new DriverTimeoutException("Query timed out after PT12S");
      expectGrantToFail(failure);
      replay();

      assertFailsWith(failure);
   }

   @Test
   public void testKeepsTheInvitationUsedWhenAFailureThatDoesntSayFindsTheGrant() throws Exception {
      ServerError failure = new ServerError(null, "unexpected");
      expectGrantToFail(failure);
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grantAt(person.getId(), place.getId()));
      // no unclaim: the person has access, so putting it back would let a second person in
      replay();

      assertFailsWith(failure);
   }

   @Test
   public void testPutsTheInvitationBackWhenAFailureThatDoesntSayFindsNoGrant() throws Exception {
      ServerError failure = new ServerError(null, "unexpected");
      Date claimed = expectGrantToFail(failure);
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(Collections.emptyList());
      EasyMock.expect(invitationDao.unclaim(invite, claimed)).andReturn(true);
      replay();

      assertFailsWith(failure);
   }

   /** Expects everything up to a grant save that throws the given failure, and returns the claim time. */
   private Date expectGrantToFail(RuntimeException failure) {
      expectFindAndPlace();
      // read once before the grant. a test that expects another read after the failure adds it
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(Collections.emptyList());
      EasyMock.expect(grantDao.findForEntity(inviterId)).andReturn(grantAt(inviterId, place.getId())).anyTimes();
      Date claimed = new Date();
      EasyMock.expect(invitationDao.claim(invite, person.getId())).andReturn(claimed);
      grantDao.save(EasyMock.anyObject(AuthorizationGrant.class));
      EasyMock.expectLastCall().andThrow(failure);
      return claimed;
   }

   private void assertFailsWith(RuntimeException failure) {
      try {
         handler.handleRequest(person, request(person));
         fail("expected the request to fail");
      }
      catch(RuntimeException e) {
         assertSame(failure, e);
      }
      assertNull(bus.poll());
   }

   @Test
   public void testIgnoresCaseAndSpacesInTheInviteeEmail() throws Exception {
      // the web app's accept-code form sends the email as typed
      expectFindAndPlace();
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(Collections.emptyList());
      EasyMock.expect(grantDao.findForEntity(inviterId)).andReturn(grantAt(inviterId, place.getId())).anyTimes();
      EasyMock.expect(invitationDao.claim(invite, person.getId())).andReturn(new Date());
      grantDao.save(EasyMock.anyObject(AuthorizationGrant.class));
      EasyMock.expectLastCall();
      replay();

      MessageBody body = PersonCapability.AcceptInvitationRequest.builder()
            .withCode(CODE)
            .withInviteeEmail(" Invitee@Example.COM ")
            .build();
      MessageBody response = handler.handleRequest(person, PlatformMessage.buildMessage(body, Address.fromString(person.getAddress()), Address.fromString(person.getAddress())).isRequestMessage(true).create());

      assertEquals(PersonCapability.AcceptInvitationResponse.instance(), response);
   }

   @Test
   public void testAcceptsWhenAlreadyAtThePlaceThoughTheInviterWasRemoved() throws Exception {
      // the inviter's access isn't checked, nothing is granted, and the invitation leaves the lists
      expectFindAndPlace();
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grantAt(person.getId(), place.getId()));
      EasyMock.expect(grantDao.findForEntity(inviterId)).andReturn(Collections.emptyList()).anyTimes();
      EasyMock.expect(invitationDao.claim(invite, person.getId())).andReturn(new Date());
      replay();

      MessageBody response = handler.handleRequest(person, request(person));

      assertEquals(PersonCapability.AcceptInvitationResponse.instance(), response);
      assertNull(bus.poll());
   }

   @Test
   public void testRefusesWhenInviterNoLongerHasAccess() throws Exception {
      expectFindAndPlace();
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(Collections.emptyList());
      // the inviter still has a grant, but at another place
      EasyMock.expect(grantDao.findForEntity(inviterId)).andReturn(grantAt(inviterId, UUID.randomUUID()));
      replay();

      assertRefused(Errors.CODE_INVALID_REQUEST);
   }

   @Test
   public void testRefusesAcceptedInvitation() throws Exception {
      invite.setAccepted(new Date());
      EasyMock.expect(invitationDao.find(CODE)).andReturn(invite);
      replay();

      assertRefused(Errors.CODE_INVALID_REQUEST);
   }

   private void assertRefused(String code) {
      assertRefused(person, code);
   }

   private void assertRefused(Person who, String code) {
      try {
         handler.handleRequest(who, request(who));
         fail("expected the request to be refused with " + code);
      }
      catch(ErrorEventException e) {
         assertEquals(code, e.getCode());
      }
      assertNull(bus.poll());
   }

   private PlatformMessage request(Person who) {
      MessageBody body = PersonCapability.AcceptInvitationRequest.builder()
            .withCode(CODE)
            .withInviteeEmail(INVITEE_EMAIL)
            .build();
      return PlatformMessage.buildMessage(body, Address.fromString(who.getAddress()), Address.fromString(who.getAddress())).isRequestMessage(true).create();
   }

   private Person otherPerson() {
      Person other = new Person();
      other.setId(UUID.randomUUID());
      other.setEmail("someone.else@example.com");
      other.setHasLogin(true);
      return other;
   }

   @SafeVarargs
   private static List<Throwable> runTogether(Callable<?>... requests) throws Exception {
      ExecutorService executor = Executors.newFixedThreadPool(requests.length);
      try {
         List<Future<?>> results = new ArrayList<>();
         for(Callable<?> request : requests) {
            results.add(executor.submit(request));
         }
         List<Throwable> refusals = new ArrayList<>();
         for(Future<?> result : results) {
            try {
               result.get(30, TimeUnit.SECONDS);
            }
            catch(ExecutionException e) {
               refusals.add(e.getCause());
            }
         }
         return refusals;
      }
      finally {
         executor.shutdownNow();
      }
   }

   /**
    * An invitation DAO that holds every find until the given number of callers have read the
    * invitation, then lets one claim it, as the conditional write in Cassandra does.
    */
   private static class ClaimOnce implements InvitationDAO {
      private final Invitation invite;
      private final CyclicBarrier allRead;
      private Date accepted;

      ClaimOnce(Invitation invite, int readers) {
         this.invite = invite;
         this.allRead = new CyclicBarrier(readers);
      }

      @Override
      public Invitation find(String code) {
         try {
            allRead.await(30, TimeUnit.SECONDS);
         }
         catch(Exception e) {
            throw new IllegalStateException(e);
         }
         return new Invitation(invite.toMap());
      }

      @Override
      public synchronized Date claim(Invitation invitation, UUID inviteeId) {
         if(accepted != null) {
            return null;
         }
         accepted = new Date();
         return accepted;
      }

      @Override
      public synchronized boolean unclaim(Invitation invitation, Date claimed) {
         if(!claimed.equals(accepted)) {
            return false;
         }
         accepted = null;
         return true;
      }

      @Override public Invitation insert(Invitation invitation) { throw new UnsupportedOperationException(); }
      @Override public void reject(String code, String reason) { throw new UnsupportedOperationException(); }
      @Override public List<Invitation> pendingForInvitee(UUID inviteeId) { return Collections.emptyList(); }
      @Override public List<Invitation> listForPlace(UUID placeId) { return Collections.emptyList(); }
      @Override public void cancel(Invitation invitation) { throw new UnsupportedOperationException(); }
   }

   private void expectFindAndPlace() {
      EasyMock.expect(invitationDao.find(CODE)).andReturn(invite);
      EasyMock.expect(placeDao.findById(place.getId())).andReturn(place);
   }

   private static List<AuthorizationGrant> grantAt(UUID entity, UUID placeId) {
      AuthorizationGrant grant = new AuthorizationGrant();
      grant.setEntityId(entity);
      grant.setPlaceId(placeId);
      grant.addPermissions("*:*:*");
      return Arrays.asList(grant);
   }
}
