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

import java.util.ArrayList;
import java.util.Arrays;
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
import com.iris.messages.capability.PlaceCapability;
import com.iris.messages.model.Place;
import com.iris.messages.type.Invitation;
import com.iris.security.authz.AuthorizationGrant;
import com.iris.test.IrisMockTestCase;
import com.iris.test.Mocks;

/**
 * place:PendingInvitations lists the invitations to a place for anyone with access to it. It
 * offers what accepting would take, as GetInvitation does. A code is all it takes to accept an
 * invitation, so everyone sees who is invited, but only the invitation's sender and the account
 * owner see its code.
 */
@Mocks({InvitationDAO.class, AuthorizationGrantDAO.class})
public class PendingInvitationsHandlerTest extends IrisMockTestCase {

   @Inject private InvitationDAO invitationDao;
   @Inject private AuthorizationGrantDAO grantDao;

   private PendingInvitationsHandler handler;
   private Place place;
   private UUID ownerId;
   private UUID memberId;
   private List<AuthorizationGrant> grants;

   @Override
   public void setUp() throws Exception {
      super.setUp();
      handler = new PendingInvitationsHandler(invitationDao, grantDao);

      place = new Place();
      place.setId(UUID.randomUUID());
      place.setAccount(UUID.randomUUID());
      place.setName("Test Place");

      ownerId = UUID.randomUUID();
      memberId = UUID.randomUUID();
      grants = new ArrayList<>();
      grants.add(grant(ownerId, true));
      grants.add(grant(memberId, false));
   }

   @Override
   public void tearDown() throws Exception {
      verify();
      super.tearDown();
   }

   @Test
   public void testLeavesOutAnsweredInvitationsAndThoseWhoseSenderLostAccess() throws Exception {
      UUID removedId = UUID.randomUUID();
      Invitation accepted = invitation("acc111", "Accepted", memberId);
      accepted.setAccepted(new Date());
      Invitation rejected = invitation("rej111", "Rejected", memberId);
      rejected.setRejected(new Date());
      EasyMock.expect(invitationDao.listForPlace(place.getId())).andReturn(Arrays.asList(
            invitation("abc123", "Pending", memberId),
            invitation("gone11", "Orphaned", removedId),
            accepted,
            rejected));
      EasyMock.expect(grantDao.findForPlace(place.getId())).andReturn(grants);
      replay();

      assertEquals(Arrays.asList("Pending"), invitees(handler.handleRequest(place, request(memberId))));
   }

   @Test
   public void testMemberSeesOnlyTheCodesTheySent() throws Exception {
      UUID otherMemberId = UUID.randomUUID();
      grants.add(grant(otherMemberId, false));
      expectInvitations(
            invitation("mine11", "Mine", memberId),
            invitation("othr11", "Others", otherMemberId),
            invitation("ownr11", "Owners", ownerId));
      replay();

      List<Map<String, Object>> invitations = invitations(handler.handleRequest(place, request(memberId)));

      assertEquals(Arrays.asList("mine11", "hidden-2", "hidden-3"), codes(invitations));
      // who is invited is still shown
      assertEquals(Arrays.asList("Mine", "Others", "Owners"), invitations.stream().map((i) -> i.get(Invitation.ATTR_INVITEEFIRSTNAME)).collect(Collectors.toList()));
      assertEquals("others@example.com", invitations.get(1).get(Invitation.ATTR_INVITEEEMAIL));
   }

   @Test
   public void testOwnerSeesEveryCode() throws Exception {
      expectInvitations(
            invitation("mbr111", "Members", memberId),
            invitation("ownr11", "Owners", ownerId));
      replay();

      assertEquals(Arrays.asList("mbr111", "ownr11"), codes(invitations(handler.handleRequest(place, request(ownerId)))));
   }

   @Test
   public void testNoCodesWithoutAPersonAsTheActor() throws Exception {
      expectInvitations(invitation("mbr111", "Members", memberId));
      replay();

      PlatformMessage request = PlatformMessage.buildMessage(
            PlaceCapability.PendingInvitationsRequest.instance(),
            Address.platformService("places"),
            Address.fromString(place.getAddress()))
            .isRequestMessage(true)
            .create();

      assertEquals(Arrays.asList("hidden-1"), codes(invitations(handler.handleRequest(place, request))));
   }

   @Test
   public void testEachHiddenCodeHasItsOwnPlaceholder() throws Exception {
      // the iOS app tells the entries in its people list apart by code
      UUID otherMemberId = UUID.randomUUID();
      grants.add(grant(otherMemberId, false));
      expectInvitations(
            invitation("aaa111", "First", otherMemberId),
            invitation("bbb222", "Second", otherMemberId),
            invitation("ccc333", "Third", ownerId));
      replay();

      List<Object> codes = codes(invitations(handler.handleRequest(place, request(memberId))));

      assertEquals(Arrays.asList("hidden-1", "hidden-2", "hidden-3"), codes);
   }

   private void expectInvitations(Invitation... invitations) {
      EasyMock.expect(invitationDao.listForPlace(place.getId())).andReturn(Arrays.asList(invitations));
      EasyMock.expect(grantDao.findForPlace(place.getId())).andReturn(grants);
   }

   private static List<Object> codes(List<Map<String, Object>> invitations) {
      return invitations.stream().map((i) -> i.get(Invitation.ATTR_CODE)).collect(Collectors.toList());
   }

   private PlatformMessage request(UUID from) {
      return PlatformMessage.buildMessage(
            PlaceCapability.PendingInvitationsRequest.instance(),
            Address.clientAddress("android", "session"),
            Address.fromString(place.getAddress()))
            .withActor(Address.platformService(from, "person"))
            .isRequestMessage(true)
            .create();
   }

   private static List<Map<String, Object>> invitations(MessageBody response) {
      return PlaceCapability.PendingInvitationsResponse.getInvitations(response);
   }

   private static List<Object> invitees(MessageBody response) {
      return invitations(response).stream().map((i) -> i.get(Invitation.ATTR_INVITEEFIRSTNAME)).collect(Collectors.toList());
   }

   private Invitation invitation(String code, String invitee, UUID inviterId) {
      Invitation invite = new Invitation();
      invite.setCode(code);
      invite.setPlaceId(place.getId().toString());
      invite.setInviteeEmail(invitee.toLowerCase() + "@example.com");
      invite.setInviteeFirstName(invitee);
      invite.setInviteeLastName("Person");
      invite.setInvitorId(inviterId.toString());
      invite.setPlaceOwnerId(ownerId.toString());
      invite.setCreated(new Date());
      return invite;
   }

   private AuthorizationGrant grant(UUID entity, boolean owner) {
      AuthorizationGrant grant = new AuthorizationGrant();
      grant.setEntityId(entity);
      grant.setPlaceId(place.getId());
      grant.setAccountId(place.getAccount());
      grant.setAccountOwner(owner);
      grant.addPermissions("*:*:*");
      return grant;
   }
}
