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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Collections;

import org.easymock.EasyMock;
import org.junit.After;
import org.junit.Test;

import com.iris.bridge.metrics.BridgeMetrics;
import com.iris.bridge.server.client.ClientFactory;
import com.iris.bridge.server.config.BridgeServerConfig;
import com.iris.bridge.server.http.RequestAuthorizer;
import com.iris.bridge.server.http.RequestMatcher;
import com.iris.bridge.server.session.SessionFactory;
import com.iris.bridge.server.session.SessionRegistry;

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.PingWebSocketFrame;
import io.netty.handler.timeout.IdleStateEvent;

/**
 * Reads are paused while a connection can't take more writes, which must not
 * count as the peer having gone quiet.
 */
public class BaseWebSocketServerHandlerReaderIdleTest {
   private EmbeddedChannel channel;

   @After
   public void tearDown() {
      channel.finishAndReleaseAll();
   }

   @Test
   public void testReadIdleClosesWhenConfigured() {
      BridgeServerConfig config = new BridgeServerConfig();
      config.setCloseOnReadIdle(true);
      start(config);

      channel.pipeline().fireUserEventTriggered(IdleStateEvent.READER_IDLE_STATE_EVENT);

      assertFalse(channel.isOpen());
   }

   @Test
   public void testReadIdleDoesNotCloseWhileReadsArePaused() {
      BridgeServerConfig config = new BridgeServerConfig();
      config.setCloseOnReadIdle(true);
      start(config);
      channel.config().setAutoRead(false);

      channel.pipeline().fireUserEventTriggered(IdleStateEvent.READER_IDLE_STATE_EVENT);

      assertTrue(channel.isOpen());
   }

   @Test
   public void testReadIdleSendsPing() {
      BridgeServerConfig config = new BridgeServerConfig();
      config.setWebSocketPongTimeout(30);
      start(config);

      channel.pipeline().fireUserEventTriggered(IdleStateEvent.READER_IDLE_STATE_EVENT);

      PingWebSocketFrame ping = channel.readOutbound();
      assertNotNull(ping);
      ping.release();
      assertNotNull(PingPong.get(channel).getTimeOfOldestPing());
   }

   @Test
   public void testReadIdleStartsNoPongTimeoutWhileReadsArePaused() {
      BridgeServerConfig config = new BridgeServerConfig();
      config.setWebSocketPongTimeout(30);
      start(config);
      channel.config().setAutoRead(false);

      channel.pipeline().fireUserEventTriggered(IdleStateEvent.READER_IDLE_STATE_EVENT);

      assertNull(channel.readOutbound());
      assertNull(PingPong.get(channel).getTimeOfOldestPing());
      assertTrue(channel.isOpen());
   }

   @Test
   public void testReadIdleClosesWhileReadsArePausedWithNoUnwritableTimeout() {
      BridgeServerConfig config = new BridgeServerConfig();
      config.setCloseOnReadIdle(true);
      config.setUnwritableTimeout(0);
      start(config);
      channel.config().setAutoRead(false);

      channel.pipeline().fireUserEventTriggered(IdleStateEvent.READER_IDLE_STATE_EVENT);

      assertFalse(channel.isOpen());
   }

   @Test
   public void testReadIdleStartsPongTimeoutWhileReadsArePausedWithNoUnwritableTimeout() {
      BridgeServerConfig config = new BridgeServerConfig();
      config.setWebSocketPongTimeout(30);
      config.setUnwritableTimeout(0);
      start(config);
      channel.config().setAutoRead(false);

      channel.pipeline().fireUserEventTriggered(IdleStateEvent.READER_IDLE_STATE_EVENT);

      PingWebSocketFrame ping = channel.readOutbound();
      assertNotNull(ping);
      ping.release();
      assertNotNull(PingPong.get(channel).getTimeOfOldestPing());
   }

   private void start(BridgeServerConfig config) {
      SessionFactory sessionFactory = EasyMock.createNiceMock(SessionFactory.class);
      SessionRegistry sessionRegistry = EasyMock.createNiceMock(SessionRegistry.class);
      RequestMatcher webSocketUpgradeMatcher = EasyMock.createNiceMock(RequestMatcher.class);
      RequestAuthorizer sessionAuthorizer = EasyMock.createNiceMock(RequestAuthorizer.class);
      ClientFactory clientFactory = EasyMock.createNiceMock(ClientFactory.class);
      EasyMock.replay(sessionFactory, sessionRegistry, webSocketUpgradeMatcher, sessionAuthorizer, clientFactory);

      channel = new EmbeddedChannel(new BaseWebSocketServerHandler(
            config,
            new BridgeMetrics("test"),
            sessionFactory,
            Collections.emptySet(),
            sessionRegistry,
            Collections.emptySet(),
            webSocketUpgradeMatcher,
            sessionAuthorizer,
            clientFactory
      ));
   }
}
