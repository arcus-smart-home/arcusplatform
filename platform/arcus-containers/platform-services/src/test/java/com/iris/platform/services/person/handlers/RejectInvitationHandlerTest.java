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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.fail;

import java.util.Date;
import java.util.UUID;

import org.easymock.EasyMock;
import org.junit.Before;
import org.junit.Test;

import com.iris.core.dao.InvitationDAO;
import com.iris.core.platform.PlatformMessageBus;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.PersonCapability;
import com.iris.messages.errors.ErrorEventException;
import com.iris.messages.errors.Errors;
import com.iris.messages.model.Fixtures;
import com.iris.messages.model.Person;
import com.iris.messages.type.Invitation;
import com.iris.population.PlacePopulationCacheManager;

/**
 * The request bus logs a failed request's exception at WARN, so its message must not quote the
 * invitation code the request carried.
 */
public class RejectInvitationHandlerTest {
   private static final String CODE = "INV9QZ";
   private static final String EMAIL = "invitee@example.com";

   private InvitationDAO invitationDao;
   private RejectInvitationHandler handler;
   private Person person;

   @Before
   public void setUp() {
      invitationDao = EasyMock.createMock(InvitationDAO.class);
      handler = new RejectInvitationHandler(invitationDao, EasyMock.createNiceMock(PlatformMessageBus.class),
            EasyMock.createNiceMock(PlacePopulationCacheManager.class));
      person = Fixtures.createPerson();
      person.setId(UUID.randomUUID());
   }

   @Test
   public void testUnknownCode() {
      assertRejectedWithoutCode(null, Errors.CODE_NOT_FOUND);
   }

   @Test
   public void testOtherInvitee() {
      Invitation invite = invitation();
      invite.setInviteeEmail("someone-else@example.com");
      assertRejectedWithoutCode(invite, Errors.CODE_NOT_FOUND);
   }

   @Test
   public void testOtherPerson() {
      Invitation invite = invitation();
      invite.setInviteeId(UUID.randomUUID().toString());
      assertRejectedWithoutCode(invite, Errors.CODE_INVALID_REQUEST);
   }

   @Test
   public void testAlreadyAccepted() {
      Invitation invite = invitation();
      invite.setAccepted(new Date());
      assertRejectedWithoutCode(invite, Errors.CODE_INVALID_REQUEST);
   }

   private void assertRejectedWithoutCode(Invitation invite, String errorCode) {
      EasyMock.expect(invitationDao.find(CODE)).andReturn(invite);
      EasyMock.replay(invitationDao);

      PlatformMessage request = PlatformMessage.buildRequest(
            PersonCapability.RejectInvitationRequest.builder().withCode(CODE).withInviteeEmail(EMAIL).build(),
            Address.clientAddress("test", "session"),
            Address.fromString(person.getAddress()))
            .create();
      try {
         handler.handleRequest(person, request);
         fail("expected ErrorEventException");
      }
      catch(ErrorEventException e) {
         assertEquals(errorCode, e.getCode());
         assertFalse(e.getMessage(), e.getMessage().contains(CODE));
      }
      EasyMock.verify(invitationDao);
   }

   private Invitation invitation() {
      Invitation invite = new Invitation();
      invite.setCode(CODE);
      invite.setInviteeEmail(EMAIL);
      invite.setPlaceId(UUID.randomUUID().toString());
      return invite;
   }
}
