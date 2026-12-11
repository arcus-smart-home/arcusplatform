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

import java.util.Date;
import java.util.Map;
import java.util.UUID;

import com.google.common.base.Objects;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.iris.bridge.metrics.BridgeMetrics;
import com.iris.bridge.server.config.RESTHandlerConfig;
import com.iris.bridge.server.http.HttpSender;
import com.iris.bridge.server.http.annotation.HttpPost;
import com.iris.bridge.server.http.handlers.RESTHandler;
import com.iris.bridge.server.http.impl.auth.AlwaysAllow;
import com.iris.capability.attribute.transform.BeanAttributesTransformer;
import com.iris.core.dao.AuthorizationGrantDAO;
import com.iris.core.dao.InvitationDAO;
import com.iris.core.dao.PersonDAO;
import com.iris.core.dao.PlaceDAO;
import com.iris.core.dao.cassandra.CassandraWriteFailure;
import com.iris.core.dao.exception.EmailInUseException;
import com.iris.core.platform.PlatformMessageBus;
import com.iris.messages.ClientMessage;
import com.iris.messages.MessageBody;
import com.iris.messages.capability.PersonCapability;
import com.iris.messages.errors.ErrorEventException;
import com.iris.messages.errors.Errors;
import com.iris.messages.model.Person;
import com.iris.messages.model.Place;
import com.iris.messages.service.InvitationService;
import com.iris.messages.type.Invitation;
import com.iris.platform.person.InvitationHandlerHelper;

import io.netty.handler.codec.http.HttpResponseStatus;

@Singleton
@HttpPost("/invite/AcceptInvitationCreateLogin")
public class AcceptInvitationCreateLoginRESTHandler extends RESTHandler {

   private final InvitationDAO invitationDao;
   private final PersonDAO personDao;
   private final PlaceDAO placeDao;
   private final AuthorizationGrantDAO authGrantDao;
   private final BeanAttributesTransformer<Person> personTransformer;
   private final PlatformMessageBus bus;

   @Inject
   public AcceptInvitationCreateLoginRESTHandler(
         AlwaysAllow alwaysAllow,
         BridgeMetrics metrics,
         InvitationDAO invitationDao,
         PersonDAO personDao,
         PlaceDAO placeDao,
         AuthorizationGrantDAO authGrantDao,
         BeanAttributesTransformer<Person> personTransformer,
         PlatformMessageBus bus,
         RESTHandlerConfig restHandlerConfig) {

      super(alwaysAllow, new HttpSender(AcceptInvitationCreateLoginRESTHandler.class, metrics),restHandlerConfig);
      this.invitationDao = invitationDao;
      this.personDao = personDao;
      this.placeDao = placeDao;
      this.authGrantDao = authGrantDao;
      this.personTransformer = personTransformer;
      this.bus = bus;
   }

