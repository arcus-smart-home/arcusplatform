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
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.easymock.EasyMock;
import org.junit.Test;

import com.google.inject.Inject;
import com.iris.core.dao.AuthorizationGrantDAO;
import com.iris.core.dao.InvitationDAO;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.PersonCapability;
import com.iris.messages.model.Person;
import com.iris.messages.type.Invitation;
import com.iris.security.authz.AuthorizationGrant;
import com.iris.test.IrisMockTestCase;
import com.iris.test.Mocks;

/**
 * person:PendingInvitations is the invitee's own list. It offers what accepting would take, as
 * GetInvitation does, and keeps the codes, which the apps accept with.
 */
@Mocks({InvitationDAO.class, AuthorizationGrantDAO.class})
public class PendingInvitationsHandlerTest extends IrisMockTestCase {

   @Inject private InvitationDAO invitationDao;
   @Inject private AuthorizationGrantDAO grantDao;

   private PendingInvitationsHandler handler;
   private Person person;

   @Override
   public void setUp() throws Exception {
      super.setUp();
      handler = new PendingInvitationsHandler(invitationDao, grantDao);

      person = new Person();
      person.setId(UUID.randomUUID());
      person.setEmail("invitee@example.com");
      person.setHasLogin(true);
   }

   @Override
   public void tearDown() throws Exception {
      verify();
      super.tearDown();
   }

   @Test
   public void testListsInvitationsWithTheirCodes() throws Exception {
      UUID placeId = UUID.randomUUID();
      UUID inviterId = UUID.randomUUID();
      Invitation invite = invitation("abc123", placeId, inviterId);
      EasyMock.expect(invitationDao.pendingForInvitee(person.getId())).andReturn(Arrays.asList(invite));
      EasyMock.expect(grantDao.findForEntity(inviterId)).andReturn(grantAt(inviterId, placeId));
      replay();

      assertEquals(Arrays.asList("abc123"), codes(handler.handleRequest(person, request())));
   }

   @Test
   public void testLeavesOutAnInvitationWhoseSenderLostAccess() throws Exception {
      UUID placeId = UUID.randomUUID();
      UUID removedId = UUID.randomUUID();
      UUID inviterId = UUID.randomUUID();
      EasyMock.expect(invitationDao.pendingForInvitee(person.getId())).andReturn(Arrays.asList(
            invitation("gone11", placeId, removedId),
            invitation("abc123", placeId, inviterId)));
      // removed from this place, though still at another
      EasyMock.expect(grantDao.findForEntity(removedId)).andReturn(grantAt(removedId, UUID.randomUUID()));
      EasyMock.expect(grantDao.findForEntity(inviterId)).andReturn(grantAt(inviterId, placeId));
      replay();

      assertEquals(Arrays.asList("abc123"), codes(handler.handleRequest(person, request())));
   }

   @Test
   public void testListsNothingWhenNothingIsPending() throws Exception {
      EasyMock.expect(invitationDao.pendingForInvitee(person.getId())).andReturn(Collections.emptyList());
      replay();

      assertEquals(Collections.emptyList(), codes(handler.handleRequest(person, request())));
   }

   private PlatformMessage request() {
      return PlatformMessage.buildMessage(
            PersonCapability.PendingInvitationsRequest.instance(),
            Address.fromString(person.getAddress()),
            Address.fromString(person.getAddress()))
            .isRequestMessage(true)
            .create();
   }

   private static List<Object> codes(MessageBody response) {
      return PersonCapability.PendingInvitationsResponse.getInvitations(response).stream()
            .map((Map<String, Object> i) -> i.get(Invitation.ATTR_CODE))
            .collect(Collectors.toList());
   }

   private Invitation invitation(String code, UUID placeId, UUID inviterId) {
      Invitation invite = new Invitation();
      invite.setCode(code);
      invite.setPlaceId(placeId.toString());
      invite.setInviteeId(person.getId().toString());
      invite.setInviteeEmail(person.getEmail());
      invite.setInvitorId(inviterId.toString());
      invite.setPlaceOwnerId(inviterId.toString());
      invite.setCreated(new Date());
      return invite;
   }

   private static List<AuthorizationGrant> grantAt(UUID entity, UUID placeId) {
      AuthorizationGrant grant = new AuthorizationGrant();
      grant.setEntityId(entity);
      grant.setPlaceId(placeId);
      grant.addPermissions("*:*:*");
      return Arrays.asList(grant);
   }
}
