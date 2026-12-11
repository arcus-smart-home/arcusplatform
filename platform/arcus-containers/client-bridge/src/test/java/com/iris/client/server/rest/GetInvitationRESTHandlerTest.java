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
import java.util.UUID;

import org.easymock.EasyMock;
import org.junit.Test;

import com.google.inject.Inject;
import com.iris.bridge.metrics.BridgeMetrics;
import com.iris.bridge.server.config.RESTHandlerConfig;
import com.iris.bridge.server.http.impl.auth.AlwaysAllow;
import com.iris.core.dao.AuthorizationGrantDAO;
import com.iris.core.dao.InvitationDAO;
import com.iris.messages.ClientMessage;
import com.iris.messages.MessageBody;
import com.iris.messages.errors.ErrorEventException;
import com.iris.messages.errors.Errors;
import com.iris.messages.service.InvitationService;
import com.iris.messages.type.Invitation;
import com.iris.security.authz.AuthorizationGrant;
import com.iris.test.IrisMockTestCase;
import com.iris.test.Mocks;

/**
 * GetInvitation only offers an invitation that accepting would take: pending, and sent by
 * someone who still has access to the place.
 */
@Mocks({InvitationDAO.class, AuthorizationGrantDAO.class, BridgeMetrics.class})
public class GetInvitationRESTHandlerTest extends IrisMockTestCase {
   private static final String CODE = "abc123";
   private static final String INVITEE_EMAIL = "invitee@example.com";

   @Inject private InvitationDAO invitationDao;
   @Inject private AuthorizationGrantDAO grantDao;
   @Inject private BridgeMetrics metrics;

   private GetInvitationRESTHandler handler;
   private UUID placeId;
   private UUID inviterId;
   private Invitation invite;

   @Override
   public void setUp() throws Exception {
      super.setUp();
      handler = new GetInvitationRESTHandler(new AlwaysAllow(), metrics, invitationDao, grantDao, new RESTHandlerConfig());

      placeId = UUID.randomUUID();
      inviterId = UUID.randomUUID();

      invite = new Invitation();
      invite.setCode(CODE);
      invite.setPlaceId(placeId.toString());
      invite.setInviteeEmail(INVITEE_EMAIL);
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
   public void testReturnsPendingInvitation() throws Exception {
      EasyMock.expect(invitationDao.find(CODE)).andReturn(invite);
      EasyMock.expect(grantDao.findForEntity(inviterId)).andReturn(grantAt(inviterId, placeId)).anyTimes();
      replay();

      MessageBody response = handler.doHandle(request());

      assertEquals(InvitationService.GetInvitationResponse.NAME, response.getMessageType());
      assertEquals(CODE, InvitationService.GetInvitationResponse.getInvitation(response).get(Invitation.ATTR_CODE));
   }

   @Test
   public void testIgnoresCaseAndSpacesInTheEmail() throws Exception {
      EasyMock.expect(invitationDao.find(CODE)).andReturn(invite);
      EasyMock.expect(grantDao.findForEntity(inviterId)).andReturn(grantAt(inviterId, placeId)).anyTimes();
      replay();

      MessageBody response = handler.doHandle(request(" Invitee@Example.COM\t"));

      assertEquals(CODE, InvitationService.GetInvitationResponse.getInvitation(response).get(Invitation.ATTR_CODE));
   }

   @Test
   public void testHidesInvitationWhenInviterNoLongerHasAccess() throws Exception {
      EasyMock.expect(invitationDao.find(CODE)).andReturn(invite);
      // the inviter still has a grant, but at another place
      EasyMock.expect(grantDao.findForEntity(inviterId)).andReturn(grantAt(inviterId, UUID.randomUUID()));
      replay();

      assertNotFound();
   }

   @Test
   public void testHidesAcceptedInvitation() throws Exception {
      invite.setAccepted(new Date());
      EasyMock.expect(invitationDao.find(CODE)).andReturn(invite);
      replay();

      assertNotFound();
   }

   @Test
   public void testHidesRejectedInvitation() throws Exception {
      invite.setRejected(new Date());
      EasyMock.expect(invitationDao.find(CODE)).andReturn(invite);
      replay();

      assertNotFound();
   }

   private void assertNotFound() throws Exception {
      try {
         handler.doHandle(request());
         fail("expected the invitation to be hidden");
      }
      catch(ErrorEventException e) {
         assertEquals(Errors.CODE_NOT_FOUND, e.getCode());
      }
   }

   private ClientMessage request() {
      return request(INVITEE_EMAIL);
   }

   private ClientMessage request(String inviteeEmail) {
      MessageBody body = InvitationService.GetInvitationRequest.builder()
            .withCode(CODE)
            .withInviteeEmail(inviteeEmail)
            .build();
      return ClientMessage.builder().withPayload(body).create();
   }

   private static List<AuthorizationGrant> grantAt(UUID entity, UUID placeId) {
      AuthorizationGrant grant = new AuthorizationGrant();
      grant.setEntityId(entity);
      grant.setPlaceId(placeId);
      grant.addPermissions("*:*:*");
      return Arrays.asList(grant);
   }
}
