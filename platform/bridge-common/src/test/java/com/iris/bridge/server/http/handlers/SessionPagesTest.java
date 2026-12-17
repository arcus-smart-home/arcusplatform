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
package com.iris.bridge.server.http.handlers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.easymock.EasyMock;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.iris.bridge.metrics.BridgeMetrics;
import com.iris.bridge.server.client.ClientFactory;
import com.iris.bridge.server.http.health.SessionPagesAuth;
import com.iris.bridge.server.session.ClientToken;
import com.iris.bridge.server.session.Session;
import com.iris.bridge.server.session.SessionRegistry;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.CharsetUtil;
import io.netty.util.ReferenceCountUtil;

public class SessionPagesTest {
   private BridgeMetrics metrics;
   private SessionRegistry registry;
   private ClientFactory factory;
   private Session session;
   private SessionPagesAuth auth;
   private EmbeddedChannel channel;
   private ChannelHandlerContext ctx;

   @Before
   public void setUp() {
      metrics = EasyMock.createNiceMock(BridgeMetrics.class);
      // strict: any call the test didn't expect fails it
      registry = EasyMock.createStrictMock(SessionRegistry.class);
      factory = EasyMock.createStrictMock(ClientFactory.class);
      session = EasyMock.createStrictMock(Session.class);
      auth = new SessionPagesAuth(metrics);
      channel = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
      ctx = channel.pipeline().firstContext();
   }

   @After
   public void tearDown() {
      channel.finishAndReleaseAll();
   }

   @Test
   public void testOffByDefault() {
      assertFalse(auth.isEnabled());
   }

   @Test
   public void testSessionsPageNotFoundWhenOff() throws Exception {
      EasyMock.replay(metrics, registry, factory, session);

      sessionsPage().handleRequest(get("/sessions"), ctx);

      assertEquals(HttpResponseStatus.NOT_FOUND, responseStatus());
      EasyMock.verify(registry, factory, session);
   }

   @Test
   public void testSessionActionNotFoundWhenOff() throws Exception {
      EasyMock.replay(metrics, registry, factory, session);

      sessionAction().handleRequest(post("token=abc&action=DISCONNECT"), ctx);

      assertEquals(HttpResponseStatus.NOT_FOUND, responseStatus());
      EasyMock.verify(registry, factory, session);
   }

   @Test
   public void testSessionActionDisconnectsWhenOn() throws Exception {
      auth.setEnabled(true);
      EasyMock.expect(registry.getSession(EasyMock.anyObject(ClientToken.class))).andReturn(session);
      session.destroy();
      EasyMock.expectLastCall();
      EasyMock.replay(metrics, registry, factory, session);

      sessionAction().handleRequest(post("token=abc&action=DISCONNECT"), ctx);

      assertEquals(HttpResponseStatus.FOUND, responseStatus());
      EasyMock.verify(registry, factory, session);
   }

   private ClientSessionsPage sessionsPage() {
      return new ClientSessionsPage(registry, auth, metrics, factory) {{ init(); }};
   }

   private AdHocSessionAction sessionAction() {
      return new AdHocSessionAction(registry, factory, auth, metrics) {{ init(); }};
   }

   private HttpResponseStatus responseStatus() {
      Object out = channel.readOutbound();
      try {
         return ((HttpResponse) out).status();
      }
      finally {
         ReferenceCountUtil.release(out);
      }
   }

   private static FullHttpRequest get(String uri) {
      return new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, uri);
   }

   private static FullHttpRequest post(String form) {
      FullHttpRequest req = new DefaultFullHttpRequest(
            HttpVersion.HTTP_1_1, HttpMethod.POST, "/adhocsession", Unpooled.copiedBuffer(form, CharsetUtil.UTF_8));
      req.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/x-www-form-urlencoded");
      req.headers().set(HttpHeaderNames.CONTENT_LENGTH, req.content().readableBytes());
      return req;
   }
}
