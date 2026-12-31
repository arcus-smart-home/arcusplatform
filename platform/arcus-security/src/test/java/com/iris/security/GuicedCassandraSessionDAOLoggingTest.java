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
package com.iris.security;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Proxy;
import java.util.UUID;

import org.apache.shiro.session.mgt.SimpleSession;
import org.easymock.EasyMock;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.BoundStatement;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.iris.messages.Redaction;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * The session id is the client's credential, so the session DAO's log lines name a session by
 * its fingerprint.
 */
public class GuicedCassandraSessionDAOLoggingTest {
   private Logger logger;
   private Level originalLevel;
   private ListAppender<ILoggingEvent> appender;
   private GuicedCassandraSessionDAO dao;

   @Before
   public void setUp() {
      logger = (Logger) LoggerFactory.getLogger(GuicedCassandraSessionDAO.class);
      originalLevel = logger.getLevel();
      logger.setLevel(Level.TRACE);
      appender = new ListAppender<>();
      appender.start();
      logger.addAppender(appender);

      BoundStatement bound = EasyMock.createNiceMock(BoundStatement.class);
      EasyMock.expect(bound.setConsistencyLevel(EasyMock.anyObject())).andReturn(bound).anyTimes();
      // bind takes varargs, which an EasyMock matcher doesn't cover, so every call returns the bound statement
      PreparedStatement prepared = (PreparedStatement) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[] { PreparedStatement.class },
            (self, method, args) -> method.getName().equals("bind") ? bound : null);
      CqlSession cassandra = EasyMock.createNiceMock(CqlSession.class);
      EasyMock.expect(cassandra.prepare(EasyMock.anyString())).andReturn(prepared).anyTimes();
      EasyMock.replay(bound, cassandra);
      dao = new GuicedCassandraSessionDAO(cassandra);
   }

   @After
   public void tearDown() {
      logger.detachAppender(appender);
      logger.setLevel(originalLevel);
   }

   @Test
   public void testAttributesThatCantBeStoredDontLogTheSessionId() {
      String id = UUID.randomUUID().toString();
      SimpleSession session = new SimpleSession("192.0.2.17");
      session.setId(id);
      session.setAttribute("unserializable", new Object());
      session.setAttribute(42, "non-string key");

      dao.update(session);

      assertEquals(2, appender.list.size());
      for(ILoggingEvent event : appender.list) {
         String logged = event.getFormattedMessage();
         assertFalse(logged, logged.contains(id));
         assertTrue(logged, logged.contains(Redaction.fingerprint(id)));
      }
   }
}
