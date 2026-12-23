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

import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.UUID;

import org.easymock.EasyMock;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import com.codahale.metrics.Counter;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.iris.bridge.bus.PlatformBusService;
import com.iris.bridge.bus.ProtocolBusService;
import com.iris.bridge.hub.HubLogger;
import com.iris.bridge.server.session.ClientToken;
import com.iris.core.messaging.kafka.KafkaOpsConfig;
import com.iris.hubcom.authz.HubMessageFilter;
import com.iris.hubcom.server.session.HubSession;
import com.iris.hubcom.server.session.HubSession.State;
import com.iris.io.json.JSON;
import com.iris.messages.HubMessage;
import com.iris.metrics.IrisHubMetrics;
import com.iris.metrics.IrisMetrics;
import com.iris.population.PlacePopulationCacheManager;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.netty.buffer.Unpooled;

public class HubMessageHandlerMetricsTest {
   private static final String HUB_ID = "ABC-1234";
   private static final int KNOWN_NAMES =
      IrisHubMetrics.HUB_METRIC_FAST_NAMES.size() +
      IrisHubMetrics.HUB_METRIC_MEDIUM_NAMES.size() +
      IrisHubMetrics.HUB_METRIC_SLOW_NAMES.size();

   private final String placeId = UUID.randomUUID().toString();
   // the same counter the handler increments
   private final Counter unknownDropped = IrisMetrics.metrics("bridge.hub.message").counter("unknown.metric.dropped");

   private Logger logger;
   private Level originalLevel;
   private ListAppender<ILoggingEvent> appender;
   private HubMessageHandler handler;

   @Before
   public void setUp() {
      logger = (Logger) LoggerFactory.getLogger(HubMessageHandler.class);
      originalLevel = logger.getLevel();
      logger.setLevel(Level.INFO);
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
      HubLogger hubLogger = EasyMock.createNiceMock(HubLogger.class);
      PlacePopulationCacheManager population = EasyMock.createNiceMock(PlacePopulationCacheManager.class);
      EasyMock.replay(config, filter, platformBus, protocolBus, executor, hubLogger, population);

      handler = new HubMessageHandler(platformBus, protocolBus, filter, executor, hubLogger, config, population);
   }

   @After
   public void tearDown() throws Exception {
      handler.close();
      logger.detachAppender(appender);
      logger.setLevel(originalLevel);
   }

   @Test
   public void testKnownMetricsAreRecorded() {
      long dropped = unknownDropped.getCount();

      send(knownMetrics());
      assertEquals(KNOWN_NAMES, handler.getAggregatedMetricCount());

      // the same names again add nothing
      send(knownMetrics());
      assertEquals(KNOWN_NAMES, handler.getAggregatedMetricCount());
      assertEquals(dropped, unknownDropped.getCount());
   }

   @Test
   public void testUnknownMetricNamesAreNotRecorded() {
      long dropped = unknownDropped.getCount();

      JsonArray gauges = new JsonArray();
      for (int i = 0; i < 5000; i++) {
         gauges.add(gauge("hub.made.up." + i, "f"));
         gauges.add(gauge("hub.made.up." + i, "m"));
         gauges.add(gauge("hub.made.up." + i, "s"));
      }
      send(metrics(gauges));

      assertEquals(0, handler.getAggregatedMetricCount());
      assertEquals(dropped + 15000, unknownDropped.getCount());
   }

   @Test
   public void testKnownNameUnderAnotherIntervalIsNotRecorded() {
      JsonArray gauges = new JsonArray();
      for (String name : IrisHubMetrics.HUB_METRIC_FAST_NAMES) {
         gauges.add(gauge(name, "m"));
         gauges.add(gauge(name, "s"));
      }
      send(metrics(gauges));

      assertEquals(0, handler.getAggregatedMetricCount());
   }

   @Test
   public void testKnownMetricsAreRecordedAlongsideUnknownOnes() {
      JsonArray gauges = new JsonArray();
      gauges.add(gauge("hub.made.up", "f"));
      gauges.add(gauge(IrisHubMetrics.HUB_METRIC_MEM_FREE, "f"));
      gauges.add(gauge("hub.made.up.too", "f"));
      send(metrics(gauges));

      assertEquals(1, handler.getAggregatedMetricCount());
   }

   @Test
   public void testUnknownMetricNamesAreLoggedOnce() {
      JsonArray gauges = new JsonArray();
      for (int i = 0; i < 100; i++) {
         gauges.add(gauge("hub.made.up." + i, "f"));
      }
      send(metrics(gauges));
      send(metrics(gauges));

      long warnings = appender.list.stream().filter((e) -> e.getLevel() == Level.WARN).count();
      assertEquals(1, warnings);
   }

   private void send(HubMessage message) {
      byte[] frame = JSON.createSerializer(HubMessage.class).serialize(message);
      handler.handleMessage(session(), Unpooled.wrappedBuffer(frame));
   }

   private HubSession session() {
      ClientToken token = EasyMock.createNiceMock(ClientToken.class);
      EasyMock.expect(token.getRepresentation()).andReturn(HUB_ID).anyTimes();
      HubSession session = EasyMock.createNiceMock(HubSession.class);
      EasyMock.expect(session.getState()).andReturn(State.AUTHORIZED).anyTimes();
      EasyMock.expect(session.getActivePlace()).andReturn(placeId).anyTimes();
      EasyMock.expect(session.getClientToken()).andReturn(token).anyTimes();
      EasyMock.replay(token, session);
      return session;
   }

   private static HubMessage knownMetrics() {
      JsonArray gauges = new JsonArray();
      IrisHubMetrics.HUB_METRIC_FAST_NAMES.forEach(name -> gauges.add(gauge(name, "f")));
      IrisHubMetrics.HUB_METRIC_MEDIUM_NAMES.forEach(name -> gauges.add(gauge(name, "m")));
      IrisHubMetrics.HUB_METRIC_SLOW_NAMES.forEach(name -> gauges.add(gauge(name, "s")));
      return metrics(gauges);
   }

   private static HubMessage metrics(JsonArray gauges) {
      JsonObject report = new JsonObject();
      report.addProperty("mt", "agg");
      report.addProperty("ts", System.currentTimeMillis());
      report.add("gauges", gauges);
      return HubMessage.createMetrics(report.toString().getBytes(StandardCharsets.UTF_8));
   }

   private static JsonObject gauge(String name, String interval) {
      JsonObject gauge = new JsonObject();
      gauge.addProperty("n", name);
      gauge.addProperty("i", interval);
      gauge.addProperty("v", 1.0);
      return gauge;
   }
}
