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

import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.UUID;

import org.easymock.EasyMock;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.iris.bridge.bus.PlatformBusService;
import com.iris.bridge.bus.ProtocolBusService;
import com.iris.bridge.hub.HubLogger;
import com.iris.bridge.server.client.Client;
import com.iris.bridge.server.session.ClientToken;
import com.iris.core.messaging.kafka.KafkaOpsConfig;
import com.iris.hubcom.authz.HubMessageFilter;
import com.iris.hubcom.server.session.HubSession;
import com.iris.hubcom.server.session.HubSession.State;
import com.iris.io.json.JSON;
import com.iris.messages.HubMessage;
import com.iris.metrics.IrisHubMetrics;
import com.iris.population.PlacePopulationCacheManager;

import io.netty.buffer.Unpooled;

public class HubMessageHandlerLogMetricsTest {
   private static final String HUB_ID = "ABC-1234";
   private static final int KNOWN_NAMES =
      IrisHubMetrics.HUB_METRIC_FAST_NAMES.size() +
      IrisHubMetrics.HUB_METRIC_MEDIUM_NAMES.size() +
      IrisHubMetrics.HUB_METRIC_SLOW_NAMES.size();

   private final String placeId = UUID.randomUUID().toString();

   private HubLogger hubLogger;
   private HubMessageHandler handler;

   @Before
   public void setUp() {
      hubLogger = EasyMock.createStrictMock(HubLogger.class);
      handler = newHandler();
      handler.setLogsEnabled(true);
   }

   private HubMessageHandler newHandler() {
      Properties kafka = new Properties();
      kafka.put("bootstrap.servers", "localhost:1");
      KafkaOpsConfig config = EasyMock.createNiceMock(KafkaOpsConfig.class);
      EasyMock.expect(config.toNuProducerProperties()).andReturn(kafka).anyTimes();
      HubMessageFilter filter = EasyMock.createNiceMock(HubMessageFilter.class);
      PlatformBusService platformBus = EasyMock.createNiceMock(PlatformBusService.class);
      ProtocolBusService protocolBus = EasyMock.createNiceMock(ProtocolBusService.class);
      DirectMessageExecutor executor = EasyMock.createNiceMock(DirectMessageExecutor.class);
      PlacePopulationCacheManager population = EasyMock.createNiceMock(PlacePopulationCacheManager.class);
      EasyMock.replay(config, filter, platformBus, protocolBus, executor, population);

      return new HubMessageHandler(platformBus, protocolBus, filter, executor, hubLogger, config, population);
   }

   @After
   public void tearDown() throws Exception {
      handler.close();
   }

   @Test
   public void testLogFromAuthorizedHubIsForwarded() {
      HubMessage log = HubMessage.createLog("[{\"msg\":\"hello\"}]".getBytes(StandardCharsets.UTF_8));
      hubLogger.log(EasyMock.anyObject(HubMessage.class), EasyMock.eq(placeId), EasyMock.eq(HUB_ID));
      EasyMock.expectLastCall().once();
      EasyMock.replay(hubLogger);

      send(session(State.AUTHORIZED), log);

      EasyMock.verify(hubLogger);
   }

   @Test
   public void testLogsAreOffByDefault() throws Exception {
      HubMessageHandler byDefault = newHandler();
      try {
         assertFalse(byDefault.isLogsEnabled());
      } finally {
         byDefault.close();
      }
   }

   @Test
   public void testLogIsDroppedWhenLogsAreOff() {
      handler.setLogsEnabled(false);
      HubMessage log = HubMessage.createLog("[{\"msg\":\"hello\"}]".getBytes(StandardCharsets.UTF_8));
      EasyMock.replay(hubLogger);

      send(session(State.AUTHORIZED, true), log);
      send(session(State.CONNECTED, true), log);
      // would throw if it were parsed
      send(session(State.AUTHORIZED, true), HubMessage.createLog("not json".getBytes(StandardCharsets.UTF_8)));

      // the strict mock fails on any call
      EasyMock.verify(hubLogger);
   }

   @Test
   public void testLogFromUnauthenticatedHubIsDropped() {
      HubMessage log = HubMessage.createLog("[{\"msg\":\"hello\"}]".getBytes(StandardCharsets.UTF_8));
      EasyMock.replay(hubLogger);

      send(session(State.CONNECTED, false), log);
      send(session(State.PENDING_REG_ACK, false), log);
      send(session(State.REGISTERED, false), log);

      // the strict mock fails on any call
      EasyMock.verify(hubLogger);
   }

