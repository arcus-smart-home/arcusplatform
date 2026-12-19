/*
 * Copyright 2026 Arcus Project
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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import org.easymock.EasyMock;
import org.junit.Test;

import com.codahale.metrics.Counter;
import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.DriverTimeoutException;
import com.datastax.oss.driver.api.core.cql.BatchStatement;
import com.datastax.oss.driver.api.core.cql.BatchableStatement;
import com.datastax.oss.driver.api.core.cql.BoundStatement;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.ResultSet;
import com.datastax.oss.driver.api.core.cql.Row;
import com.datastax.oss.driver.api.core.cql.SimpleStatement;
import com.datastax.oss.driver.api.core.cql.Statement;
import com.datastax.oss.driver.api.core.servererrors.SyntaxError;
import com.google.common.collect.ImmutableMap;
import com.iris.core.dao.AuthorizationGrantDAO;
import com.iris.core.dao.PersonDAO;
import com.iris.core.dao.PreferencesDAO;
import com.iris.core.dao.cassandra.AuthorizationGrantDAOImpl;
import com.iris.core.messaging.memory.InMemoryPlatformMessageBus;
import com.iris.core.platform.PlatformMessageBus;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.PersonCapability;
import com.iris.messages.model.Person;
import com.iris.metrics.IrisMetrics;
import com.iris.population.PlacePopulationCacheManager;
import com.iris.security.authz.AuthorizationGrant;

/**
 * A login with no places, such as an account owner who closed their account and kept their login,
 * can be deleted.  This runs the real Cassandra grant DAO, against a session that has no grants and,
 * like Cassandra, refuses an IN with no list.
 *
 * Once the person is deleted, a failure sweeping their grants doesn't fail the request; a failure
 * before that does.
 */
public class DeleteLoginHandlerTest {
   private static final Pattern EMPTY_IN = Pattern.compile("\\bIN\\b\\s*+(?![(?:])");

   private final List<String> executed = new ArrayList<>();

   @Test
   public void testALoginWithNoPlacesIsDeleted() {
      Person person = person();

      PersonDAO personDao = EasyMock.createMock(PersonDAO.class);
      personDao.delete(person);
      EasyMock.expectLastCall().andAnswer(() -> executed.add("person deleted"));
      // no places, so no deleted events
      PlatformMessageBus bus = EasyMock.createMock(PlatformMessageBus.class);
      EasyMock.replay(personDao, bus);

      MessageBody response = handler(personDao, new AuthorizationGrantDAOImpl(session()), bus).handleRequest(person, deleteLogin(person));

      assertEquals(PersonCapability.DeleteLoginResponse.instance(), response);
      EasyMock.verify(personDao, bus);
      // the sweep comes after the person is deleted, and with no grants it has nothing to delete
      assertEquals(Arrays.asList(
            "SELECT placeId, entityId, accountId, accountOwner, permissions, placeName FROM authorization_grant WHERE entityId = ?",
            "person deleted",
            "SELECT placeId, entityId, accountId, accountOwner, permissions, placeName FROM authorization_grant WHERE entityId = ?"
      ), executed);
   }

   @Test
   public void testASweepFailureAfterTheDeleteStillBootsTheirSessions() {
      Person person = person();
      UUID place = UUID.randomUUID();
      AuthorizationGrantDAO grantDao = EasyMock.createMock(AuthorizationGrantDAO.class);
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(Arrays.asList(grant(person, place)));
      grantDao.removeGrantsForEntity(person.getId());
      EasyMock.expectLastCall().andThrow(new DriverTimeoutException("Query timed out after PT2S"));
      PersonDAO personDao = EasyMock.createMock(PersonDAO.class);
      personDao.delete(person);
      EasyMock.expectLastCall();
      EasyMock.replay(grantDao, personDao);
      InMemoryPlatformMessageBus bus = new InMemoryPlatformMessageBus();
      long failuresBefore = sweepFailures();

      MessageBody response = handler(personDao, grantDao, bus).handleRequest(person, deleteLogin(person));

      // the person is gone, so the request can't be tried again: it succeeds, and the failure is counted
      assertEquals(PersonCapability.DeleteLoginResponse.instance(), response);
      EasyMock.verify(grantDao, personDao);
      PlatformMessage deleted = bus.poll();
      assertEquals(Capability.EVENT_DELETED, deleted.getMessageType());
      assertEquals(place.toString(), deleted.getPlaceId());
      assertEquals(Boolean.TRUE, deleted.getValue().getAttributes().get("bootSession"));
      assertNull(bus.poll());
      assertEquals(failuresBefore + 1, sweepFailures());
   }

