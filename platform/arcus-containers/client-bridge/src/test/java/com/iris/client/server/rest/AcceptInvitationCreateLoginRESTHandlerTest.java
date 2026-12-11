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
package com.iris.client.server.rest;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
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
import com.google.common.collect.ImmutableMap;
import com.google.inject.Inject;
import com.iris.bridge.metrics.BridgeMetrics;
import com.iris.bridge.server.config.RESTHandlerConfig;
import com.iris.bridge.server.http.impl.auth.AlwaysAllow;
import com.iris.capability.attribute.transform.AttributeMapTransformModule;
import com.iris.capability.attribute.transform.BeanAttributesTransformer;
import com.iris.core.dao.AuthorizationGrantDAO;
import com.iris.core.dao.InvitationDAO;
import com.iris.core.dao.PersonDAO;
import com.iris.core.dao.PlaceDAO;
import com.iris.core.dao.exception.EmailInUseException;
import com.iris.core.messaging.memory.InMemoryMessageModule;
import com.iris.core.messaging.memory.InMemoryPlatformMessageBus;
import com.iris.messages.ClientMessage;
import com.iris.messages.MessageBody;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.PersonCapability;
import com.iris.messages.errors.ErrorEventException;
import com.iris.messages.errors.Errors;
import com.iris.messages.model.Person;
import com.iris.messages.model.Place;
import com.iris.messages.service.InvitationService;
import com.iris.messages.type.Invitation;
import com.iris.security.authz.AuthorizationGrant;
import com.iris.test.IrisMockTestCase;
import com.iris.test.Mocks;
import com.iris.test.Modules;

import io.netty.handler.codec.http.HttpResponseStatus;

/**
 * The unauthenticated accept endpoint only asks for an invitation code and its invitee email, so
 * it must let one person in per invitation, as the invitee, and only while the inviter still has
 * access. The DAO mocks fail on any call they don't expect, and the refusal tests expect no
 * writes, so a refused request that created a person, a grant or an acceptance fails the test.
 * Only the request that claims the invitation may create a login, so the tests that expect a
 * login expect exactly one claim.
 */
@Mocks({InvitationDAO.class, PersonDAO.class, PlaceDAO.class, AuthorizationGrantDAO.class, BridgeMetrics.class})
@Modules({InMemoryMessageModule.class, AttributeMapTransformModule.class})
public class AcceptInvitationCreateLoginRESTHandlerTest extends IrisMockTestCase {
   private static final String CODE = "abc123";
   private static final String INVITEE_EMAIL = "invitee@example.com";
   private static final String PASSWORD = "password1";

   @Inject private InvitationDAO invitationDao;
   @Inject private PersonDAO personDao;
   @Inject private PlaceDAO placeDao;
   @Inject private AuthorizationGrantDAO grantDao;
   @Inject private BridgeMetrics metrics;
   @Inject private BeanAttributesTransformer<Person> personTransformer;
   @Inject private InMemoryPlatformMessageBus bus;

   private AcceptInvitationCreateLoginRESTHandler handler;
   private Place place;
   private UUID inviterId;
   private Invitation invite;
   // the id the mock PersonDAO gives a created person
   private UUID newPersonId;

