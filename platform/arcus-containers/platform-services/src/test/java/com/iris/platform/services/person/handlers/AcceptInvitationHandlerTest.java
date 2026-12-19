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

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import org.easymock.Capture;
import org.easymock.EasyMock;
import org.junit.Test;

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
 * person:AcceptInvitation lets a logged-in person in only while the person who sent the invitation
 * still has access to the place. The DAO mocks fail on any call they don't expect, so a refused
 * request that saved a grant or an acceptance fails the test.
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

      EasyMock.expect(invitationDao.find(CODE)).andReturn(invite);
      EasyMock.expect(placeDao.findById(place.getId())).andReturn(place);
   }

   @Override
   public void tearDown() throws Exception {
      verify();
      super.tearDown();
   }

   @Test
   public void testAcceptsWhileTheInviterHasAccess() throws Exception {
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(Collections.emptyList());
      EasyMock.expect(grantDao.findForEntity(inviterId)).andReturn(grantAt(inviterId, place.getId()));
      Capture<AuthorizationGrant> grant = EasyMock.newCapture();
      grantDao.save(EasyMock.capture(grant));
      EasyMock.expectLastCall();
      invitationDao.accept(CODE, person.getId());
      EasyMock.expectLastCall();
      replay();

      MessageBody response = handler.handleRequest(person, request());

      assertEquals(PersonCapability.AcceptInvitationResponse.instance(), response);
      assertEquals(person.getId(), grant.getValue().getEntityId());
      assertEquals(place.getId(), grant.getValue().getPlaceId());
   }

   @Test
   public void testRefusesWhenTheInviterNoLongerHasAccess() throws Exception {
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(Collections.emptyList());
      // the inviter still has a grant, but at another place
      EasyMock.expect(grantDao.findForEntity(inviterId)).andReturn(grantAt(inviterId, UUID.randomUUID()));
      replay();

      try {
         handler.handleRequest(person, request());
         fail("expected the request to be refused");
      }
      catch(ErrorEventException e) {
         assertEquals(Errors.CODE_INVALID_REQUEST, e.getCode());
      }
      assertNull(bus.poll());
   }

   @Test
   public void testAcceptsWhenAlreadyAtThePlaceThoughTheInviterWasRemoved() throws Exception {
      // nothing is granted, so the inviter's access isn't checked and the invitation leaves the lists
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(grantAt(person.getId(), place.getId()));
      invitationDao.accept(CODE, person.getId());
      EasyMock.expectLastCall();
      replay();

      MessageBody response = handler.handleRequest(person, request());

      assertEquals(PersonCapability.AcceptInvitationResponse.instance(), response);
      assertNull(bus.poll());
   }

   private PlatformMessage request() {
      MessageBody body = PersonCapability.AcceptInvitationRequest.builder()
            .withCode(CODE)
            .withInviteeEmail(INVITEE_EMAIL)
            .build();
      return PlatformMessage.buildMessage(body, Address.fromString(person.getAddress()), Address.fromString(person.getAddress())).isRequestMessage(true).create();
   }

   private static List<AuthorizationGrant> grantAt(UUID entity, UUID placeId) {
      AuthorizationGrant grant = new AuthorizationGrant();
      grant.setEntityId(entity);
      grant.setPlaceId(placeId);
      grant.addPermissions("*:*:*");
      return Arrays.asList(grant);
   }
}
