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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.apache.commons.lang3.StringUtils;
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
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.ContinuationWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PingWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketCloseStatus;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshakerFactory;
import io.netty.util.AttributeKey;

public class Text10WebSocketServerHandlerTest {
   private static final int MAX_FRAME_SIZE = 1024;

   private static final AttributeKey<WebSocketServerHandshaker> ATTR_WEBSOCKET_HANDLER =
         AttributeKey.valueOf(BaseWebSocketServerHandler.class.getName() + "$WebSocketHandler");

   private Text10WebSocketServerHandler handler;
   private EmbeddedChannel channel;
   private List<String> received;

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
      handler = new Text10WebSocketServerHandler(
            serverConfig,
            new BridgeMetrics("test"),
            sessionFactory,
            Collections.emptySet(),
            sessionRegistry,
            Collections.emptySet(),
            webSocketUpgradeMatcher,
            sessionAuthorizer,
            clientFactory,
            (s, message) -> {
               received.add(message);
               return null;
            }
      );

      channel = new EmbeddedChannel(handler);
      channel.attr(Session.ATTR_SOCKET_SESSION).set(session);

      FullHttpRequest upgrade = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/androidbus");
      upgrade.headers().set(HttpHeaderNames.SEC_WEBSOCKET_VERSION, "13");
      channel.attr(ATTR_WEBSOCKET_HANDLER).set(
            new WebSocketServerHandshakerFactory("ws://localhost/androidbus", null, false, MAX_FRAME_SIZE).newHandshaker(upgrade));
      upgrade.release();
   }

   @After
   public void tearDown() {
      channel.finishAndReleaseAll();
   }

   @Test
   public void testSingleFrameAtTheLimitIsDelivered() {
      String text = text(MAX_FRAME_SIZE);
      channel.writeInbound(new TextWebSocketFrame(text));

      assertEquals(Collections.singletonList(text), received);
      assertTrue(channel.isOpen());
   }

   @Test
   public void testFragmentedMessageAtTheLimitIsDelivered() {
      channel.writeInbound(new TextWebSocketFrame(false, 0, text(400)));
      channel.writeInbound(new ContinuationWebSocketFrame(false, 0, text(400)));
      assertTrue(received.isEmpty());
      channel.writeInbound(new ContinuationWebSocketFrame(true, 0, text(MAX_FRAME_SIZE - 800)));

      assertEquals(Collections.singletonList(text(MAX_FRAME_SIZE)), received);
      assertTrue(channel.isOpen());
   }

   @Test
   public void testFragmentedMessageOverTheLimitIsClosed() {
      channel.writeInbound(new TextWebSocketFrame(false, 0, text(MAX_FRAME_SIZE)));
      assertTrue(channel.isOpen());
      channel.writeInbound(new ContinuationWebSocketFrame(false, 0, text(1)));

      assertTrue(received.isEmpty());
      assertClosedMessageTooBig();
   }

   @Test
   public void testLimitCountsBytesNotCharacters() {
      // 400 characters, 3 bytes each
      String text = StringUtils.repeat('\u20ac', 400);
      channel.writeInbound(new TextWebSocketFrame(false, 0, text));

      assertTrue(received.isEmpty());
      assertClosedMessageTooBig();
   }

   @Test
   public void testCharacterSplitBetweenFragmentsIsDecodedWhole() {
      // the euro sign is 3 bytes, the first fragment ends after 2 of them
      String text = "{\"price\":\"5\u20ac\"}";
      byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
      int split = text.indexOf('\u20ac') + 2;
      channel.writeInbound(new TextWebSocketFrame(false, 0, Unpooled.copiedBuffer(bytes, 0, split)));
      channel.writeInbound(new ContinuationWebSocketFrame(true, 0, Unpooled.copiedBuffer(bytes, split, bytes.length - split)));

      assertEquals(Collections.singletonList(text), received);
      assertTrue(channel.isOpen());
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
      channel.writeInbound(new TextWebSocketFrame(false, 0, text(MAX_FRAME_SIZE)));
      channel.writeInbound(new ContinuationWebSocketFrame(false, 0, text(1)));
      CloseWebSocketFrame close = channel.readOutbound();
      assertEquals(WebSocketCloseStatus.MESSAGE_TOO_BIG.code(), close.statusCode());
      close.release();
      assertTrue(channel.isOpen());

      channel.writeInbound(new ContinuationWebSocketFrame(true, 0, text(10)));
      channel.writeInbound(new TextWebSocketFrame(text(10)));
      channel.writeInbound(new PingWebSocketFrame());

      assertTrue(received.isEmpty());
      assertNull(channel.readOutbound());
   }

   @Test
   public void testNextMessageStartsFromZero() {
      channel.writeInbound(new TextWebSocketFrame(false, 0, text(600)));
      channel.writeInbound(new ContinuationWebSocketFrame(true, 0, text(400)));
      channel.writeInbound(new TextWebSocketFrame(false, 0, text(600)));
      channel.writeInbound(new ContinuationWebSocketFrame(true, 0, text(400)));

      assertEquals(Arrays.asList(text(1000), text(1000)), received);
      assertTrue(channel.isOpen());
   }

   @Test
   public void testPartialMessageDroppedOnCloseFrame() {
      channel.writeInbound(new TextWebSocketFrame(false, 0, text(400)));
      channel.writeInbound(new CloseWebSocketFrame(WebSocketCloseStatus.NORMAL_CLOSURE));

      assertTrue(received.isEmpty());
      assertFalse(channel.isOpen());
   }

   @Test
   public void testFinalContinuationWithoutInitialFrameIsIgnored() {
      channel.writeInbound(new ContinuationWebSocketFrame(true, 0, text(10)));

      assertTrue(received.isEmpty());
      assertTrue(channel.isOpen());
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

   private static String text(int size) {
      return StringUtils.repeat('a', size);
   }
}
