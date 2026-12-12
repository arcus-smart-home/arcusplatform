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
package com.iris.platform.services.account.handlers;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import org.easymock.EasyMock;
import org.junit.Test;

import com.codahale.metrics.Counter;
import com.datastax.oss.driver.api.core.DriverTimeoutException;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.inject.Inject;
import com.iris.core.dao.AccountDAO;
import com.iris.core.dao.ApiKeyDAO;
import com.iris.core.dao.AuthorizationGrantDAO;
import com.iris.core.dao.PersonDAO;
import com.iris.core.dao.PersonPlaceAssocDAO;
import com.iris.core.dao.PlaceDAO;
import com.iris.core.dao.PreferencesDAO;
import com.iris.core.messaging.memory.InMemoryMessageModule;
import com.iris.core.messaging.memory.InMemoryPlatformMessageBus;
import com.iris.messages.ErrorEvent;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.AccountCapability;
import com.iris.messages.capability.Capability;
import com.iris.messages.model.Account;
import com.iris.messages.model.Fixtures;
import com.iris.messages.model.Person;
import com.iris.messages.model.Place;
import com.iris.messages.type.PlaceAccessDescriptor;
import com.iris.messages.type.Population;
import com.iris.metrics.IrisMetrics;
import com.iris.platform.services.PersonDeleter;
import com.iris.platform.services.PlaceDeleter;
import com.iris.population.PlacePopulationCacheManager;
import com.iris.security.authz.AuthorizationGrant;
import com.iris.test.IrisMockTestCase;
import com.iris.test.Mocks;
import com.iris.test.Modules;

@Mocks({
   AccountDAO.class,
   ApiKeyDAO.class,
   PersonDAO.class,
   AuthorizationGrantDAO.class,
   PreferencesDAO.class,
   PersonPlaceAssocDAO.class,
   PlaceDAO.class,
   PlacePopulationCacheManager.class
})
@Modules({InMemoryMessageModule.class})
public class TestAccountDeleteHandler extends IrisMockTestCase {

   private static final Address clientAddress = Address.clientAddress("test", "test");

   @Inject AccountDAO accountDao;
   @Inject ApiKeyDAO apiKeyDao;
   @Inject PersonDAO personDao;
   @Inject AuthorizationGrantDAO authGrantDao;
   @Inject PreferencesDAO preferencesDao;
   @Inject PlaceDAO placeDao;
   @Inject PlacePopulationCacheManager mockPopulationCacheMgr;
   @Inject PersonPlaceAssocDAO personPlaceAssocDao;
   @Inject InMemoryPlatformMessageBus bus;

   private Account account;
   private Person person;
   private AccountDeleteHandler handler;
   private Place place;
   private final List<String> ownerDeletion = new ArrayList<>();


   @Override
   public void setUp() throws Exception {
      super.setUp();
      account = new Account();
      account.setId(UUID.randomUUID());

      place = new Place();
      place.setAccount(account.getId());
      place.setId(UUID.randomUUID());

      account.setPlaceIDs(ImmutableSet.of(place.getId()));
      account.setOwner(UUID.randomUUID());

      person = Fixtures.createPerson();
      person.setId(account.getOwner());
      person.setAccountId(account.getId());

      PlaceDeleter placeDeleter = new PlaceDeleter(
            accountDao,
            placeDao,
            personDao,
            authGrantDao,
            apiKeyDao,
            preferencesDao,
            new PersonDeleter(accountDao, personDao, placeDao, authGrantDao, preferencesDao, bus, mockPopulationCacheMgr),
            bus);

      EasyMock.expect(mockPopulationCacheMgr.getPopulationByPlaceId(EasyMock.anyString())).andReturn(Population.NAME_GENERAL).anyTimes();

      handler = new AccountDeleteHandler(accountDao, personDao, personPlaceAssocDao, authGrantDao, preferencesDao, placeDeleter, bus, mockPopulationCacheMgr);
   }

   @Override
   public void tearDown() throws Exception {
      verify();
      super.tearDown();
   }

   @Test
   public void testDeleteDeletingLogin() throws Exception {
      assertSuccessfulDelete(true);
   }

   @Test
   public void testDeleteNotDeletingLogin() throws Exception {
      assertSuccessfulDelete(false);
   }

   @Test
   public void testDeleteNotDeletingLoginNull() throws Exception {
      assertSuccessfulDelete(null);
   }

   @Test
   public void testOwnerGrantSweepFailureStillBootsTheirSessions() throws Exception {
      long failuresBefore = sweepFailures();
      expectAccountAndPlaceDeleted(true);
      preferencesDao.deleteForPerson(account.getOwner());
      EasyMock.expectLastCall();
      personDao.delete(person);
      EasyMock.expectLastCall();
      authGrantDao.removeGrantsForEntity(account.getOwner());
      EasyMock.expectLastCall().andThrow(new DriverTimeoutException("Query timed out after PT2S"));
      replay();

      PlatformMessage request = createDelete(true);
      MessageBody body = handler.handleRequest(account, request);

      // the owner is gone, so the request can't be tried again: it succeeds, the failure is counted, and
      // the owner's sessions are still booted
      assertEquals("EmptyMessage", body.getMessageType());
      assertEquals(failuresBefore + 1, sweepFailures());
      assertEquals(Arrays.asList(request.getPlaceId()), ownerBootedAt(drain()));
   }

