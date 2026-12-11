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

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Collections;

import org.easymock.EasyMock;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.iris.bridge.metrics.BridgeMetrics;
import com.iris.bridge.server.client.Client;
import com.iris.bridge.server.client.ClientFactory;
import com.iris.bridge.server.config.BridgeServerConfig;
import com.iris.bridge.server.http.impl.auth.AlwaysAllow;
import com.iris.bridge.server.http.impl.matcher.WebSocketUpgradeMatcher;
import com.iris.bridge.server.session.Session;
import com.iris.bridge.server.session.SessionFactory;
import com.iris.bridge.server.session.SessionRegistry;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.HttpContentDecompressor;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpRequestDecoder;
import io.netty.handler.codec.http.HttpResponseEncoder;
import io.netty.handler.stream.ChunkedWriteHandler;

public class BaseWebSocketServerHandlerUpgradeTest {
   private EmbeddedChannel channel;

   @Before
   public void setUp() {
      BridgeServerConfig config = new BridgeServerConfig();
      config.setWebSocketPath("test");
      Session session = EasyMock.createNiceMock(Session.class);
      SessionFactory sessionFactory = EasyMock.createNiceMock(SessionFactory.class);
      EasyMock
         .expect(sessionFactory.createSession(EasyMock.<Client>anyObject(), EasyMock.<Channel>anyObject(), EasyMock.<BridgeMetrics>anyObject()))
         .andReturn(session)
         .anyTimes();
      SessionRegistry sessionRegistry = EasyMock.createNiceMock(SessionRegistry.class);
      ClientFactory clientFactory = EasyMock.createNiceMock(ClientFactory.class);
      EasyMock.replay(session, sessionFactory, sessionRegistry, clientFactory);

      // the same handlers, under the same names, as Bridge10ChannelInitializer
      channel = new EmbeddedChannel();
      channel.pipeline().addLast(Bridge10ChannelInitializer.FILTER_ENCODER, new HttpResponseEncoder());
      channel.pipeline().addLast(Bridge10ChannelInitializer.FILTER_DECODER, new HttpRequestDecoder());
      channel.pipeline().addLast(Bridge10ChannelInitializer.FILTER_DECOMPRESSOR, new HttpContentDecompressor());
      channel.pipeline().addLast(Bridge10ChannelInitializer.FILTER_HTTP_AGGREGATOR, new HttpObjectAggregator(65536));
      channel.pipeline().addLast(Bridge10ChannelInitializer.CHUNKED_WRITE_HANDLER, new ChunkedWriteHandler());
      channel.pipeline().addLast(Bridge10ChannelInitializer.FILTER_HANDLER, new BaseWebSocketServerHandler(
            config,
            new BridgeMetrics("test"),
            sessionFactory,
            Collections.emptySet(),
            sessionRegistry,
            Collections.emptySet(),
            new WebSocketUpgradeMatcher(),
            new AlwaysAllow(),
            clientFactory
      ));
   }

   @After
   public void tearDown() {
      channel.finishAndReleaseAll();
   }

   @Test
   public void testUpgradeRemovesTheHttpDecompressor() {
      assertNotNull(channel.pipeline().get(Bridge10ChannelInitializer.FILTER_DECOMPRESSOR));

      channel.writeInbound(Unpooled.copiedBuffer(
         "GET /test HTTP/1.1\r\n" +
         "Host: localhost\r\n" +
         "Upgrade: websocket\r\n" +
         "Connection: Upgrade\r\n" +
         "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
         "Sec-WebSocket-Version: 13\r\n" +
         "\r\n",
         StandardCharsets.US_ASCII));

      ByteBuf response = channel.readOutbound();
      assertNotNull(response);
      String status = response.toString(StandardCharsets.US_ASCII);
      response.release();
      assertTrue(status, status.startsWith("HTTP/1.1 101"));
      // left in place it asks for a read after every read while auto read is
      // off, which keeps a connection reading when reads are meant to be paused
      assertNull(channel.pipeline().get(Bridge10ChannelInitializer.FILTER_DECOMPRESSOR));
      assertNull(channel.pipeline().get(Bridge10ChannelInitializer.CHUNKED_WRITE_HANDLER));
      assertTrue(channel.isOpen());
   }
}