   @Test
   public void testLogFromAuthenticatedHubIsForwardedBeforeAuthorization() {
      // a hub refused for its firmware, or not registered yet, stays in these states
      HubMessage log = HubMessage.createLog("[{\"msg\":\"hello\"}]".getBytes(StandardCharsets.UTF_8));
      hubLogger.log(EasyMock.anyObject(HubMessage.class), EasyMock.eq(placeId), EasyMock.eq(HUB_ID));
      EasyMock.expectLastCall().times(3);
      EasyMock.replay(hubLogger);

      send(session(State.CONNECTED, true), log);
      send(session(State.PENDING_REG_ACK, true), log);
      send(session(State.REGISTERED, true), log);

      EasyMock.verify(hubLogger);
   }

   @Test
   public void testMetricsFromAuthenticatedHubAreDroppedBeforeAuthorization() {
      EasyMock.replay(hubLogger);

      send(session(State.CONNECTED, true), knownMetrics());
      send(session(State.PENDING_REG_ACK, true), knownMetrics());
      send(session(State.REGISTERED, true), knownMetrics());

      assertEquals(0, handler.getAggregatedMetricCount());
   }

   @Test
   public void testMetricsBeforeAuthorizationAreDropped() {
      EasyMock.replay(hubLogger);

      send(session(State.CONNECTED), knownMetrics());
      send(session(State.PENDING_REG_ACK), knownMetrics());
      send(session(State.REGISTERED), knownMetrics());

      assertEquals(0, handler.getAggregatedMetricCount());
   }

   @Test
   public void testUnparseableMetricsBeforeAuthorizationAreNotRead() {
      EasyMock.replay(hubLogger);

      // would throw if it were parsed
      send(session(State.CONNECTED), HubMessage.createMetrics("not json".getBytes(StandardCharsets.UTF_8)));

      assertEquals(0, handler.getAggregatedMetricCount());
   }

   @Test
   public void testKnownMetricsFromAuthorizedHubAreRecorded() {
      EasyMock.replay(hubLogger);

      send(session(State.AUTHORIZED), knownMetrics());
      assertEquals(KNOWN_NAMES, handler.getAggregatedMetricCount());

      // the same names again add nothing
      send(session(State.AUTHORIZED), knownMetrics());
      assertEquals(KNOWN_NAMES, handler.getAggregatedMetricCount());
   }

   @Test
   public void testUnknownMetricNamesAreNotRecorded() {
      EasyMock.replay(hubLogger);

      JsonArray gauges = new JsonArray();
      for (int i = 0; i < 5000; i++) {
         gauges.add(gauge("hub.made.up." + i, "f"));
         gauges.add(gauge("hub.made.up." + i, "m"));
         gauges.add(gauge("hub.made.up." + i, "s"));
      }
      send(session(State.AUTHORIZED), metrics(gauges));

      assertEquals(0, handler.getAggregatedMetricCount());
   }

   @Test
   public void testKnownNameUnderAnotherIntervalIsNotRecorded() {
      EasyMock.replay(hubLogger);

      JsonArray gauges = new JsonArray();
      for (String name : IrisHubMetrics.HUB_METRIC_FAST_NAMES) {
         gauges.add(gauge(name, "m"));
         gauges.add(gauge(name, "s"));
      }
      send(session(State.AUTHORIZED), metrics(gauges));

      assertEquals(0, handler.getAggregatedMetricCount());
   }

   @Test
   public void testKnownMetricsAreRecordedAlongsideUnknownOnes() {
      EasyMock.replay(hubLogger);

      JsonArray gauges = new JsonArray();
      gauges.add(gauge("hub.made.up", "f"));
      gauges.add(gauge("hub.system.mem.free", "f"));
      gauges.add(gauge("hub.made.up.too", "f"));
      send(session(State.AUTHORIZED), metrics(gauges));

      assertEquals(1, handler.getAggregatedMetricCount());
   }

   private void send(HubSession session, HubMessage message) {
      byte[] frame = JSON.createSerializer(HubMessage.class).serialize(message);
      handler.handleMessage(session, Unpooled.wrappedBuffer(frame));
   }

   private HubSession session(State state) {
      return session(state, false);
   }

   private HubSession session(State state, boolean authenticated) {
      Client client = EasyMock.createNiceMock(Client.class);
      EasyMock.expect(client.isAuthenticated()).andReturn(authenticated).anyTimes();
      ClientToken token = EasyMock.createNiceMock(ClientToken.class);
      EasyMock.expect(token.getRepresentation()).andReturn(HUB_ID).anyTimes();
      HubSession session = EasyMock.createNiceMock(HubSession.class);
      EasyMock.expect(session.getState()).andReturn(state).anyTimes();
      EasyMock.expect(session.getActivePlace()).andReturn(placeId).anyTimes();
      EasyMock.expect(session.getClientToken()).andReturn(token).anyTimes();
      EasyMock.expect(session.getClient()).andReturn(client).anyTimes();
      EasyMock.replay(client, token, session);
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
