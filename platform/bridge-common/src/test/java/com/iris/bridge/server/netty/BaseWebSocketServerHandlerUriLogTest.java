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
package com.iris.bridge.server.netty;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Collections;
import java.util.stream.Collectors;

import org.easymock.EasyMock;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import com.google.common.collect.ImmutableSet;
import com.iris.bridge.metrics.BridgeMetrics;
import com.iris.bridge.server.client.ClientFactory;
import com.iris.bridge.server.config.BridgeServerConfig;
import com.iris.bridge.server.http.RequestAuthorizer;
import com.iris.bridge.server.http.RequestHandler;
import com.iris.bridge.server.http.RequestMatcher;
import com.iris.bridge.server.http.Responder;
import com.iris.bridge.server.http.impl.RequestHandlerImpl;
import com.iris.bridge.server.session.SessionFactory;
import com.iris.bridge.server.session.SessionRegistry;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;

/** Request URIs carry one-time tokens and IVR parameters in their query strings, and every request is logged. */
public class BaseWebSocketServerHandlerUriLogTest {
   private static final String TOKEN = "one-time-tok-91c2d3";
   private static final String COOKIE = "session-5e6f7a8b";

   private Logger[] loggers;
   private Level[] levels;
   private ListAppender<ILoggingEvent> appender;
   private EmbeddedChannel channel;

   @Before
   public void setUp() {
      loggers = new Logger[] {
            (Logger) LoggerFactory.getLogger(BaseWebSocketServerHandler.class),
            (Logger) LoggerFactory.getLogger(RequestHandlerImpl.class)
      };
      levels = new Level[loggers.length];
      appender = new ListAppender<>();
      appender.start();
      for(int i = 0; i < loggers.length; i++) {
         levels[i] = loggers[i].getLevel();
         loggers[i].setLevel(Level.TRACE);
         loggers[i].addAppender(appender);
      }
   }

   @After
   public void tearDown() {
      for(int i = 0; i < loggers.length; i++) {
         loggers[i].detachAppender(appender);
         loggers[i].setLevel(levels[i]);
      }
      if(channel != null) {
         channel.finishAndReleaseAll();
      }
   }

   @Test
   public void testQueryValuesAreNotLogged() {
      channel = new EmbeddedChannel(handler(Collections.<RequestHandler>emptySet()));
      channel.writeInbound(request("/web/run?token=" + TOKEN));

      assertLoggedWithoutSecrets("/web/run?token=<redacted>");
   }

   @Test
   public void testFailedAuthorizationDoesNotLogTheRequest() throws Exception {
      // a request whose authorization fails and can't be answered is logged, but not its headers or query
      RequestMatcher matcher = EasyMock.createMock(RequestMatcher.class);
      EasyMock.expect(matcher.matches(EasyMock.anyObject())).andReturn(true).anyTimes();
      RequestAuthorizer authorizer = EasyMock.createMock(RequestAuthorizer.class);
      EasyMock.expect(authorizer.isAuthorized(EasyMock.anyObject(), EasyMock.anyObject())).andReturn(false);
      EasyMock.expect(authorizer.handleFailedAuth(EasyMock.anyObject(), EasyMock.anyObject())).andReturn(false);
      Responder responder = EasyMock.createMock(Responder.class);
      EasyMock.replay(matcher, authorizer, responder);

      channel = new EmbeddedChannel(handler(ImmutableSet.<RequestHandler>of(new RequestHandlerImpl(matcher, authorizer, responder))));
      channel.writeInbound(request("/web/run?token=" + TOKEN));

      assertLoggedWithoutSecrets("Failed to handle authorization failure for request GET /web/run?token=<redacted>");
   }

   private static BaseWebSocketServerHandler handler(java.util.Set<RequestHandler> handlers) {
      SessionFactory sessionFactory = EasyMock.createNiceMock(SessionFactory.class);
      SessionRegistry sessionRegistry = EasyMock.createNiceMock(SessionRegistry.class);
      RequestMatcher webSocketUpgradeMatcher = EasyMock.createNiceMock(RequestMatcher.class);
      RequestAuthorizer sessionAuthorizer = EasyMock.createNiceMock(RequestAuthorizer.class);
      ClientFactory clientFactory = EasyMock.createNiceMock(ClientFactory.class);
      EasyMock.replay(sessionFactory, sessionRegistry, webSocketUpgradeMatcher, sessionAuthorizer, clientFactory);

      return new BaseWebSocketServerHandler(
            new BridgeServerConfig(),
            new BridgeMetrics("test"),
            sessionFactory,
            Collections.emptySet(),
            sessionRegistry,
            handlers,
            webSocketUpgradeMatcher,
            sessionAuthorizer,
            clientFactory
      );
   }

   private static DefaultFullHttpRequest request(String uri) {
      DefaultFullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, uri);
      req.headers().set(HttpHeaderNames.COOKIE, "irisAuthToken=" + COOKIE);
      return req;
   }

   private void assertLoggedWithoutSecrets(String expected) {
      String logged = appender.list.stream().map(ILoggingEvent::getFormattedMessage).collect(Collectors.joining("\n"));
      assertTrue(logged, logged.contains(expected));
      assertFalse(logged, logged.contains(TOKEN));
      assertFalse(logged, logged.contains(COOKIE));
   }
}
