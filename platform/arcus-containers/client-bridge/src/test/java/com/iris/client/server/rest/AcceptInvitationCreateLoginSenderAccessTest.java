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
import java.util.Map;
import java.util.UUID;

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
 * The unauthenticated accept endpoint creates a login only while the person who sent the
 * invitation still has access to the place. The DAO mocks fail on any call they don't expect, so
 * a refused request that created a person, a grant or an acceptance fails the test.
 */
@Mocks({InvitationDAO.class, PersonDAO.class, PlaceDAO.class, AuthorizationGrantDAO.class, BridgeMetrics.class})
@Modules({InMemoryMessageModule.class, AttributeMapTransformModule.class})
public class AcceptInvitationCreateLoginSenderAccessTest extends IrisMockTestCase {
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
      Invitation invite = new Invitation();
      invite.setCode(CODE);
      invite.setPlaceId(place.getId().toString());
      invite.setInviteeEmail(INVITEE_EMAIL);
      invite.setInviteeFirstName("Invitee");
      invite.setInviteeLastName("Person");
      invite.setInvitorId(inviterId.toString());
      invite.setPlaceOwnerId(inviterId.toString());
      invite.setCreated(new Date());

      EasyMock.expect(invitationDao.find(CODE)).andReturn(invite);
      EasyMock.expect(placeDao.findById(place.getId())).andReturn(place);
   }

   @Override
   public void tearDown() throws Exception {
      verify();
      super.tearDown();
   }

   @Test
   public void testCreatesLoginWhileTheInviterHasAccess() throws Exception {
      EasyMock.expect(grantDao.findForEntity(inviterId)).andReturn(Arrays.asList(grantAt(place.getId())));
      UUID newPersonId = UUID.randomUUID();
      EasyMock.expect(personDao.create(EasyMock.anyObject(Person.class), EasyMock.eq(PASSWORD))).andAnswer(() -> {
         Person copy = ((Person) EasyMock.getCurrentArguments()[0]).copy();
         copy.setId(newPersonId);
         return copy;
      });
      grantDao.save(EasyMock.anyObject());
      EasyMock.expectLastCall();
      invitationDao.accept(CODE, newPersonId);
      EasyMock.expectLastCall();
      replay();

      MessageBody response = handler.doHandle(request());

      assertEquals(InvitationService.AcceptInvitationCreateLoginResponse.NAME, response.getMessageType());
   }

   @Test
   public void testRefusesWhenTheInviterNoLongerHasAccess() throws Exception {
      // the inviter still has a grant, but at another place
      EasyMock.expect(grantDao.findForEntity(inviterId)).andReturn(Arrays.asList(grantAt(UUID.randomUUID())));
      replay();

      try {
         handler.doHandle(request());
         fail("expected the request to be refused");
      }
      catch(ErrorEventException e) {
         assertEquals(Errors.CODE_INVALID_REQUEST, e.getCode());
      }
      assertNull(bus.poll());
   }

   private ClientMessage request() {
      Map<String, Object> person = ImmutableMap.<String, Object>of(
            PersonCapability.ATTR_EMAIL, INVITEE_EMAIL,
            PersonCapability.ATTR_FIRSTNAME, "Invitee",
            PersonCapability.ATTR_LASTNAME, "Person");
      MessageBody body = InvitationService.AcceptInvitationCreateLoginRequest.builder()
            .withCode(CODE)
            .withInviteeEmail(INVITEE_EMAIL)
            .withPassword(PASSWORD)
            .withPerson(person)
            .build();
      return ClientMessage.builder().withPayload(body).create();
   }

   private AuthorizationGrant grantAt(UUID placeId) {
      AuthorizationGrant grant = new AuthorizationGrant();
      grant.setEntityId(inviterId);
      grant.setPlaceId(placeId);
      grant.addPermissions("*:*:*");
      return grant;
   }
}
