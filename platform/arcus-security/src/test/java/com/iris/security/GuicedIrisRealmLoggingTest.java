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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.UUID;
import java.util.stream.Collectors;

import org.apache.shiro.authc.AuthenticationException;
import org.apache.shiro.authc.IncorrectCredentialsException;
import org.apache.shiro.authc.UnknownAccountException;
import org.apache.shiro.authc.UsernamePasswordToken;
import org.apache.shiro.authc.credential.SimpleCredentialsMatcher;
import org.easymock.EasyMock;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import com.iris.security.credentials.CredentialsHashingStrategy;
import com.iris.security.dao.AuthenticationDAO;
import com.iris.security.dao.AuthorizationDAO;
import com.iris.security.principal.DefaultPrincipal;
import com.iris.security.principal.PrincipalResolver;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * People type their password into the username field, so a failed login must not log what was typed,
 * only where it came from.
 */
public class GuicedIrisRealmLoggingTest {
   // a password with an @ in it passes the email check, so it is looked up
   private static final String TYPED = "Hunter2@typed-in-username";
   // one without an @ can't be an email address, so it isn't
   private static final String TYPED_NOT_EMAIL = "Hunter2-typed-in-username";
   private static final String HOST = "192.0.2.17";

   private Logger logger;
   private Level originalLevel;
   private ListAppender<ILoggingEvent> appender;
   private AuthenticationDAO authenticationDao;
   private GuicedIrisRealm realm;

   @Before
   public void setUp() {
      logger = (Logger) LoggerFactory.getLogger(GuicedIrisRealm.class);
      originalLevel = logger.getLevel();
      logger.setLevel(Level.TRACE);
      appender = new ListAppender<>();
      appender.start();
      logger.addAppender(appender);

      authenticationDao = EasyMock.createMock(AuthenticationDAO.class);
      CredentialsHashingStrategy hashing = EasyMock.createNiceMock(CredentialsHashingStrategy.class);
      EasyMock.expect(hashing.getCredentialsMatcher()).andReturn(new SimpleCredentialsMatcher()).anyTimes();
      EasyMock.replay(hashing);
      realm = new GuicedIrisRealm(authenticationDao, EasyMock.createNiceMock(AuthorizationDAO.class),
            EasyMock.createNiceMock(PrincipalResolver.class), hashing);
   }

   @After
   public void tearDown() {
      logger.detachAppender(appender);
      logger.setLevel(originalLevel);
   }

   @Test
   public void testUnknownAccountDoesNotLogTheUsername() {
      EasyMock.expect(authenticationDao.findLogin(TYPED)).andReturn(null);
      EasyMock.replay(authenticationDao);

      try {
         realm.doGetAuthenticationInfo(new UsernamePasswordToken(TYPED, "password", HOST));
         fail("expected UnknownAccountException");
      }
      catch(UnknownAccountException e) {
         assertFalse(e.getMessage(), e.getMessage().contains(TYPED));
      }
      assertLoggedWithoutUsername("No account found");
   }

   @Test
   public void testLookupErrorDoesNotLogTheUsername() {
      EasyMock.expect(authenticationDao.findLogin(TYPED)).andThrow(new IllegalStateException("cassandra down"));
      EasyMock.replay(authenticationDao);

      try {
         realm.doGetAuthenticationInfo(new UsernamePasswordToken(TYPED, "password", HOST));
         fail("expected AuthenticationException");
      }
      catch(AuthenticationException e) {
         assertFalse(e.getMessage(), e.getMessage().contains(TYPED));
      }
      assertLoggedWithoutUsername("error while authenticating");
   }

   @Test
   public void testUsernameThatIsNotAnEmailIsNotLookedUp() {
      // the strict mock fails on any call
      EasyMock.replay(authenticationDao);

      for(String typed : new String[] { TYPED_NOT_EMAIL, "@" + TYPED_NOT_EMAIL }) {
         try {
            realm.doGetAuthenticationInfo(new UsernamePasswordToken(typed, "password", HOST));
            fail("expected UnknownAccountException");
         }
         catch(UnknownAccountException e) {
            assertEquals("the same answer as an unknown account", "No account found for the username given", e.getMessage());
            assertNull(e.getCause());
         }
      }
      EasyMock.verify(authenticationDao);
      assertLoggedWithoutUsername("No account found", TYPED_NOT_EMAIL);
   }

   @Test
   public void testWrongPasswordDoesNotQuoteTheUsername() {
      Login login = new Login();
      login.setUsername(TYPED);
      login.setPassword("the-real-password");
      PrincipalResolver resolver = EasyMock.createMock(PrincipalResolver.class);
      EasyMock.expect(resolver.resolvePrincipal(login)).andReturn(new DefaultPrincipal(TYPED, UUID.randomUUID()));
      EasyMock.expect(authenticationDao.findLogin(TYPED)).andReturn(login);
      EasyMock.replay(authenticationDao, resolver);
      CredentialsHashingStrategy hashing = EasyMock.createNiceMock(CredentialsHashingStrategy.class);
      EasyMock.expect(hashing.getCredentialsMatcher()).andReturn(new SimpleCredentialsMatcher()).anyTimes();
      EasyMock.replay(hashing);
      realm = new GuicedIrisRealm(authenticationDao, EasyMock.createNiceMock(AuthorizationDAO.class), resolver, hashing);

      try {
         realm.getAuthenticationInfo(new UsernamePasswordToken(TYPED, "wrong", HOST));
         fail("expected IncorrectCredentialsException");
      }
      catch(IncorrectCredentialsException e) {
         // Shiro's own message prints the token, which includes the username
         assertFalse(e.getMessage(), e.getMessage().contains(TYPED));
      }
   }

   private void assertLoggedWithoutUsername(String expected) {
      assertLoggedWithoutUsername(expected, TYPED);
   }

   private void assertLoggedWithoutUsername(String expected, String typed) {
      String logged = appender.list.stream().map(ILoggingEvent::getFormattedMessage).collect(Collectors.joining("\n"));
      assertTrue(logged, logged.contains(expected));
      // where the attempt came from still shows
      assertTrue(logged, logged.contains(HOST));
      assertFalse(logged, logged.contains(typed));
   }
}