   @Test
   public void testAFailedDeleteStillFailsTheRequest() {
      Person person = person();
      AuthorizationGrantDAO grantDao = EasyMock.createMock(AuthorizationGrantDAO.class);
      EasyMock.expect(grantDao.findForEntity(person.getId())).andReturn(Arrays.asList(grant(person, UUID.randomUUID())));
      PersonDAO personDao = EasyMock.createMock(PersonDAO.class);
      personDao.delete(person);
      EasyMock.expectLastCall().andThrow(new DriverTimeoutException("Query timed out after PT2S"));
      EasyMock.replay(grantDao, personDao);
      InMemoryPlatformMessageBus bus = new InMemoryPlatformMessageBus();

      try {
         handler(personDao, grantDao, bus).handleRequest(person, deleteLogin(person));
         fail("expected the delete's failure to fail the request");
      }
      catch(DriverTimeoutException expected) {
         // no sweep, no events
      }

      EasyMock.verify(grantDao, personDao);
      assertNull(bus.poll());
   }

   private static Person person() {
      Person person = new Person();
      person.setId(UUID.randomUUID());
      person.setHasLogin(true);
      person.setEmail("person@example.com");
      return person;
   }

   private static AuthorizationGrant grant(Person person, UUID placeId) {
      AuthorizationGrant grant = new AuthorizationGrant();
      grant.setEntityId(person.getId());
      grant.setPlaceId(placeId);
      grant.setAccountId(UUID.randomUUID());
      grant.setAccountOwner(false);
      return grant;
   }

   private static DeleteLoginHandler handler(PersonDAO personDao, AuthorizationGrantDAO grantDao, PlatformMessageBus bus) {
      PreferencesDAO preferencesDao = EasyMock.createNiceMock(PreferencesDAO.class);
      PlacePopulationCacheManager populationCacheMgr = EasyMock.createNiceMock(PlacePopulationCacheManager.class);
      EasyMock.replay(preferencesDao, populationCacheMgr);
      return new DeleteLoginHandler(personDao, grantDao, preferencesDao, bus, populationCacheMgr);
   }

   private static PlatformMessage deleteLogin(Person person) {
      return PlatformMessage
            .buildRequest(PersonCapability.DeleteLoginRequest.NAME, ImmutableMap.of(), Address.clientAddress("test", "test"), Address.fromString(person.getAddress()))
            .withActor(Address.fromString(person.getAddress()))
            .withCorrelationId("test")
            .create();
   }

   // 0 until the sweep's class is first loaded and registers the counter
   private static long sweepFailures() {
      Counter counter = IrisMetrics.registry().getCounters().get("service.platform.person.grantsweep.failed");
      return counter == null ? 0 : counter.getCount();
   }

   /** A session with nothing in it, recording the CQL of each statement executed. */
   private CqlSession session() {
      CqlSession session = EasyMock.createMock(CqlSession.class);
      EasyMock.expect(session.prepare(EasyMock.anyString()))
            .andAnswer(() -> prepared((String) EasyMock.getCurrentArguments()[0]))
            .anyTimes();
      EasyMock.expect(session.execute(EasyMock.<Statement<?>>anyObject()))
            .andAnswer(() -> execute((Statement<?>) EasyMock.getCurrentArguments()[0]))
            .anyTimes();
      EasyMock.replay(session);
      return session;
   }

   private ResultSet execute(Statement<?> statement) {
      List<Statement<?>> statements = new ArrayList<>();
      if (statement instanceof BatchStatement) {
         for (BatchableStatement<?> child : (BatchStatement) statement) {
            statements.add(child);
         }
      }
      else {
         statements.add(statement);
      }
      for (Statement<?> s : statements) {
         String cql = s instanceof SimpleStatement ? ((SimpleStatement) s).getQuery() : ((BoundStatement) s).getPreparedStatement().getQuery();
         if (EMPTY_IN.matcher(cql).find()) {
            throw new SyntaxError(null, "line 1: no viable alternative at input: " + cql);
         }
         executed.add(cql);
      }
      ResultSet result = EasyMock.createNiceMock(ResultSet.class);
      EasyMock.expect(result.all()).andReturn(Collections.<Row>emptyList()).anyTimes();
      EasyMock.replay(result);
      return result;
   }

   private static PreparedStatement prepared(String query) {
      PreparedStatement[] prepared = new PreparedStatement[1];
      BoundStatement bound = proxy(BoundStatement.class, query, (self, method, args) -> {
         if (method.getName().equals("getPreparedStatement")) {
            return prepared[0];
         }
         // setters return a changed copy
         return method.getReturnType().isInstance(self) ? self : null;
      });
      prepared[0] = proxy(PreparedStatement.class, query, (self, method, args) -> {
         switch (method.getName()) {
         case "bind":
            return bound;
         case "getQuery":
            return query;
         default:
            return null;
         }
      });
      return prepared[0];
   }

   private static <T> T proxy(Class<T> type, String query, InvocationHandler handler) {
      return type.cast(Proxy.newProxyInstance(DeleteLoginHandlerTest.class.getClassLoader(), new Class<?>[] { type }, (self, method, args) -> {
         if (method.getDeclaringClass() == Object.class) {
            switch (method.getName()) {
            case "equals":
               return self == args[0];
            case "hashCode":
               return System.identityHashCode(self);
            default:
               return query;
            }
         }
         return handler.invoke(self, method, args);
      }));
   }
}
