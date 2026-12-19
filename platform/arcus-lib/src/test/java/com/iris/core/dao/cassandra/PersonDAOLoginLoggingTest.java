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
package com.iris.core.dao.cassandra;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;

import org.apache.shiro.authc.AuthenticationException;
import org.apache.shiro.authc.UnknownAccountException;
import org.apache.shiro.authc.UsernamePasswordToken;
import org.apache.shiro.authc.credential.SimpleCredentialsMatcher;
import org.easymock.EasyMock;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import com.iris.core.dao.PasskeyDAO;
import com.iris.core.dao.PersonPlaceAssocDAO;
import com.iris.security.GuicedIrisRealm;
import com.iris.security.credentials.CredentialsHashingStrategy;
import com.iris.security.crypto.AES;
import com.iris.security.dao.AuthorizationDAO;
import com.iris.security.principal.PrincipalResolver;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;

/**
 * People type their password into the username field. A login goes from the realm to
 * PersonDAOImpl.findLogin, which parses the username as an email address, so this runs the
 * real lookup (with no Cassandra behind it) and checks that what was typed shows up in no
 * log line and no exception, and that the answer is the same as for an unknown account.
 */
public class PersonDAOLoginLoggingTest {
   private static final String TYPED = "Hunter2-typed-in-username";
   private static final String HOST = "192.0.2.17";

   private Logger logger;
   private Level originalLevel;
   private ListAppender<ILoggingEvent> appender;
   private RecordingCqlSession cassandra;
   private GuicedIrisRealm realm;

   @Before
   public void setUp() {
      // everything the platform logs, at every level
      logger = (Logger) LoggerFactory.getLogger("com.iris");
      originalLevel = logger.getLevel();
      logger.setLevel(Level.TRACE);
      appender = new ListAppender<>();
      appender.start();
      logger.addAppender(appender);

      cassandra = new RecordingCqlSession();
      PersonDAOImpl dao = new PersonDAOImpl(cassandra.session, EasyMock.createNiceMock(AES.class),
            EasyMock.createNiceMock(PersonPlaceAssocDAO.class), EasyMock.createNiceMock(PasskeyDAO.class));

      CredentialsHashingStrategy hashing = EasyMock.createNiceMock(CredentialsHashingStrategy.class);
      EasyMock.expect(hashing.getCredentialsMatcher()).andReturn(new SimpleCredentialsMatcher()).anyTimes();
      EasyMock.replay(hashing);
      realm = new GuicedIrisRealm(dao, EasyMock.createNiceMock(AuthorizationDAO.class),
            EasyMock.createNiceMock(PrincipalResolver.class), hashing);
   }

   @After
   public void tearDown() {
      logger.detachAppender(appender);
      logger.setLevel(originalLevel);
   }

   @Test
   public void testUsernameThatIsNotAnEmailIsNotLogged() {
      AuthenticationException unknown = login("nobody@example.com");
      assertTrue(unknown.toString(), unknown instanceof UnknownAccountException);
      int lookups = cassandra.executed.size();
      appender.list.clear();

      for(String typed : new String[] { TYPED, "@" + TYPED }) {
         AuthenticationException e = login(typed);

         // the same answer as an unknown account
         assertSame(unknown.getClass(), e.getClass());
         assertEquals(unknown.getMessage(), e.getMessage());
         assertFalse(typed, mentions(e, TYPED));
      }

      // it was never looked up
      assertEquals(cassandra.executed.toString(), lookups, cassandra.executed.size());

      assertFalse("nothing logged", appender.list.isEmpty());
      for(ILoggingEvent event : appender.list) {
         assertFalse(event.toString(), event.getFormattedMessage().contains(TYPED));
         assertFalse(event.toString(), mentions(event.getThrowableProxy(), TYPED));
      }
   }

   private AuthenticationException login(String username) {
      try {
         realm.getAuthenticationInfo(new UsernamePasswordToken(username, "password", HOST));
      }
      catch(AuthenticationException e) {
         return e;
      }
      fail("expected the login to fail");
      return null;
   }

   private static boolean mentions(Throwable e, String text) {
      List<Throwable> seen = new ArrayList<>();
      for(Throwable t = e; t != null && !seen.contains(t); t = t.getCause()) {
         seen.add(t);
         if(String.valueOf(t).contains(text)) {
            return true;
         }
      }
      return false;
   }

   private static boolean mentions(IThrowableProxy proxy, String text) {
      for(IThrowableProxy p = proxy; p != null; p = p.getCause()) {
         if(String.valueOf(p.getMessage()).contains(text)) {
            return true;
         }
      }
      return false;
   }
}
