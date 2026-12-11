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
package com.iris.platform.services.place.handlers;

import java.util.Date;
import java.util.UUID;

import org.easymock.EasyMock;
import org.junit.Test;

import com.google.inject.Inject;
import com.iris.core.dao.AuthorizationGrantDAO;
import com.iris.core.dao.InvitationDAO;
import com.iris.core.dao.PersonDAO;
import com.iris.core.messaging.memory.InMemoryMessageModule;
import com.iris.core.messaging.memory.InMemoryPlatformMessageBus;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.PlaceCapability;
import com.iris.messages.errors.ErrorEventException;
import com.iris.messages.errors.Errors;
import com.iris.messages.model.Person;
import com.iris.messages.model.Place;
import com.iris.messages.type.Invitation;
import com.iris.population.PlacePopulationCacheManager;
import com.iris.test.IrisMockTestCase;
import com.iris.test.Mocks;
import com.iris.test.Modules;

/**
 * place:CancelInvitation takes the invitation's code, which place:PendingInvitations shows only to
 * the invitation's sender and the account owner. Everyone else gets a placeholder, and the apps
 * send that back when they press cancel.
 */
@Mocks({InvitationDAO.class, PersonDAO.class, AuthorizationGrantDAO.class, PlacePopulationCacheManager.class})
@Modules({InMemoryMessageModule.class})
public class CancelInvitationHandlerTest extends IrisMockTestCase {
   private static final String CODE = "abc123";

   @Inject private InvitationDAO invitationDao;
   @Inject private PersonDAO personDao;
   @Inject private AuthorizationGrantDAO grantDao;
   @Inject private PlacePopulationCacheManager populationCacheMgr;
   @Inject private InMemoryPlatformMessageBus bus;

   private CancelInvitationHandler handler;
   private Place place;
   private Person inviter;

   @Override
   public void setUp() throws Exception {
      super.setUp();
      handler = new CancelInvitationHandler(invitationDao, personDao, grantDao, bus, populationCacheMgr);

      place = new Place();
      place.setId(UUID.randomUUID());
      place.setAccount(UUID.randomUUID());
      place.setName("Test Place");

      inviter = new Person();
      inviter.setId(UUID.randomUUID());
      inviter.setFirstName("Inviter");
      inviter.setLastName("Person");
   }

   @Override
   public void tearDown() throws Exception {
      verify();
      super.tearDown();
   }

   @Test
   public void testCancelsByCode() throws Exception {
      Invitation invite = new Invitation();
      invite.setCode(CODE);
      invite.setPlaceId(place.getId().toString());
      invite.setInviteeEmail("invitee@example.com");
      invite.setInviteeFirstName("Invitee");
      invite.setInviteeLastName("Person");
      invite.setInvitorId(inviter.getId().toString());
      invite.setInvitorFirstName(inviter.getFirstName());
      invite.setInvitorLastName(inviter.getLastName());
      invite.setPlaceOwnerId(inviter.getId().toString());
      invite.setCreated(new Date());
      EasyMock.expect(invitationDao.find(CODE)).andReturn(invite);
      invitationDao.cancel(invite);
      EasyMock.expectLastCall();
      EasyMock.expect(personDao.findByAddress(Address.fromString(inviter.getAddress()))).andReturn(inviter);
      EasyMock.expect(populationCacheMgr.getPopulationByPlaceId(place.getId().toString())).andReturn("general");
      replay();

      handler.handleRequest(place, request(CODE));
   }

   @Test
   public void testRefusesThePlaceholderCodesOthersAreShown() throws Exception {
      replay();

      // an unknown code is taken as already cancelled, so these have to be refused explicitly
      for(String placeholder : new String[] { "hidden-1", "HIDDEN-2", " hidden-3", "", " " }) {
         try {
            handler.handleRequest(place, request(placeholder));
            fail("expected " + placeholder + " to be refused");
         }
         catch(ErrorEventException e) {
            assertEquals(Errors.CODE_INVALID_PARAM, e.getCode());
         }
      }
      assertNull(bus.poll());
   }

   private PlatformMessage request(String code) {
      return PlatformMessage.buildMessage(
            PlaceCapability.CancelInvitationRequest.builder().withCode(code).build(),
            Address.clientAddress("android", "session"),
            Address.fromString(place.getAddress()))
            .withActor(Address.fromString(inviter.getAddress()))
            .isRequestMessage(true)
            .create();
   }
}
