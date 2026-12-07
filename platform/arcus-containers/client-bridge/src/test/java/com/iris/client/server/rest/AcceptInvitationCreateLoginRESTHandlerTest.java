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

import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.easymock.Capture;
import org.easymock.EasyMock;
import org.junit.Test;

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
import com.iris.core.messaging.memory.InMemoryMessageModule;
import com.iris.core.messaging.memory.InMemoryPlatformMessageBus;
import com.iris.messages.ClientMessage;
import com.iris.messages.MessageBody;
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

/**
 * The unauthenticated accept endpoint only asks for an invitation code and its invitee email, so
 * it must let one person in per invitation, as the invitee, and only while the inviter still has
 * access. The DAO mocks fail on any call they don't expect, and the refusal tests expect no
 * writes, so a refused request that created a person, a grant or an acceptance fails the test.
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
      expectAccept();
      replay();

      // the invitee email is stored lowercase, case doesn't matter
      MessageBody response = handler.doHandle(request("Invitee@Example.com", "INVITEE@example.com"));

      assertEquals(InvitationService.AcceptInvitationCreateLoginResponse.NAME, response.getMessageType());
      assertEquals("INVITEE@example.com", created.getValue().getEmail());
      assertEquals(place.getId(), grant.getValue().getPlaceId());
      assertEquals(created.getValue().getId(), grant.getValue().getEntityId());
      assertNotNull(invite.getAccepted());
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
      expectFind();
      expectInviterGrants(grantAt(inviterId, place.getId()));
      expectPlace();
      expectCreate();
      expectGrantSaved();
      expectAccept();
      replay();

      handler.doHandle(request(INVITEE_EMAIL, INVITEE_EMAIL));
      assertNotNull(bus.poll());
      bus.getMessageQueue().clear();

      assertRefused(Errors.CODE_INVALID_REQUEST, request(INVITEE_EMAIL, INVITEE_EMAIL));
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
         copy.setId(UUID.randomUUID());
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

   private void expectAccept() {
      invitationDao.accept(EasyMock.eq(CODE), EasyMock.anyObject(UUID.class));
      EasyMock.expectLastCall().andAnswer(() -> {
         invite.setAccepted(new Date());
         return null;
      });
   }

   private static List<AuthorizationGrant> grantAt(UUID entity, UUID placeId) {
      AuthorizationGrant grant = new AuthorizationGrant();
      grant.setEntityId(entity);
      grant.setPlaceId(placeId);
      grant.addPermissions("*:*:*");
      return Arrays.asList(grant);
   }
}
