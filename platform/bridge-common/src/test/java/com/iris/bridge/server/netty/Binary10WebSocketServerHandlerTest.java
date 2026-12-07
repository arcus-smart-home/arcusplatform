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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.easymock.EasyMock;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.iris.bridge.metrics.BridgeMetrics;
import com.iris.bridge.server.client.ClientFactory;
import com.iris.bridge.server.config.BridgeServerConfig;
import com.iris.bridge.server.http.RequestAuthorizer;
import com.iris.bridge.server.http.RequestMatcher;
import com.iris.bridge.server.session.Session;
import com.iris.bridge.server.session.SessionFactory;
import com.iris.bridge.server.session.SessionRegistry;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.ContinuationWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PingWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketCloseStatus;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshakerFactory;
import io.netty.util.AttributeKey;

public class Binary10WebSocketServerHandlerTest {
   private static final int MAX_FRAME_SIZE = 1024;

   private static final AttributeKey<WebSocketServerHandshaker> ATTR_WEBSOCKET_HANDLER =
         AttributeKey.valueOf(BaseWebSocketServerHandler.class.getName() + "$WebSocketHandler");

   private Binary10WebSocketServerHandler handler;
   private EmbeddedChannel channel;
   private List<Integer> received;

   @Before
   public void setUp() {
      BridgeServerConfig serverConfig = new BridgeServerConfig();
      serverConfig.setMaxFrameSize(MAX_FRAME_SIZE);
      SessionFactory sessionFactory = EasyMock.createNiceMock(SessionFactory.class);
      SessionRegistry sessionRegistry = EasyMock.createNiceMock(SessionRegistry.class);
      RequestMatcher webSocketUpgradeMatcher = EasyMock.createNiceMock(RequestMatcher.class);
      RequestAuthorizer sessionAuthorizer = EasyMock.createNiceMock(RequestAuthorizer.class);
      ClientFactory clientFactory = EasyMock.createNiceMock(ClientFactory.class);
      Session session = EasyMock.createNiceMock(Session.class);
      EasyMock.replay(sessionFactory, sessionRegistry, webSocketUpgradeMatcher, sessionAuthorizer, clientFactory, session);

      received = new ArrayList<>();
      handler = new Binary10WebSocketServerHandler(
            serverConfig,
            new BridgeMetrics("test"),
            sessionFactory,
            Collections.emptySet(),
            sessionRegistry,
            Collections.emptySet(),
            webSocketUpgradeMatcher,
            sessionAuthorizer,
            (s, message) -> {
               received.add(message.readableBytes());
               return null;
            },
            clientFactory
      );

      channel = new EmbeddedChannel(handler);
      channel.attr(Session.ATTR_SOCKET_SESSION).set(session);

      FullHttpRequest upgrade = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/hub/1.0");
      upgrade.headers().set(HttpHeaderNames.SEC_WEBSOCKET_VERSION, "13");
      channel.attr(ATTR_WEBSOCKET_HANDLER).set(
            new WebSocketServerHandshakerFactory("ws://localhost/hub/1.0", null, false, MAX_FRAME_SIZE).newHandshaker(upgrade));
      upgrade.release();
   }

   @After
   public void tearDown() {
      channel.finishAndReleaseAll();
   }

   @Test
   public void testSingleFrameAtTheLimitIsDelivered() {
      ByteBuf payload = payload(MAX_FRAME_SIZE);
      channel.writeInbound(new BinaryWebSocketFrame(payload));

      assertEquals(Collections.singletonList(MAX_FRAME_SIZE), received);
      assertEquals(0, payload.refCnt());
      assertTrue(channel.isOpen());
   }

   @Test
   public void testFragmentedMessageAtTheLimitIsDelivered() {
      ByteBuf first = payload(400);
      ByteBuf second = payload(400);
      ByteBuf last = payload(MAX_FRAME_SIZE - 800);
      channel.writeInbound(new BinaryWebSocketFrame(false, 0, first));
      channel.writeInbound(new ContinuationWebSocketFrame(false, 0, second));
      assertTrue(received.isEmpty());
      channel.writeInbound(new ContinuationWebSocketFrame(true, 0, last));

      assertEquals(Collections.singletonList(MAX_FRAME_SIZE), received);
      assertReleased(first, second, last);
      assertTrue(channel.isOpen());
   }

   @Test
   public void testFragmentedMessageOverTheLimitIsClosedAndReleased() {
      ByteBuf first = payload(MAX_FRAME_SIZE);
      ByteBuf second = payload(1);
      channel.writeInbound(new BinaryWebSocketFrame(false, 0, first));
      assertTrue(channel.isOpen());
      channel.writeInbound(new ContinuationWebSocketFrame(false, 0, second));

      assertTrue(received.isEmpty());
      assertReleased(first, second);
      assertClosedMessageTooBig();
   }