   @Override
   protected MessageBody doHandle(ClientMessage request) throws Exception {
      MessageBody payload = request.getPayload();
      validate(payload);

      String code = InvitationService.AcceptInvitationCreateLoginRequest.getCode(payload);
      String inviteeEmail = InvitationService.AcceptInvitationCreateLoginRequest.getInviteeEmail(payload);

      Invitation invite = invitationDao.find(code);

      if(invite == null || !Objects.equal(InvitationDAO.normalizeEmail(invite.getInviteeEmail()), InvitationDAO.normalizeEmail(inviteeEmail))) {
         throw new ErrorEventException(Errors.CODE_NOT_FOUND, "invitation " + code + " for " + inviteeEmail + " not found");
      }

      // an invitation lets one person in, the same as person:AcceptInvitation
      if(invite.getAccepted() != null || invite.getRejected() != null) {
         throw new ErrorEventException(Errors.CODE_INVALID_REQUEST, "invitation " + code + " has already been accepted or rejected.");
      }

      // sent to an email that had a login then. while that person still has a login, even under
      // another email by now, they accept it in the app, where it's in their pending invitations.
      // this is the error the apps already get when the email has a login, and they show it as
      // such. if the login has been deleted since, they can't log in, so they sign up here
      if(invite.getInviteeId() != null) {
         Person invitee = personDao.findById(UUID.fromString(invite.getInviteeId()));
         if(invitee != null && invitee.getHasLogin()) {
            throw new EmailInUseException(invite.getInviteeEmail());
         }
      }

      if(!InvitationHandlerHelper.inviterHasAccessToPlace(authGrantDao, invite)) {
         throw new ErrorEventException(Errors.CODE_INVALID_REQUEST, "invitation " + code + " is no longer valid, the person who sent it no longer has access to the place");
      }

      Place place = placeDao.findById(UUID.fromString(invite.getPlaceId()));

      if(place == null) {
         throw new ErrorEventException(Errors.CODE_NOT_FOUND, "place " + invite.getPlaceId() + " not found");
      }

      Person person = personTransformer.transform(InvitationService.AcceptInvitationCreateLoginRequest.getPerson(payload));
      // the code and invitee email are all this endpoint asks for, so the login it creates is for the
      // address the invitation was sent to. this ignores case and surrounding spaces, nothing else:
      // equalsIgnoreCase also matched lookalikes such as a dotless i (U+0131) for an i, which the
      // login then kept as a different address
      String invitedEmail = InvitationDAO.normalizeEmail(invite.getInviteeEmail());
      if(!Objects.equal(invitedEmail, InvitationDAO.normalizeEmail(person.getEmail()))) {
         throw new ErrorEventException(Errors.CODE_INVALID_PARAM, "person:email must be the email address invitation " + code + " was sent to");
      }
      // and the login gets the address exactly as it was invited
      person.setEmail(invitedEmail);
      person.setHasLogin(true);
      person.setOwner(false);
      // the request can carry a base:id, but the new person gets one of its own
      person.setId(null);

      // the checks above read the invitation, so another accept could have passed them too. only
      // the one that claims it creates a login. the login doesn't exist yet, so the invitation
      // keeps no record of who accepted it, which nothing reads once it's accepted
      Date claimed = invitationDao.claim(invite, null);
      if(claimed == null) {
         throw new ErrorEventException(Errors.CODE_INVALID_REQUEST, "invitation " + code + " has already been accepted, rejected or cancelled.");
      }
      Person created = null;
      try {
         created = personDao.create(person, InvitationService.AcceptInvitationCreateLoginRequest.getPassword(payload));
         InvitationHandlerHelper.createGrantsUponAcceptingInvitation(authGrantDao, created, place);
      }
      catch(RuntimeException e) {
         // put it back, so the invitee can still accept it: in the app if the email already has a
         // login (or this one was created before the grant failed), or by trying again here
         unclaimUnlessGranted(invite, claimed, created == null ? null : created.getId(), place.getId(), e);
         throw e;
      }
      person = created;

      InvitationHandlerHelper.emitPersonAddedEvent(bus, personTransformer, person, place);
      InvitationHandlerHelper.sendInvitationAcceptedNotifications(bus, invite, place.getPopulation());
      MessageBody response = InvitationService.AcceptInvitationCreateLoginResponse.builder().withPerson(personTransformer.transform(person)).build();
      return response;
   }
   

   /**
    * Puts back an invitation claimed for a person who didn't get access after all. A grant write
    * that failed may have been written anyway, or may be later, and putting the invitation back
    * then would let a second person accept it. So it stays used unless the failure shows the grant
    * wasn't written, or a read shows there is none when the failure doesn't say.
    *
    * @param createdId the person this request created, or null if creating them failed, in which
    *    case no grant write was attempted
    */
   private void unclaimUnlessGranted(Invitation invite, Date claimed, UUID createdId, UUID placeId, RuntimeException cause) {
      try {
         if(createdId != null && mayHaveGranted(createdId, placeId, cause)) {
            return;
         }
         invitationDao.unclaim(invite, claimed);
      }
      catch(RuntimeException unclaimFailure) {
         cause.addSuppressed(unclaimFailure);
      }
   }

   private boolean mayHaveGranted(UUID personId, UUID placeId, RuntimeException failure) {
      switch(CassandraWriteFailure.of(failure)) {
      case NOT_WRITTEN:
         return false;
      case MAY_BE_WRITTEN:
         // the grant is a logged batch: a timeout can mean it's in the batchlog and will be
         // replayed seconds later, or still on its way, so a read now could miss it
         return true;
      default:
         return authGrantDao.findForEntity(personId).stream().anyMatch((g) -> placeId.equals(g.getPlaceId()));
      }
   }

   @Override
	protected HttpResponseStatus overrideErrorResponseStatus(Throwable error) {
		if(error instanceof EmailInUseException) {
			return HttpResponseStatus.CONFLICT;
		}
		return super.overrideErrorResponseStatus(error);
	}

	private void validate(MessageBody body) {
      Map<String,Object> person = InvitationService.AcceptInvitationCreateLoginRequest.getPerson(body);
      Errors.assertRequiredParam(person, "person");
      Errors.assertRequiredParam(InvitationService.AcceptInvitationCreateLoginRequest.getCode(body), "invitationCode");
      Errors.assertRequiredParam(InvitationService.AcceptInvitationCreateLoginRequest.getInviteeEmail(body), "inviteeEmail");
      Errors.assertRequiredParam(InvitationService.AcceptInvitationCreateLoginRequest.getPassword(body), "password");
      Errors.assertRequiredParam(person.get(PersonCapability.ATTR_EMAIL), PersonCapability.ATTR_EMAIL);
   }
}

