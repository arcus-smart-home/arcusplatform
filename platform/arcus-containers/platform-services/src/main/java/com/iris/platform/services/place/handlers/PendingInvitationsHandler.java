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

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.iris.core.dao.AuthorizationGrantDAO;
import com.iris.core.dao.InvitationDAO;
import com.iris.core.platform.ContextualRequestMessageHandler;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.PersonCapability;
import com.iris.messages.capability.PlaceCapability;
import com.iris.messages.model.Place;
import com.iris.messages.type.Invitation;
import com.iris.security.authz.AuthorizationGrant;

@Singleton
public class PendingInvitationsHandler implements ContextualRequestMessageHandler<Place> {

   private final InvitationDAO invitationDao;
   private final AuthorizationGrantDAO authGrantDao;

   @Inject
   public PendingInvitationsHandler(InvitationDAO invitationDao, AuthorizationGrantDAO authGrantDao) {
      this.invitationDao = invitationDao;
      this.authGrantDao = authGrantDao;
   }

   @Override
   public String getMessageType() {
      return PlaceCapability.PendingInvitationsRequest.NAME;
   }

   @Override
   public MessageBody handleRequest(Place context, PlatformMessage msg) {
      List<Invitation> invitations = invitationDao.listForPlace(context.getId());
      List<AuthorizationGrant> grants = authGrantDao.findForPlace(context.getId());
      // who has access here, to leave out invitations that accepting would refuse because their
      // sender has lost access, as GetInvitation does
      Set<String> withAccess = grants.stream()
            .map((g) -> g.getEntityId().toString())
            .collect(Collectors.toSet());
      // a code is all it takes to accept an invitation, so everyone at the place sees who is
      // invited but only the sender and the account owner see the code
      String caller = callerId(msg);
      boolean callerOwns = caller != null && grants.stream().anyMatch((g) -> g.isAccountOwner() && caller.equals(g.getEntityId().toString()));
      return PlaceCapability.PendingInvitationsResponse.builder()
            .withInvitations(
                  invitations.stream()
                  .filter((i) -> { return i.getAccepted() == null && i.getRejected() == null; })
                  .filter((i) -> withAccess.contains(i.getInvitorId()))
                  .map((i) -> callerOwns || (caller != null && caller.equals(i.getInvitorId())) ? i.toMap() : withoutCode(i))
                  .collect(Collectors.toList()))
            .build();
   }

   private static String callerId(PlatformMessage msg) {
      Address actor = msg.getActor();
      if(actor == null || !PersonCapability.NAMESPACE.equals(actor.getGroup()) || actor.getId() == null) {
         return null;
      }
      return actor.getId().toString();
   }

   /**
    * The invitation with an empty code. Empty rather than left out, since the iOS app identifies
    * each entry in its people list by the code and force-unwraps it.
    */
   private static Map<String, Object> withoutCode(Invitation invitation) {
      Map<String, Object> attributes = new HashMap<>(invitation.toMap());
      attributes.put(Invitation.ATTR_CODE, "");
      return attributes;
   }

}

