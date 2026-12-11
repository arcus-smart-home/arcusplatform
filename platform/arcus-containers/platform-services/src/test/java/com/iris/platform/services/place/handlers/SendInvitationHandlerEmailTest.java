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

import java.util.Arrays;
import java.util.UUID;

import org.easymock.Capture;
import org.easymock.EasyMock;
import org.junit.Test;

import com.google.inject.Inject;
import com.iris.core.dao.AccountDAO;
import com.iris.core.dao.AuthorizationGrantDAO;
import com.iris.core.dao.InvitationDAO;
import com.iris.core.dao.PersonDAO;
import com.iris.core.messaging.memory.InMemoryMessageModule;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.PlaceCapability;
import com.iris.messages.model.Person;
import com.iris.messages.model.Place;
import com.iris.messages.type.Invitation;
import com.iris.population.PlacePopulationCacheManager;
import com.iris.security.authz.AuthorizationGrant;
import com.iris.test.IrisMockTestCase;
import com.iris.test.Mocks;
import com.iris.test.Modules;

/**
 * The accept paths compare the email an invitation was sent to, trimmed and lowercased, so it has
 * to be stored that way: one saved with spaces around it could never be accepted.
 */
@Mocks({ PersonDAO.class, AccountDAO.class, InvitationDAO.class, AuthorizationGrantDAO.class, PlacePopulationCacheManager.class })
@Modules({ InMemoryMessageModule.class })
public class SendInvitationHandlerEmailTest extends IrisMockTestCase {

   @Inject private PersonDAO personDao;
   @Inject private InvitationDAO invitationDao;
   @Inject private AuthorizationGrantDAO grantDao;
   @Inject private PlacePopulationCacheManager populationCacheMgr;
   @Inject private SendInvitationHandler handler;

   private Place place;
   private Person invitor;

   @Override
   public void setUp() throws Exception {
      super.setUp();
      place = new Place();
      place.setId(UUID.randomUUID());
      place.setAccount(UUID.randomUUID());
      place.setName("Home");

      invitor = new Person();
      invitor.setId(UUID.randomUUID());
      invitor.setAccountId(place.getAccount());
      invitor.setFirstName("Inviter");
      invitor.setLastName("Person");

      AuthorizationGrant grant = new AuthorizationGrant();
      grant.setEntityId(invitor.getId());
      grant.setPlaceId(place.getId());
      grant.setAccountId(place.getAccount());
      grant.addPermissions("*:*:*");
      EasyMock.expect(grantDao.findForEntity(invitor.getId())).andReturn(Arrays.asList(grant)).anyTimes();
      EasyMock.expect(personDao.findByAddress(Address.fromString(invitor.getAddress()))).andReturn(invitor).anyTimes();
      EasyMock.expect(populationCacheMgr.getPopulationByPlaceId(EasyMock.anyObject(String.class))).andReturn("general").anyTimes();
   }

   @Override
   public void tearDown() throws Exception {
      verify();
      super.tearDown();
   }

   @Test
   public void testStoresTheInviteeEmailTrimmedAndLowercased() throws Exception {
      // looked up that way too, to find an invitee who already has a login
      EasyMock.expect(personDao.findByEmail("invitee@example.com")).andReturn(null);
      Capture<Invitation> inserted = EasyMock.newCapture();
      EasyMock.expect(invitationDao.insert(EasyMock.capture(inserted))).andAnswer(() -> {
         Invitation inv = (Invitation) EasyMock.getCurrentArguments()[0];
         inv.setCode("abc123");
         return inv;
      });
      replay();

      handler.handleRequest(place, send("  Invitee@Example.COM \t"));

      assertEquals("invitee@example.com", inserted.getValue().getInviteeEmail());
   }

   private PlatformMessage send(String inviteeEmail) {
      Invitation invitation = new Invitation();
      invitation.setInviteeEmail(inviteeEmail);
      invitation.setInviteeFirstName("Invitee");
      invitation.setInviteeLastName("Person");
      MessageBody body = PlaceCapability.SendInvitationRequest.builder().withInvitation(invitation.toMap()).build();
      return PlatformMessage.buildRequest(body, Address.clientAddress("android", "1"), Address.fromString(place.getAddress()))
            .withActor(Address.fromString(invitor.getAddress()))
            .withPlaceId(place.getId())
            .create();
   }
}
