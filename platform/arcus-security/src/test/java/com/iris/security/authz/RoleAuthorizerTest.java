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
package com.iris.security.authz;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Map;
import java.util.UUID;

import org.easymock.EasyMock;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import com.google.common.collect.ImmutableMap;
import com.iris.messages.MessageConstants;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.DeviceOtaCapability;
import com.iris.messages.capability.NotificationCapability;
import com.iris.messages.capability.PersonCapability;
import com.iris.messages.capability.PlaceCapability;
import com.iris.messages.service.BridgeService;
import com.iris.messages.service.RuleService;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

public class RoleAuthorizerTest {

   private final UUID personId = UUID.randomUUID();
   private final UUID placeId = UUID.randomUUID();
   private final UUID otherPlaceId = UUID.randomUUID();
   private final Address actor = Address.platformService(personId, PersonCapability.NAMESPACE);
   private final AuthorizationContext context = AuthzFixtures.createContext(placeId, "*:*:*");

   private AuthzMetrics metrics;
   private RoleAuthorizer authorizer;
   private Logger logger;
   private Level originalLevel;
   private ListAppender<ILoggingEvent> appender;

   @Before
   public void setUp() {
      metrics = EasyMock.createMock(AuthzMetrics.class);
      authorizer = new RoleAuthorizer(metrics, new DisabledRiskyOperations());

      logger = (Logger) LoggerFactory.getLogger(RoleAuthorizer.class);
      originalLevel = logger.getLevel();
      logger.setLevel(Level.WARN);
      appender = new ListAppender<>();
      appender.start();
      logger.addAppender(appender);
   }

   @After
   public void tearDown() {
      logger.detachAppender(appender);
      logger.setLevel(originalLevel);
   }

   @Test
   public void testSupportRequestDenied() {
      metrics.onUnauthorizedSupport();
      EasyMock.replay(metrics);

      PlatformMessage message = request(NotificationCapability.NotifyRequest.NAME, ImmutableMap.of(), Address.platformService(NotificationCapability.NAMESPACE));
      assertFalse(authorizer.isAuthorized(context, placeId.toString(), message));
      assertDenied("supportrequest", message, "activePlace=" + placeId, "requestedPlace=null");
   }

   @Test
   public void testDeviceFirmwareUpdateDenied() {
      metrics.onUnauthorizedFirmwareUpdate();
      EasyMock.replay(metrics);

      PlatformMessage message = request(DeviceOtaCapability.FirmwareUpdateRequest.NAME, firmwareUpdate(), Address.platformDriverAddress(UUID.randomUUID()));
      assertFalse(authorizer.isAuthorized(context, placeId.toString(), message));
      assertDenied("firmwareupdate", message, "activePlace=" + placeId);
      // the URL is the client's, so it stays out of the log
      assertFalse(appender.list.get(0).getFormattedMessage().contains("example.com"));
   }

   @Test
   public void testInstancedDeviceFirmwareUpdateDenied() {
      metrics.onUnauthorizedFirmwareUpdate();
      EasyMock.replay(metrics);

      PlatformMessage message = request(DeviceOtaCapability.FirmwareUpdateRequest.NAME + ":x", firmwareUpdate(), Address.platformDriverAddress(UUID.randomUUID()));
      assertFalse(authorizer.isAuthorized(context, placeId.toString(), message));
      assertDenied("firmwareupdate", message, "activePlace=" + placeId);
   }

   private static Map<String, Object> firmwareUpdate() {
      return DeviceOtaCapability.FirmwareUpdateRequest.builder().withUrl("https://example.com/firmware.ota").build().getAttributes();
   }

   @Test
   public void testNonOwnerDeletePlaceDenied() {
      metrics.onUnauthorizedNonAccountHolder();
      EasyMock.replay(metrics);

      PlatformMessage message = request(PlaceCapability.DeleteRequest.NAME, ImmutableMap.of(), Address.platformService(placeId, PlaceCapability.NAMESPACE));
      assertFalse(authorizer.isAuthorized(context, placeId.toString(), message));
      assertDenied("notowner", message, "requestedPlace=" + placeId);
   }

   @Test
   public void testSelfRequestForOtherPersonDenied() {
      metrics.onUnauthorizedWrongPerson();
      EasyMock.replay(metrics);

      Address otherPerson = Address.platformService(UUID.randomUUID(), PersonCapability.NAMESPACE);
      PlatformMessage message = request(PersonCapability.ListAvailablePlacesRequest.NAME, ImmutableMap.of(), otherPerson);
      assertFalse(authorizer.isAuthorized(context, placeId.toString(), message));
      assertDenied("wrongperson", message);
   }

   @Test
   public void testNoActivePlaceDenied() {
      metrics.onUnauthorizedNoPlace();
      EasyMock.replay(metrics);

      PlatformMessage message = request(Capability.CMD_GET_ATTRIBUTES, ImmutableMap.of(), Address.platformService(placeId, PlaceCapability.NAMESPACE));
      assertFalse(authorizer.isAuthorized(context, null, message));
      assertDenied("noplace", message, "activePlace=null");
   }

   @Test
   public void testServiceRequestForOtherPlaceDenied() {
      metrics.onUnauthorizedWrongPlace();
      EasyMock.replay(metrics);

      PlatformMessage message = request(RuleService.ListRulesRequest.NAME, ImmutableMap.of("placeId", otherPlaceId.toString()), Address.platformService(RuleService.NAMESPACE));
      assertFalse(authorizer.isAuthorized(context, placeId.toString(), message));
      assertDenied("wrongplace", message, "activePlace=" + placeId, "requestedPlace=" + otherPlaceId);
   }