   @Test
   public void testOwnerDeleteFailureFailsTheRequest() throws Exception {
      long failuresBefore = sweepFailures();
      expectAccountAndPlaceDeleted(true);
      preferencesDao.deleteForPerson(account.getOwner());
      EasyMock.expectLastCall();
      personDao.delete(person);
      EasyMock.expectLastCall().andThrow(new DriverTimeoutException("Query timed out after PT2S"));
      replay();

      MessageBody body = handler.handleRequest(account, createDelete(true));

      // no sweep (tearDown verifies the mocks), and no boot
      assertTrue(body instanceof ErrorEvent);
      assertEquals("account.delete.failed", ((ErrorEvent) body).getCode());
      assertEquals(failuresBefore, sweepFailures());
      assertEquals(Collections.emptyList(), ownerBootedAt(drain()));
   }

   private void expectAccountAndPlaceDeleted(boolean deleteLogin) {
      accountDao.delete(account);
      EasyMock.expectLastCall();
      EasyMock.expect(personDao.findById(account.getOwner())).andReturn(person);
      EasyMock.expect(placeDao.findById(place.getId())).andReturn(place);
      EasyMock.expect(accountDao.findById(account.getId())).andReturn(null);
      EasyMock.expect(authGrantDao.findForPlace(place.getId())).andReturn(ImmutableList.<AuthorizationGrant>of());
      if (deleteLogin) {
         EasyMock.expect(personPlaceAssocDao.listPlaceAccessForPerson(person.getId())).andReturn(ImmutableList.<PlaceAccessDescriptor>of());
      }
      apiKeyDao.deleteForPlace(place.getId());
      EasyMock.expectLastCall();
      authGrantDao.removeForPlace(place.getId());
      EasyMock.expectLastCall();
      placeDao.delete(place);
      EasyMock.expectLastCall();
   }

   private List<PlatformMessage> drain() {
      List<PlatformMessage> sent = new ArrayList<>();
      PlatformMessage message;
      while((message = bus.poll()) != null) {
         sent.add(message);
      }
      return sent;
   }

   // the places the owner's deleted event, which closes their sessions, went to
   private List<String> ownerBootedAt(List<PlatformMessage> sent) {
      List<String> places = new ArrayList<>();
      for(PlatformMessage message : sent) {
         if(Capability.EVENT_DELETED.equals(message.getMessageType())
               && person.getAddress().equals(message.getSource().getRepresentation())
               && Boolean.TRUE.equals(message.getValue().getAttributes().get("bootSession"))) {
            places.add(message.getPlaceId());
         }
      }
      return places;
   }

   // 0 until the sweep's class is first loaded and registers the counter
   private static long sweepFailures() {
      Counter counter = IrisMetrics.registry().getCounters().get("service.platform.person.grantsweep.failed");
      return counter == null ? 0 : counter.getCount();
   }

   private void assertSuccessfulDelete(Boolean deleteLogin) throws Exception {
      expectAccountAndPlaceDeleted(Boolean.TRUE.equals(deleteLogin));

      if(Boolean.TRUE.equals(deleteLogin)) {
         preferencesDao.deleteForPerson(account.getOwner());
         EasyMock.expectLastCall();
         personDao.delete(person);
         EasyMock.expectLastCall().andAnswer(() -> ownerDeletion.add("person deleted"));
         authGrantDao.removeGrantsForEntity(account.getOwner());
         EasyMock.expectLastCall().andAnswer(() -> ownerDeletion.add("grants swept"));
      } else {
         EasyMock.expect(personDao.update(person)).andReturn(person);
         EasyMock.expect(authGrantDao.findForEntity(account.getOwner())).andReturn(Collections.emptyList());
      }

      replay();

      MessageBody body = handler.handleRequest(account, createDelete(deleteLogin));

      assertEquals("EmptyMessage", body.getMessageType());
      PlatformMessage msg = null;
      boolean done = false;
      boolean foundAccountDeletedEvent = false;
      boolean foundPlaceDeletedEvent = false;
      while(!done) {
         try{
            msg = bus.take();
            if(msg.getMessageType().equalsIgnoreCase(Capability.EVENT_DELETED)){
               if(account.getAddress().equals(msg.getSource().getRepresentation())) {
                  foundAccountDeletedEvent = true;
               }else if(place.getAddress().equals(msg.getSource().getRepresentation())) {
                  foundPlaceDeletedEvent = true;
               }
            }
         }catch(Exception e) {
            done = true;
         }
      }
      assertTrue("There should be an Account Deleted event", foundAccountDeletedEvent);
      assertTrue("There should be a Place Deleted event", foundPlaceDeletedEvent);
      if(Boolean.TRUE.equals(deleteLogin)) {
         // the owner's grants are swept after the owner is deleted, as PersonDeleter does
         assertEquals(Arrays.asList("person deleted", "grants swept"), ownerDeletion);
      }

   }

   private PlatformMessage createDelete(Boolean deleteLogin) {
      MessageBody body = AccountCapability.DeleteRequest.builder()
            .withDeleteOwnerLogin(deleteLogin)
            .build();
      return PlatformMessage.buildMessage(body, clientAddress, Address.fromString(account.getAddress()))
            .withCorrelationId("correlationid")
            .isRequestMessage(true)
            .withPlaceId(UUID.randomUUID())
            .withPopulation(Population.NAME_GENERAL)
            .create();
   }
}
