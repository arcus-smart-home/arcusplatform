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

import java.util.UUID;

import org.easymock.Capture;
import org.easymock.EasyMock;
import org.junit.Test;

import com.google.common.collect.ImmutableMap;
import com.google.inject.Inject;
import com.iris.core.dao.AccountDAO;
import com.iris.core.dao.HubDAO;
import com.iris.core.dao.HubRegistrationDAO;
import com.iris.core.messaging.memory.InMemoryMessageModule;
import com.iris.messages.MessageBody;
import com.iris.messages.MessageConstants;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.HubCapability;
import com.iris.messages.capability.PersonCapability;
import com.iris.messages.capability.PlaceCapability;
import com.iris.messages.capability.PlaceCapability.RegisterHubV2Response;
import com.iris.messages.errors.ErrorEventException;
import com.iris.messages.errors.Errors;
import com.iris.messages.model.Account;
import com.iris.messages.model.Fixtures;
import com.iris.messages.model.Hub;
import com.iris.messages.model.Place;
import com.iris.platform.model.ModelEntity;
import com.iris.population.PlacePopulationCacheManager;
import com.iris.security.authz.AuthzUtil;
import com.iris.test.IrisMockTestCase;
import com.iris.test.Mocks;
import com.iris.test.Modules;

/**
 * The v1 place:RegisterHub request. Only the place's account owner can register a hub, and a place can't
 * get a second one.
 */
@Mocks({
   AccountDAO.class,
   HubDAO.class,
   HubRegistrationDAO.class,
   PlacePopulationCacheManager.class
})
@Modules({ InMemoryMessageModule.class })
public class RegisterHubHandlerTest extends IrisMockTestCase {
   private static final String HUB_ID = "LWW-1000";

   @Inject private AccountDAO accountDao;
   @Inject private HubDAO hubDao;
   @Inject private HubRegistrationDAO hubRegistrationDao;
   @Inject private PlacePopulationCacheManager populationCacheMgr;
   @Inject private RegisterHubHandler handler;

   private Place place;
   private UUID ownerId;

   @Override
   public void setUp() throws Exception {
      super.setUp();

      place = Fixtures.createPlace();
      place.setId(UUID.randomUUID());
      ownerId = UUID.randomUUID();
      Account account = Fixtures.createAccount();
      account.setId(place.getAccount());
      account.setOwner(ownerId);
      EasyMock.expect(accountDao.findById(place.getAccount())).andReturn(account).anyTimes();
      EasyMock.expect(populationCacheMgr.getPopulationByPlaceId(EasyMock.anyString())).andReturn(place.getPopulation()).anyTimes();
   }

   @Test
   public void testOwnerRegistersAHub() {
      EasyMock.expect(hubDao.findById(HUB_ID)).andReturn(unregisteredHub());
      EasyMock.expect(hubDao.findHubForPlace(place.getId())).andReturn(null);
      Capture<Hub> saved = EasyMock.newCapture();
      EasyMock.expect(hubDao.save(EasyMock.capture(saved))).andAnswer(saved::getValue);
      EasyMock.expect(hubRegistrationDao.findById(HUB_ID)).andReturn(null);
      replay();

      MessageBody response = handler.handleRequest(place, request(ownerId));

      assertEquals(PlaceCapability.RegisterHubResponse.instance(), response);
      assertEquals(place.getId(), saved.getValue().getPlace());
      assertEquals(place.getAccount(), saved.getValue().getAccount());
      assertEquals(HubCapability.REGISTRATIONSTATE_REGISTERED, saved.getValue().getRegistrationState());
      verify();
   }

   @Test
   public void testGuestCannotRegisterAHub() {
      EasyMock.expect(hubDao.findById(HUB_ID)).andReturn(unregisteredHub()).anyTimes();
      EasyMock.expect(hubDao.findHubForPlace(place.getId())).andReturn(null).anyTimes();
      Capture<Hub> saved = EasyMock.newCapture();
      EasyMock.expect(hubDao.save(EasyMock.capture(saved))).andAnswer(saved::getValue).anyTimes();
      EasyMock.expect(hubRegistrationDao.findById(HUB_ID)).andReturn(null).anyTimes();
      replay();

      assertError(request(UUID.randomUUID()), AuthzUtil.UNAUTHORIZED_CODE);
      assertFalse("the hub was registered to the place", saved.hasCaptured());
   }

   @Test
   public void testRequestWithoutAnActorIsRefused() {
      replay();

      assertError(PlatformMessage.builder()
            .withPayload(MessageBody.buildMessage(MessageConstants.MSG_REGISTER_HUB, ImmutableMap.of("hubId", HUB_ID)))
            .from(Fixtures.createClientAddress())
            .create(), Errors.CODE_INVALID_REQUEST);
      verify();
   }

   @Test
   public void testSecondHubIsRefused() {
      EasyMock.expect(hubDao.findById(HUB_ID)).andReturn(unregisteredHub());
      Hub existing = Fixtures.createHub();
      existing.setPlace(place.getId());
      existing.setAccount(place.getAccount());
      existing.setRegistrationState(HubCapability.REGISTRATIONSTATE_REGISTERED);
      EasyMock.expect(hubDao.findHubForPlace(place.getId())).andReturn(existing);
      replay();

      assertError(request(ownerId), RegisterHubV2Response.CODE_ERROR_REGISTER_ACTIVEHUB);
      verify();
   }

   @Test
   public void testReregisteringTheSameHubSucceeds() {
      Hub hub = unregisteredHub();
      hub.setPlace(place.getId());
      hub.setAccount(place.getAccount());
      hub.setRegistrationState(HubCapability.REGISTRATIONSTATE_REGISTERED);
      EasyMock.expect(hubDao.findById(HUB_ID)).andReturn(hub);
      ModelEntity model = new ModelEntity();
      model.setAttribute(HubCapability.ATTR_ID, HUB_ID);
      model.setAttribute(Capability.ATTR_ADDRESS, Address.hubService(HUB_ID, HubCapability.NAMESPACE).getRepresentation());
      model.setAttribute(HubCapability.ATTR_PLACE, place.getId().toString());
      EasyMock.expect(hubDao.findHubModel(HUB_ID)).andReturn(model);
      replay();

      MessageBody response = handler.handleRequest(place, request(ownerId));

      assertEquals(PlaceCapability.RegisterHubResponse.instance(), response);
      verify();
   }

   private Hub unregisteredHub() {
      Hub hub = Fixtures.createHub();
      hub.setId(HUB_ID);
      hub.setAccount(null);
      hub.setPlace(null);
      hub.setRegistrationState(HubCapability.REGISTRATIONSTATE_UNREGISTERED);
      return hub;
   }

   private PlatformMessage request(UUID actor) {
      return PlatformMessage.builder()
            .withPayload(MessageBody.buildMessage(MessageConstants.MSG_REGISTER_HUB, ImmutableMap.of("hubId", HUB_ID)))
            .from(Fixtures.createClientAddress())
            .withActor(Address.platformService(actor, PersonCapability.NAMESPACE))
            .create();
   }

   private void assertError(PlatformMessage request, String code) {
      try {
         handler.handleRequest(place, request);
         fail("expected " + code);
      }
      catch(ErrorEventException e) {
         assertEquals(code, e.getCode());
      }
   }
}