   @Test
   public void testPlaceRequestForOtherPlaceDenied() {
      metrics.onUnauthorizedWrongPlace();
      EasyMock.replay(metrics);

      PlatformMessage message = request(Capability.CMD_GET_ATTRIBUTES, ImmutableMap.of(), Address.platformService(otherPlaceId, PlaceCapability.NAMESPACE));
      assertFalse(authorizer.isAuthorized(context, placeId.toString(), message));
      assertDenied("wrongplace", message, "requestedPlace=" + otherPlaceId);
   }

   @Test
   public void testAuthorizedRequestNotLogged() {
      metrics.onAuthorized();
      EasyMock.replay(metrics);

      PlatformMessage message = request(Capability.CMD_GET_ATTRIBUTES, ImmutableMap.of(), Address.platformService(placeId, PlaceCapability.NAMESPACE));
      assertTrue(authorizer.isAuthorized(context, placeId.toString(), message));
      EasyMock.verify(metrics);
      assertTrue(appender.list.isEmpty());
   }

   // anything sent to a client address is delivered into that client's session by its token

   @Test
   public void testMessageToAnotherClientDenied() {
      metrics.onUnauthorizedClientDestination();
      EasyMock.replay(metrics);

      PlatformMessage message = request(Capability.EVENT_VALUE_CHANGE, ImmutableMap.of("swit:state", "ON"), Address.clientAddress("android", "other-session"));
      assertFalse(authorizer.isAuthorized(context, placeId.toString(), message));
      assertDenied("clientdestination", message, "activePlace=" + placeId);
   }

   @Test
   public void testEventToAnotherClientDenied() {
      metrics.onUnauthorizedClientDestination();
      EasyMock.replay(metrics);

      PlatformMessage message = PlatformMessage
            .buildEvent(Capability.EVENT_VALUE_CHANGE, ImmutableMap.of("swit:state", "ON"), Address.clientAddress("android", "1"))
            .to(Address.clientAddress("api", "other-session"))
            .withActor(actor)
            .create();
      assertFalse(authorizer.isAuthorized(context, placeId.toString(), message));
      assertDenied("clientdestination", message);
   }

   @Test
   public void testOpenRequestToAnotherClientDenied() {
      // a ping is open to anyone, but not when it's addressed to a client
      metrics.onUnauthorizedClientDestination();
      EasyMock.replay(metrics);

      PlatformMessage message = request(MessageConstants.MSG_PING_REQUEST, ImmutableMap.of(), Address.clientAddress("android", "other-session"));
      assertFalse(authorizer.isAuthorized(context, placeId.toString(), message));
      assertDenied("clientdestination", message);
   }

   @Test
   public void testRequestToABridgeDenied() {
      // BRDG::IPCD took bridgesvc:RegisterDevice from clients; nothing serves a bridge address now
      metrics.onUnauthorizedBridgeDestination();
      EasyMock.replay(metrics);

      PlatformMessage message = request(BridgeService.RegisterDeviceRequest.NAME, ImmutableMap.of(), Address.bridgeAddress("IPCD"));
      assertFalse(authorizer.isAuthorized(context, placeId.toString(), message));
      assertDenied("bridgedestination", message, "activePlace=" + placeId);
   }

   @Test
   public void testOpenRequestToABridgeDenied() {
      // a ping is open to anyone, but not when it's addressed to a bridge
      metrics.onUnauthorizedBridgeDestination();
      EasyMock.replay(metrics);

      PlatformMessage message = request(MessageConstants.MSG_PING_REQUEST, ImmutableMap.of(), Address.bridgeAddress("other"));
      assertFalse(authorizer.isAuthorized(context, null, message));
      assertDenied("bridgedestination", message);
   }

   @Test
   public void testNewlinesInClientValuesStripped() {
      metrics.onUnauthorizedNoPlace();
      EasyMock.replay(metrics);

      PlatformMessage message = request("base:GetAttributes\nI1024 forged", ImmutableMap.of(), Address.platformService(placeId, PlaceCapability.NAMESPACE));
      assertFalse(authorizer.isAuthorized(context, null, message));
      EasyMock.verify(metrics);
      String line = appender.list.get(0).getFormattedMessage();
      assertFalse(line, line.contains("\n"));
      assertContains(line, "type=base:GetAttributes_I1024 forged");
   }

   private PlatformMessage request(String type, Map<String, Object> attributes, Address destination) {
      return PlatformMessage
            .buildRequest(type, attributes, Address.clientAddress("android", "1"), destination)
            .withActor(actor)
            .create();
   }

   private void assertDenied(String reason, PlatformMessage message, String... fields) {
      EasyMock.verify(metrics);
      assertEquals(1, appender.list.size());
      ILoggingEvent event = appender.list.get(0);
      assertEquals(Level.WARN, event.getLevel());

      String line = event.getFormattedMessage();
      assertContains(line, "reason=" + reason);
      assertContains(line, "type=" + message.getMessageType());
      assertContains(line, "actor=" + actor.getRepresentation());
      assertContains(line, "destination=" + message.getDestination().getRepresentation());
      for(String field : fields) {
         assertContains(line, field);
      }
   }

   private static void assertContains(String line, String expected) {
      assertTrue("expected [" + expected + "] in [" + line + "]", line.contains(expected));
   }
}