   @Test
   public void testManySmallFragmentsOverTheLimitAreClosedAndReleased() {
      List<ByteBuf> fragments = new ArrayList<>();
      fragments.add(payload(100));
      channel.writeInbound(new BinaryWebSocketFrame(false, 0, fragments.get(0)));
      for (int i = 0; i < 20 && channel.isOpen(); i++) {
         ByteBuf fragment = payload(100);
         fragments.add(fragment);
         channel.writeInbound(new ContinuationWebSocketFrame(false, 0, fragment));
      }

      // 100 + 9 * 100 = 1000 fits, the next fragment takes it to 1100
      assertEquals(11, fragments.size());
      assertTrue(received.isEmpty());
      assertReleased(fragments.toArray(new ByteBuf[0]));
      assertClosedMessageTooBig();
   }

   @Test
   public void testSingleFrameOverTheLimitIsClosed() {
      // the frame decoder refuses this first in a real pipeline
      ByteBuf payload = payload(MAX_FRAME_SIZE + 1);
      channel.writeInbound(new BinaryWebSocketFrame(payload));

      assertTrue(received.isEmpty());
      assertReleased(payload);
      assertClosedMessageTooBig();
   }

   @Test
   public void testFramesAfterTooBigAreIgnored() {
      // Frames already decoded from the same read still arrive before the close
      // takes effect, so hold the channel open to see what happens to them.
      channel.pipeline().addFirst(new ChannelOutboundHandlerAdapter() {
         @Override
         public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
            promise.setSuccess();
         }
      });
      channel.writeInbound(new BinaryWebSocketFrame(false, 0, payload(MAX_FRAME_SIZE)));
      channel.writeInbound(new ContinuationWebSocketFrame(false, 0, payload(1)));
      CloseWebSocketFrame close = channel.readOutbound();
      assertEquals(WebSocketCloseStatus.MESSAGE_TOO_BIG.code(), close.statusCode());
      close.release();
      assertTrue(channel.isOpen());

      ByteBuf late = payload(10);
      ByteBuf lateMessage = payload(10);
      channel.writeInbound(new ContinuationWebSocketFrame(true, 0, late));
      channel.writeInbound(new BinaryWebSocketFrame(lateMessage));
      channel.writeInbound(new PingWebSocketFrame());

      assertTrue(received.isEmpty());
      assertReleased(late, lateMessage);
      assertNull(channel.readOutbound());
   }

   @Test
   public void testNextMessageStartsFromZero() {
      channel.writeInbound(new BinaryWebSocketFrame(false, 0, payload(600)));
      channel.writeInbound(new ContinuationWebSocketFrame(true, 0, payload(400)));
      channel.writeInbound(new BinaryWebSocketFrame(false, 0, payload(600)));
      channel.writeInbound(new ContinuationWebSocketFrame(true, 0, payload(400)));

      assertEquals(2, received.size());
      assertTrue(channel.isOpen());
   }

   @Test
   public void testPartialMessageReleasedWhenChannelCloses() {
      ByteBuf first = payload(400);
      ByteBuf second = payload(400);
      channel.writeInbound(new BinaryWebSocketFrame(false, 0, first));
      channel.writeInbound(new ContinuationWebSocketFrame(false, 0, second));
      assertEquals(1, first.refCnt());

      channel.close();

      assertTrue(received.isEmpty());
      assertReleased(first, second);
   }

   @Test
   public void testPartialMessageReleasedWhenHandlerRemoved() {
      ByteBuf first = payload(400);
      channel.writeInbound(new BinaryWebSocketFrame(false, 0, first));
      assertEquals(1, first.refCnt());

      channel.pipeline().remove(handler);

      assertTrue(received.isEmpty());
      assertReleased(first);
   }

   @Test
   public void testPartialMessageDroppedOnCloseFrame() {
      ByteBuf first = payload(400);
      channel.writeInbound(new BinaryWebSocketFrame(false, 0, first));
      channel.writeInbound(new CloseWebSocketFrame(WebSocketCloseStatus.NORMAL_CLOSURE));

      assertTrue(received.isEmpty());
      assertReleased(first);
      assertFalse(channel.isOpen());
   }

   private void assertClosedMessageTooBig() {
      CloseWebSocketFrame close = channel.readOutbound();
      assertNotNull("Expected a close frame", close);
      try {
         assertEquals(WebSocketCloseStatus.MESSAGE_TOO_BIG.code(), close.statusCode());
      } finally {
         close.release();
      }
      assertFalse(channel.isOpen());
   }

   private static void assertReleased(ByteBuf... buffers) {
      for (ByteBuf buffer : buffers) {
         assertEquals(0, buffer.refCnt());
      }
   }

   private static ByteBuf payload(int size) {
      return Unpooled.wrappedBuffer(new byte[size]);
   }
}