   @Override
   public void setUp() throws Exception {
      super.setUp();
      handler = new AcceptInvitationCreateLoginRESTHandler(new AlwaysAllow(), metrics, invitationDao, personDao, placeDao, grantDao, personTransformer, bus, new RESTHandlerConfig());

      place = new Place();
      place.setId(UUID.randomUUID());
      place.setAccount(UUID.randomUUID());
      place.setName("Test Place");
      place.setPopulation("general");

      inviterId = UUID.randomUUID();
      newPersonId = UUID.randomUUID();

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
   public void testCreatesLoginForInvitee() throws Exception {
      expectFind();
      expectInviterGrants(grantAt(inviterId, place.getId()));
      expectPlace();
      Capture<Person> created = expectCreate();
      Capture<AuthorizationGrant> grant = expectGrantSaved();
      expectClaim();
      replay();

      // the invitee email is stored lowercase, case doesn't matter
      MessageBody response = handler.doHandle(request("Invitee@Example.com", "INVITEE@example.com"));

      assertEquals(InvitationService.AcceptInvitationCreateLoginResponse.NAME, response.getMessageType());
      // the login is for the address as it was invited
      assertEquals(INVITEE_EMAIL, created.getValue().getEmail());
      assertEquals(place.getId(), grant.getValue().getPlaceId());
      assertEquals(created.getValue().getId(), grant.getValue().getEntityId());
      assertNotNull(bus.poll());
   }

   @Test
   public void testRefusesAcceptedInvitation() throws Exception {
      invite.setAccepted(new Date());
      expectFind();
      replay();

      assertRefused(Errors.CODE_INVALID_REQUEST, request(INVITEE_EMAIL, INVITEE_EMAIL));
   }

   @Test
   public void testRefusesRejectedInvitation() throws Exception {
      invite.setRejected(new Date());
      expectFind();
      replay();

      assertRefused(Errors.CODE_INVALID_REQUEST, request(INVITEE_EMAIL, INVITEE_EMAIL));
   }

   @Test
   public void testSecondAcceptOfOneCodeIsRefused() throws Exception {
      // the second request reads the invitation as pending too, as it would if it read it before
      // the first claimed it, so only the claim can refuse it
      expectFind();
      expectInviterGrants(grantAt(inviterId, place.getId()));
      expectPlace();
      expectCreate();
      expectGrantSaved();
      AtomicBoolean claimed = new AtomicBoolean();
      EasyMock.expect(invitationDao.claim(EasyMock.same(invite), EasyMock.isNull()))
            .andAnswer(() -> claimed.compareAndSet(false, true) ? new Date() : null)
            .times(2);
      replay();

      handler.doHandle(request(INVITEE_EMAIL, INVITEE_EMAIL));
      assertNotNull(bus.poll());
      bus.getMessageQueue().clear();

      assertRefused(Errors.CODE_INVALID_REQUEST, request(INVITEE_EMAIL, INVITEE_EMAIL));
   }

   @Test
   public void testConcurrentAcceptsOfOneCodeCreateOneLogin() throws Exception {
      expectInviterGrants(grantAt(inviterId, place.getId()));
      expectPlace();
      expectCreate();
      expectGrantSaved();
      replay();
      // both requests read the invitation before either claims it
      ClaimOnce invitations = new ClaimOnce(invite, 2);
      AcceptInvitationCreateLoginRESTHandler handler = new AcceptInvitationCreateLoginRESTHandler(
            new AlwaysAllow(), metrics, invitations, personDao, placeDao, grantDao, personTransformer, bus, new RESTHandlerConfig());

      List<Throwable> refusals = runTogether(
            () -> handler.doHandle(request(INVITEE_EMAIL, INVITEE_EMAIL)),
            () -> handler.doHandle(request(INVITEE_EMAIL, INVITEE_EMAIL)));

      assertEquals(refusals.toString(), 1, refusals.size());
      assertEquals(Errors.CODE_INVALID_REQUEST, ((ErrorEventException) refusals.get(0)).getCode());
   }

   @Test
   public void testRefusesWhenTheInvitationIsGoneBeforeTheClaim() throws Exception {
      // cancelled after it was read: the claim's condition fails rather than writing it back
      expectFind();
      expectInviterGrants(grantAt(inviterId, place.getId()));
      expectPlace();
      EasyMock.expect(invitationDao.claim(EasyMock.same(invite), EasyMock.isNull())).andReturn(null);
      replay();

      assertRefused(Errors.CODE_INVALID_REQUEST, request(INVITEE_EMAIL, INVITEE_EMAIL));
   }

   @Test
   public void testPutsTheInvitationBackWhenTheEmailHasALogin() throws Exception {
      expectFind();
      expectInviterGrants(grantAt(inviterId, place.getId()));
      expectPlace();
      Date claimed = expectClaim();
      EasyMock.expect(personDao.create(EasyMock.anyObject(Person.class), EasyMock.eq(PASSWORD))).andThrow(new EmailInUseException(INVITEE_EMAIL));
      EasyMock.expect(invitationDao.unclaim(invite, claimed)).andReturn(true);
      replay();

      // the invitee can log in and accept it in the app
      try {
         handler.doHandle(request(INVITEE_EMAIL, INVITEE_EMAIL));
         fail("expected the request to be refused");
      }
      catch(EmailInUseException e) {
         assertEquals(HttpResponseStatus.CONFLICT, handler.overrideErrorResponseStatus(e));
      }
      assertNull(bus.poll());
   }

   @Test
   public void testSendsAnExistingInviteeToTheApp() throws Exception {
      // the invitation was sent to an email that had a login, which has another email by now
      Person invitee = new Person();
      invitee.setId(UUID.randomUUID());
      invitee.setEmail("changed@example.com");
      invitee.setHasLogin(true);
      invite.setInviteeId(invitee.getId().toString());
      expectFind();
      EasyMock.expect(personDao.findById(invitee.getId())).andReturn(invitee);
      replay();

      try {
         handler.doHandle(request(INVITEE_EMAIL, INVITEE_EMAIL));
         fail("expected the request to be refused");
      }
      catch(EmailInUseException e) {
         assertEquals(HttpResponseStatus.CONFLICT, handler.overrideErrorResponseStatus(e));
         assertEquals("EmailInUseException", Errors.fromException(e).getCode());
      }
      assertNull(bus.poll());
   }

   @Test
   public void testLetsAnInviteeWhoseLoginWasDeletedSignUp() throws Exception {
      UUID deletedId = UUID.randomUUID();
      invite.setInviteeId(deletedId.toString());
      expectFind();
      EasyMock.expect(personDao.findById(deletedId)).andReturn(null);
      expectInviterGrants(grantAt(inviterId, place.getId()));
      expectPlace();
      Capture<Person> created = expectCreate();
      expectGrantSaved();
      expectClaim();
      replay();

      handler.doHandle(request(INVITEE_EMAIL, INVITEE_EMAIL));

      assertEquals(INVITEE_EMAIL, created.getValue().getEmail());
      assertNotNull(bus.poll());
   }

   @Test
   public void testPutsTheInvitationBackWhenTheGrantFailsBeforeWriting() throws Exception {
      // the login exists now, so the invitee logs in and accepts it in the app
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
      expectGrantToFail(new WriteTimeoutException(null, DefaultConsistencyLevel.LOCAL_QUORUM, 1, 2, DefaultWriteType.BATCH));
      replay();

      assertFailsWith(WriteTimeoutException.class);
   }

   @Test
   public void testKeepsTheInvitationUsedWhenTheDriverGivesUpOnTheGrant() throws Exception {
      // the request may still reach Cassandra and be written
      expectGrantToFail(new DriverTimeoutException("Query timed out after PT12S"));
      replay();

      assertFailsWith(DriverTimeoutException.class);
   }

   @Test
   public void testKeepsTheInvitationUsedWhenAFailureThatDoesntSayFindsTheGrant() throws Exception {
      expectGrantToFail(new ServerError(null, "unexpected"));
      EasyMock.expect(grantDao.findForEntity(newPersonId)).andReturn(grantAt(newPersonId, place.getId()));
      // no unclaim: the person has access, so putting it back would let a second person in
      replay();

      assertFailsWith(ServerError.class);
   }

   @Test
   public void testPutsTheInvitationBackWhenAFailureThatDoesntSayFindsNoGrant() throws Exception {
      Date claimed = expectGrantToFail(new ServerError(null, "unexpected"));
      EasyMock.expect(grantDao.findForEntity(newPersonId)).andReturn(Collections.emptyList());
      EasyMock.expect(invitationDao.unclaim(invite, claimed)).andReturn(true);
      replay();

      assertFailsWith(ServerError.class);
   }

   @Test
   public void testKeepsTheInvitationUsedWhenTheGrantCantBeChecked() throws Exception {
      ServerError failure = new ServerError(null, "unexpected");
      IllegalStateException checkFailure = new IllegalStateException("still down");
      expectGrantToFail(failure);
      EasyMock.expect(grantDao.findForEntity(newPersonId)).andThrow(checkFailure);
      replay();

      assertFailsWith(failure);
      assertEquals(Arrays.asList(checkFailure), Arrays.asList(failure.getSuppressed()));
   }

   @Test
   public void testIgnoresAPersonIdInTheRequest() throws Exception {
      expectFind();
      expectInviterGrants(grantAt(inviterId, place.getId()));
      expectPlace();
      Date claimed = expectClaim();
      IllegalStateException failure = new IllegalStateException("cassandra is down");
      EasyMock.expect(personDao.create(EasyMock.anyObject(Person.class), EasyMock.eq(PASSWORD))).andAnswer(() -> {
         assertNull(((Person) EasyMock.getCurrentArguments()[0]).getId());
         throw failure;
      });
      // the create failed, so no grant was written. if the inviter's id from the request were
      // used, their grant would be found and the invitation left used
      EasyMock.expect(invitationDao.unclaim(invite, claimed)).andReturn(true);
      replay();

      Map<String, Object> person = ImmutableMap.<String, Object>of(
            Capability.ATTR_ID, inviterId.toString(),
            PersonCapability.ATTR_EMAIL, INVITEE_EMAIL,
            PersonCapability.ATTR_FIRSTNAME, "Invitee",
            PersonCapability.ATTR_LASTNAME, "Person");
      MessageBody body = InvitationService.AcceptInvitationCreateLoginRequest.builder()
            .withCode(CODE)
            .withInviteeEmail(INVITEE_EMAIL)
            .withPassword(PASSWORD)
            .withPerson(person)
            .build();
      try {
         handler.doHandle(ClientMessage.builder().withPayload(body).create());
         fail("expected the request to fail");
      }
      catch(IllegalStateException e) {
         assertSame(failure, e);
      }
   }

   /** Expects everything up to a grant save that throws the given failure, and returns the claim time. */
   private Date expectGrantToFail(RuntimeException failure) {
      expectFind();
      expectInviterGrants(grantAt(inviterId, place.getId()));
      expectPlace();
      Date claimed = expectClaim();
      expectCreate();
      grantDao.save(EasyMock.anyObject(AuthorizationGrant.class));
      EasyMock.expectLastCall().andThrow(failure);
      return claimed;
   }

   private void assertFailsWith(RuntimeException failure) throws Exception {
      try {
         handler.doHandle(request(INVITEE_EMAIL, INVITEE_EMAIL));
         fail("expected the request to fail");
      }
      catch(RuntimeException e) {
         assertSame(failure, e);
      }
      assertNull(bus.poll());
   }

   private void assertFailsWith(Class<? extends RuntimeException> failure) throws Exception {
      try {
         handler.doHandle(request(INVITEE_EMAIL, INVITEE_EMAIL));
         fail("expected the request to fail");
      }
      catch(RuntimeException e) {
         assertEquals(failure, e.getClass());
      }
      assertNull(bus.poll());
   }

   @Test
   public void testRefusesLoginWithAnotherEmail() throws Exception {
      expectFind();
      expectInviterGrants(grantAt(inviterId, place.getId()));
      expectPlace();
      replay();

      assertRefused(Errors.CODE_INVALID_PARAM, request(INVITEE_EMAIL, "someone.else@example.com"));
   }

   @Test
   public void testIgnoresSpacesAroundTheEmail() throws Exception {
      expectFind();
      expectInviterGrants(grantAt(inviterId, place.getId()));
      expectPlace();
      Capture<Person> created = expectCreate();
      expectGrantSaved();
      expectClaim();
      replay();

      // in the invitee email the apps send back as well as in the login's
      handler.doHandle(request(" INVITEE@example.com ", "  Invitee@Example.com \t"));

      assertEquals(INVITEE_EMAIL, created.getValue().getEmail());
   }

   @Test
   public void testAcceptsAnInvitationStoredWithSpaces() throws Exception {
      // sent before invitations were stored trimmed
      invite.setInviteeEmail(" " + INVITEE_EMAIL + " ");
      expectFind();
      expectInviterGrants(grantAt(inviterId, place.getId()));
      expectPlace();
      Capture<Person> created = expectCreate();
      expectGrantSaved();
      expectClaim();
      replay();

      handler.doHandle(request(INVITEE_EMAIL, INVITEE_EMAIL));

      assertEquals(INVITEE_EMAIL, created.getValue().getEmail());
   }

   @Test
   public void testRefusesLookalikeEmails() throws Exception {
      invite.setInviteeEmail("visitor@example.com");
      expectFind();
      expectInviterGrants(grantAt(inviterId, place.getId()));
      expectPlace();
      replay();

      // equalsIgnoreCase matched each of these to visitor@, but logins are lowercased, so each made
      // a login for another address
      for(String lookalike : Arrays.asList(
            "v\u0131sitor@example.com",     // dotless i
            "v\u0130sitor@example.com",     // capital I with a dot
            "vi\u017Fitor@example.com")) {  // long s
         assertRefused(Errors.CODE_INVALID_PARAM, request("visitor@example.com", lookalike));
      }
   }

   @Test
   public void testRefusesWhenInviterNoLongerHasAccess() throws Exception {
      expectFind();
      // the inviter still has a grant, but at another place
      expectInviterGrants(grantAt(inviterId, UUID.randomUUID()));
      replay();

      assertRefused(Errors.CODE_INVALID_REQUEST, request(INVITEE_EMAIL, INVITEE_EMAIL));
   }

   @Test
   public void testRefusesWrongInviteeEmail() throws Exception {
      expectFind();
      replay();

      assertRefused(Errors.CODE_NOT_FOUND, request("someone.else@example.com", "someone.else@example.com"));
   }

   @Test
   public void testRefusesUnknownCode() throws Exception {
      EasyMock.expect(invitationDao.find(CODE)).andReturn(null);
      replay();

      assertRefused(Errors.CODE_NOT_FOUND, request(INVITEE_EMAIL, INVITEE_EMAIL));
   }

   private void assertRefused(String code, ClientMessage request) throws Exception {
      try {
         handler.doHandle(request);
         fail("expected the request to be refused with " + code);
      }
      catch(ErrorEventException e) {
         assertEquals(code, e.getCode());
      }
      assertNull(bus.poll());
   }

   private ClientMessage request(String inviteeEmail, String loginEmail) {
      Map<String, Object> person = ImmutableMap.<String, Object>of(
            PersonCapability.ATTR_EMAIL, loginEmail,
            PersonCapability.ATTR_FIRSTNAME, "Invitee",
            PersonCapability.ATTR_LASTNAME, "Person");
      MessageBody body = InvitationService.AcceptInvitationCreateLoginRequest.builder()
            .withCode(CODE)
            .withInviteeEmail(inviteeEmail)
            .withPassword(PASSWORD)
            .withPerson(person)
            .build();
      return ClientMessage.builder().withPayload(body).create();
   }

   private void expectFind() {
      EasyMock.expect(invitationDao.find(CODE)).andAnswer(() -> invite).anyTimes();
   }

   private void expectInviterGrants(List<AuthorizationGrant> grants) {
      EasyMock.expect(grantDao.findForEntity(inviterId)).andReturn(grants).anyTimes();
   }

   private void expectPlace() {
      EasyMock.expect(placeDao.findById(place.getId())).andReturn(place).anyTimes();
   }

   private Capture<Person> expectCreate() {
      Capture<Person> created = EasyMock.newCapture();
      EasyMock.expect(personDao.create(EasyMock.anyObject(Person.class), EasyMock.eq(PASSWORD))).andAnswer(() -> {
         Person copy = ((Person) EasyMock.getCurrentArguments()[0]).copy();
         copy.setId(newPersonId);
         created.setValue(copy);
         return copy;
      });
      return created;
   }

   private Capture<AuthorizationGrant> expectGrantSaved() {
      Capture<AuthorizationGrant> grant = EasyMock.newCapture();
      grantDao.save(EasyMock.capture(grant));
      EasyMock.expectLastCall();
      return grant;
   }

   private Date expectClaim() {
      Date claimed = new Date();
      EasyMock.expect(invitationDao.claim(EasyMock.same(invite), EasyMock.isNull())).andReturn(claimed);
      return claimed;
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

   private static List<AuthorizationGrant> grantAt(UUID entity, UUID placeId) {
      AuthorizationGrant grant = new AuthorizationGrant();
      grant.setEntityId(entity);
      grant.setPlaceId(placeId);
      grant.addPermissions("*:*:*");
      return Arrays.asList(grant);
   }
}
