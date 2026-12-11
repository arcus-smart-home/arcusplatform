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

import java.util.Date;
import java.util.UUID;

import org.easymock.EasyMock;
import org.junit.Test;

import com.google.inject.Inject;
import com.iris.core.dao.InvitationDAO;
import com.iris.core.messaging.memory.InMemoryMessageModule;
import com.iris.core.messaging.memory.InMemoryPlatformMessageBus;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.PersonCapability;
import com.iris.messages.errors.ErrorEventException;
import com.iris.messages.errors.Errors;
import com.iris.messages.model.Person;
import com.iris.messages.type.Invitation;
import com.iris.population.PlacePopulationCacheManager;
import com.iris.test.IrisMockTestCase;
import com.iris.test.Mocks;
import com.iris.test.Modules;

/**
 * person:RejectInvitation compares the invitee email the way the accept paths do: trimmed, and
 * ignoring case.
 */
@Mocks({InvitationDAO.class, PlacePopulationCacheManager.class})
@Modules({InMemoryMessageModule.class})
public class RejectInvitationHandlerTest extends IrisMockTestCase {
   private static final String CODE = "abc123";

   @Inject private InvitationDAO invitationDao;
   @Inject private PlacePopulationCacheManager populationCacheMgr;
   @Inject private InMemoryPlatformMessageBus bus;

   private RejectInvitationHandler handler;
   private Person person;
   private Invitation invite;

   @Override
   public void setUp() throws Exception {
      super.setUp();
      handler = new RejectInvitationHandler(invitationDao, bus, populationCacheMgr);

      person = new Person();
      person.setId(UUID.randomUUID());
      person.setEmail("invitee@example.com");
      person.setHasLogin(true);

      UUID inviterId = UUID.randomUUID();
      invite = new Invitation();
      invite.setCode(CODE);
      invite.setPlaceId(UUID.randomUUID().toString());
      invite.setInviteeEmail("invitee@example.com");
      invite.setInviteeFirstName("Invitee");
      invite.setInviteeLastName("Person");
      invite.setInvitorId(inviterId.toString());
      invite.setPlaceOwnerId(inviterId.toString());
      invite.setCreated(new Date());

      EasyMock.expect(invitationDao.find(CODE)).andReturn(invite);
      EasyMock.expect(populationCacheMgr.getPopulationByPlaceId(EasyMock.anyObject(String.class))).andReturn("general").anyTimes();
      EasyMock.expect(populationCacheMgr.getPopulationByPlaceId(EasyMock.anyObject(UUID.class))).andReturn("general").anyTimes();
   }

   @Override
   public void tearDown() throws Exception {
      verify();
      super.tearDown();
   }

   @Test
   public void testIgnoresCaseAndSpacesInTheInviteeEmail() throws Exception {
      invitationDao.reject(CODE, null);
      EasyMock.expectLastCall();
      replay();

      MessageBody response = handler.handleRequest(person, request(" Invitee@Example.COM "));

      assertEquals(PersonCapability.RejectInvitationResponse.instance(), response);
   }

   @Test
   public void testRefusesAnotherEmail() throws Exception {
      replay();

      try {
         handler.handleRequest(person, request("someone.else@example.com"));
         fail("expected the request to be refused");
      }
      catch(ErrorEventException e) {
         assertEquals(Errors.CODE_NOT_FOUND, e.getCode());
      }
      assertNull(bus.poll());
   }

   private PlatformMessage request(String inviteeEmail) {
      MessageBody body = PersonCapability.RejectInvitationRequest.builder()
            .withCode(CODE)
            .withInviteeEmail(inviteeEmail)
            .build();
      return PlatformMessage.buildMessage(body, Address.fromString(person.getAddress()), Address.fromString(person.getAddress())).isRequestMessage(true).create();
   }
}
