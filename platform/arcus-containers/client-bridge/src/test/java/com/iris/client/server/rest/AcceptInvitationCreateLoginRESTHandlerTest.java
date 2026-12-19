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
import java.util.Locale;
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
 * it must let one person in per invitation, as the invitee. The DAO mocks fail on any call they
 * don't expect, so a refused request that created a person, a grant or an acceptance fails the
 * test.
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

      String inviterId = UUID.randomUUID().toString();
      invite = new Invitation();
      invite.setCode(CODE);
      invite.setPlaceId(place.getId().toString());
      invite.setInviteeEmail(INVITEE_EMAIL);
      invite.setInviteeFirstName("Invitee");
      invite.setInviteeLastName("Person");
      invite.setInvitorId(inviterId);
      invite.setPlaceOwnerId(inviterId);
      invite.setCreated(new Date());

      EasyMock.expect(invitationDao.find(CODE)).andReturn(invite).anyTimes();
      EasyMock.expect(placeDao.findById(place.getId())).andReturn(place).anyTimes();

      // the person who sent the invitation still has access to the place
      AuthorizationGrant inviterGrant = new AuthorizationGrant();
      inviterGrant.setEntityId(UUID.fromString(inviterId));
      inviterGrant.setPlaceId(place.getId());
      EasyMock.expect(grantDao.findForEntity(UUID.fromString(inviterId))).andReturn(Arrays.asList(inviterGrant)).anyTimes();
   }

   @Override
   public void tearDown() throws Exception {
      verify();
      super.tearDown();
   }

   @Test
   public void testCreatesLoginForTheInvitedAddress() throws Exception {
      UUID newPersonId = UUID.randomUUID();
      Capture<Person> created = EasyMock.newCapture();
      EasyMock.expect(personDao.create(EasyMock.capture(created), EasyMock.eq(PASSWORD))).andAnswer(() -> {
         Person copy = created.getValue().copy();
         copy.setId(newPersonId);
         return copy;
      });
      grantDao.save(EasyMock.anyObject());
      EasyMock.expectLastCall();
      invitationDao.accept(CODE, newPersonId);
      EasyMock.expectLastCall();
      replay();

      // case and surrounding spaces don't matter
      MessageBody response = handler.doHandle(request("INVITEE@example.com", "  Invitee@Example.com "));

      assertEquals(InvitationService.AcceptInvitationCreateLoginResponse.NAME, response.getMessageType());
      // the login is for the address as it was invited
      assertEquals(INVITEE_EMAIL, created.getValue().getEmail());
      assertNotNull(bus.poll());
   }

   @Test
   public void testInvitedAddressMatchesOnATurkishLocale() throws Exception {
      // in Turkish "I" lowercases to a dotless i
      Locale original = Locale.getDefault();
      Locale.setDefault(new Locale("tr", "TR"));
      try {
         testCreatesLoginForTheInvitedAddress();
      }
      finally {
         Locale.setDefault(original);
      }
   }

   @Test
   public void testRefusesAnInvitationAlreadyAccepted() throws Exception {
      invite.setAccepted(new Date());
      replay();

      assertRefused(Errors.CODE_INVALID_REQUEST, request(INVITEE_EMAIL, INVITEE_EMAIL));
   }

   @Test
   public void testRefusesAnInvitationAlreadyRejected() throws Exception {
      invite.setRejected(new Date());
      replay();

      assertRefused(Errors.CODE_INVALID_REQUEST, request(INVITEE_EMAIL, INVITEE_EMAIL));
   }

   @Test
   public void testRefusesALoginForAnotherAddress() throws Exception {
      replay();

      assertRefused(Errors.CODE_INVALID_PARAM, request(INVITEE_EMAIL, "someone.else@example.com"));
   }

   @Test
   public void testRefusesLookalikeAddresses() throws Exception {
      invite.setInviteeEmail("visitor@example.com");
      replay();

      // equalsIgnoreCase matches each of these to visitor@, but logins are keyed by the lowercased
      // address, so each would be a login for another address
      for(String lookalike : Arrays.asList(
            "v\u0131sitor@example.com",     // dotless i
            "v\u0130sitor@example.com",     // capital I with a dot
            "vi\u017Fitor@example.com")) {  // long s
         assertRefused(Errors.CODE_INVALID_PARAM, request("visitor@example.com", lookalike));
      }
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
}
