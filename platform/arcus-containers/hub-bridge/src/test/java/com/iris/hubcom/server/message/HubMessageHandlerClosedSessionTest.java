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
package com.iris.hubcom.server.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import org.easymock.EasyMock;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import com.iris.bridge.bus.PlatformBusService;
import com.iris.bridge.bus.ProtocolBusService;
import com.iris.bridge.hub.HubLogger;
import com.iris.bridge.metrics.BridgeMetrics;
import com.iris.bridge.server.session.SessionRegistry;
import com.iris.core.messaging.kafka.KafkaOpsConfig;
import com.iris.hubcom.authz.HubMessageFilter;
import com.iris.hubcom.server.session.HubClient;
import com.iris.hubcom.server.session.HubClientToken;
import com.iris.hubcom.server.session.HubSession;
import com.iris.io.json.JSON;
import com.iris.messages.HubMessage;
import com.iris.population.PlacePopulationCacheManager;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;

/**
 * Log and metrics frames don't go through the message filter, so a revoked or replaced session's
 * are dropped by HubMessageHandler itself, and what a hub puts in its metrics is logged cleaned and
 * throttled.
 */
public class HubMessageHandlerClosedSessionTest {
   private static final String HUB_ID = "ABC-1234";

   private Logger logger;
   private Level originalLevel;
   private ListAppender<ILoggingEvent> appender;
   private HubLogger hubLogger;
   private HubMessageHandler handler;

   @Before
   public void setUp() {
      logger = (Logger) LoggerFactory.getLogger(HubMessageHandler.class);
      originalLevel = logger.getLevel();
      logger.setLevel(Level.DEBUG);
      appender = new ListAppender<>();
      appender.start();
      logger.addAppender(appender);

      Properties kafka = new Properties();
      kafka.put("bootstrap.servers", "localhost:1");
      KafkaOpsConfig config = EasyMock.createNiceMock(KafkaOpsConfig.class);
      EasyMock.expect(config.toNuProducerProperties()).andReturn(kafka).anyTimes();
      HubMessageFilter filter = EasyMock.createNiceMock(HubMessageFilter.class);
      PlatformBusService platformBus = EasyMock.createNiceMock(PlatformBusService.class);
      ProtocolBusService protocolBus = EasyMock.createNiceMock(ProtocolBusService.class);
      DirectMessageExecutor executor = EasyMock.createNiceMock(DirectMessageExecutor.class);
      PlacePopulationCacheManager population = EasyMock.createNiceMock(PlacePopulationCacheManager.class);
      hubLogger = EasyMock.createMock(HubLogger.class);
      EasyMock.replay(config, filter, platformBus, protocolBus, executor, population);

      handler = new HubMessageHandler(platformBus, protocolBus, filter, executor, hubLogger, config, population);
   }

   @After
   public void tearDown() throws Exception {
      handler.close();
      logger.detachAppender(appender);
      logger.setLevel(originalLevel);
   }

   @Test
   public void dropsLogsFromARevokedSession() {
      EasyMock.replay(hubLogger);
      HubSession session = session();
      session.revoke(HubSession.RevokeCause.REFUSED_CONNECT, 1008);

      handler.handleMessage(session, frame(HubMessage.createLog("[]".getBytes(StandardCharsets.UTF_8))));

      EasyMock.verify(hubLogger);
   }

   @Test
   public void passesOnLogsFromALiveSession() {
      hubLogger.log(EasyMock.anyObject(HubMessage.class), EasyMock.anyObject(), EasyMock.eq(HUB_ID));
      EasyMock.expectLastCall();
      EasyMock.replay(hubLogger);

      handler.handleMessage(session(), frame(HubMessage.createLog("[]".getBytes(StandardCharsets.UTF_8))));

      EasyMock.verify(hubLogger);
   }

   @Test
   public void passesOnLogsFromAnOlderSessionWithoutACertificate() {
      // they all share one token, so a newer one replaces it in the registry, but doesn't close it
      hubLogger.log(EasyMock.anyObject(HubMessage.class), EasyMock.anyObject(), EasyMock.eq(HubClient.UNAUTHENTICATED_HUB_ID));
      EasyMock.expectLastCall();
      EasyMock.replay(hubLogger);
      SessionRegistry registry = EasyMock.createNiceMock(SessionRegistry.class);
      HubSession newer = new HubSession(registry, new EmbeddedChannel(), new BridgeMetrics("test"), HubClient.unauthenticated().getToken());
      EasyMock.expect(registry.getSession(newer.getClientToken())).andReturn(newer).anyTimes();
      EasyMock.replay(registry);
      HubSession older = new HubSession(registry, new EmbeddedChannel(), new BridgeMetrics("test"), HubClient.unauthenticated().getToken());
      assertTrue(older.isReplaced());

      handler.handleMessage(older, frame(HubMessage.createLog("[]".getBytes(StandardCharsets.UTF_8))));

      EasyMock.verify(hubLogger);
   }

   @Test
   public void logsAnUnknownMetricsTypeOnceAnHourPerHubCleaned() {
      EasyMock.replay(hubLogger);
      HubSession session = session();
      HubMessage metrics = metrics("{\"ts\":" + System.currentTimeMillis() + ",\"mt\":\"x\\r\\n2026-12-10 WARN forged\"}");

      handler.handleMessage(session, frame(metrics));
      handler.handleMessage(session, frame(metrics));

      List<Level> levels = new ArrayList<>();
      for(ILoggingEvent event : appender.list) {
         if(event.getFormattedMessage().startsWith("discarding unknown metrics")) {
            levels.add(event.getLevel());
            String message = event.getFormattedMessage();
            assertFalse(message, message.contains("\r") || message.contains("\n"));
            assertTrue(message, message.contains("x??2026-12-10 WARN forged"));
         }
      }
      assertEquals(2, levels.size());
      assertEquals(Level.INFO, levels.get(0));
      assertEquals(Level.DEBUG, levels.get(1));
   }

   @Test
   public void dropsMetricsFromARevokedSession() {
      EasyMock.replay(hubLogger);
      HubSession session = session();
      session.revoke(HubSession.RevokeCause.REFUSED_CONNECT, 1008);

      handler.handleMessage(session, frame(metrics("{\"ts\":" + System.currentTimeMillis() + ",\"mt\":\"unknown\"}")));

      for(ILoggingEvent event : appender.list) {
         assertFalse(event.getFormattedMessage(), event.getFormattedMessage().startsWith("discarding"));
      }
   }

   private static HubSession session() {
      SessionRegistry registry = EasyMock.createNiceMock(SessionRegistry.class);
      EasyMock.replay(registry);
      return new HubSession(registry, new EmbeddedChannel(), new BridgeMetrics("test"), HubClientToken.fromHubID(HUB_ID));
   }

   private static HubMessage metrics(String json) {
      return HubMessage.createMetrics(json.getBytes(StandardCharsets.UTF_8));
   }

   private static ByteBuf frame(HubMessage message) {
      return Unpooled.wrappedBuffer(JSON.createSerializer(HubMessage.class).serialize(message));
   }
}
