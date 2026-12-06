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
package com.iris.platform.hub.registration;

import static org.easymock.EasyMock.createMock;
import static org.easymock.EasyMock.expect;
import static org.easymock.EasyMock.replay;
import static org.easymock.EasyMock.verify;

import java.util.UUID;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.google.common.collect.ImmutableMap;
import com.iris.io.json.JSON;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.HubAdvancedCapability;
import com.iris.messages.capability.HubAdvancedCapability.FirmwareUpdateResponse;
import com.iris.messages.capability.HubCapability;
import com.iris.messages.errors.Errors;
import com.iris.messages.model.Hub;
import com.iris.messages.model.HubRegistrationErrors;
import com.iris.messages.services.PlatformConstants;

public class HubRegistrationMessageHandlerAdaptorTest {
   private static final String HUB_ID = "ABC-1234";

   private HubRegistrationRegistry registry;
   private HubRegistrationMessageHandlerAdaptor adaptor;
   private Hub hub;

   @Before
   public void setUp() {
      registry = createMock(HubRegistrationRegistry.class);
      adaptor = new HubRegistrationMessageHandlerAdaptor(registry);
      hub = new Hub();
      hub.setId(HUB_ID);
      hub.setPlace(UUID.randomUUID());
   }

   @After
   public void tearDown() {
      verify(registry);
   }

   @Test
   public void recordsAnErrorAnsweringTheRegistrysUpgrade() {
      registry.firmwareUpgradeFailed(HUB_ID, "download.failed", "connection reset");
      replay(registry);

      adaptor.handleErrorEvent(HUB_ID, hubReply(upgradeRequest(), Errors.fromCode("download.failed", "connection reset")));
   }

   // the case that paged: the hub alarm refusing an arm because a sensor was open
   @Test
   public void ignoresAnErrorAnsweringAnArmRequest() {
      replay(registry);

      PlatformMessage arm = PlatformMessage.buildRequest(
            MessageBody.buildMessage("hubalarm:Arm", ImmutableMap.of()),
            Address.platformService(hub.getPlace(), "subalarm"),
            Address.hubService(HUB_ID, "hubalarm"))
            .create();
      adaptor.handleErrorEvent(HUB_ID, hubReply(arm, Errors.fromCode("security.triggeredDevices", "PROT:ZIGB-" + HUB_ID + ":AAAA")));
   }

   // hub-bridge sends this from the same address as the upgrade on every connect; given a
   // correlation id of its own, only the registry's prefix tells the two replies apart
   @Test
   public void ignoresAnErrorAnsweringTheHubServicesSetAttributes() {
      replay(registry);

      PlatformMessage setAttributes = PlatformMessage.buildRequest(
            MessageBody.buildMessage(Capability.CMD_SET_ATTRIBUTES, ImmutableMap.of(HubCapability.ATTR_TZ, "")),
            Address.platformService(PlatformConstants.SERVICE_HUB),
            Address.hubService(HUB_ID, "hub"))
            .withCorrelationId(UUID.randomUUID().toString())
            .create();
      adaptor.handleErrorEvent(HUB_ID, hubReply(setAttributes, Errors.fromCode("error.attribute.invalid", "tz")));
   }

   @Test
   public void ignoresAnErrorAnsweringAnUpdateAClientRequested() {
      replay(registry);

      adaptor.handleErrorEvent(HUB_ID, hubReply(clientUpgradeRequest(), Errors.fromCode("download.failed", "connection reset")));
   }

   // a client copying the registry's correlation id still gets the reply, not the registry
   @Test
   public void ignoresAnErrorWithTheRegistrysCorrelationAddressedElsewhere() {
      replay(registry);

      PlatformMessage copied = PlatformMessage.buildMessage(
            upgradeBody(),
            Address.clientAddress("android", "session"),
            Address.fromString(hub.getAddress()))
            .withCorrelationId(upgradeRequest().getCorrelationId())
            .create();
      adaptor.handleErrorEvent(HUB_ID, hubReply(copied, Errors.fromCode("download.failed", "connection reset")));
   }

   @Test
   public void recordsARefusalOfTheRegistrysUpgrade() {
      registry.firmwareUpgradeFailed(HUB_ID, HubRegistrationErrors.REFUSED.getCode(), HubRegistrationErrors.REFUSED.getMessage());
      replay(registry);

      adaptor.handleFirmwareUpdateResponse(HUB_ID, hubReply(upgradeRequest(), refused()));
   }

   @Test
   public void ignoresARefusalOfAnUpdateAClientRequested() {
      replay(registry);

      adaptor.handleFirmwareUpdateResponse(HUB_ID, hubReply(clientUpgradeRequest(), refused()));
   }

   @Test
   public void ignoresAnAcceptedUpgrade() {
      replay(registry);

      MessageBody ok = FirmwareUpdateResponse.builder().withStatus(FirmwareUpdateResponse.STATUS_OK).build();
      adaptor.handleFirmwareUpdateResponse(HUB_ID, hubReply(upgradeRequest(), ok));
   }

   @Test
   public void recordsProgressOfTheRegistrysUpgrade() {
      expect(registry.updateFirmwareUpgradeProcess(HUB_ID, "DOWNLOADING", 0.5)).andReturn(true);
      replay(registry);

      adaptor.handleFirmwareUpgradeProcessEvent(HUB_ID, hubProgress(upgradeRequest()));
   }

   @Test
   public void ignoresProgressOfAnUpdateAClientRequested() {
      replay(registry);

      adaptor.handleFirmwareUpgradeProcessEvent(HUB_ID, hubProgress(clientUpgradeRequest()));
   }

   private PlatformMessage upgradeRequest() {
      return HubRegistrationRegistry.firmwareUpgradeRequest(upgradeBody(), hub).create();
   }

   private PlatformMessage clientUpgradeRequest() {
      return PlatformMessage.buildRequest(upgradeBody(), Address.clientAddress("android", "session"), Address.fromString(hub.getAddress()))
            .withCorrelationId(UUID.randomUUID().toString())
            .create();
   }

   private static MessageBody upgradeBody() {
      return HubAdvancedCapability.FirmwareUpdateRequest.builder()
            .withUrl("https://example.com/hubOS.bin")
            .withPriority(HubAdvancedCapability.FirmwareUpdateRequest.PRIORITY_URGENT)
            .withType(HubAdvancedCapability.FirmwareUpdateRequest.TYPE_FIRMWARE)
            .build();
   }

   private static MessageBody refused() {
      return FirmwareUpdateResponse.builder().withStatus(FirmwareUpdateResponse.STATUS_REFUSED).build();
   }

   // the agent answers with PlatformMessage.buildResponse (Port.error / Port.reply), and hub-bridge
   // reads it back off the wire, so the destination and correlation id go through JSON
   private PlatformMessage hubReply(PlatformMessage request, MessageBody body) {
      return overTheWire(PlatformMessage.buildResponse(request, body, Address.hubService(HUB_ID, "hub")).create());
   }

   // progress is a plain send to the request's source (Port.send), with no correlation id
   private PlatformMessage hubProgress(PlatformMessage request) {
      MessageBody progress = HubAdvancedCapability.FirmwareUpgradeProcessEvent.builder()
            .withStatus("DOWNLOADING")
            .withPercentDone(0.5)
            .build();
      return overTheWire(PlatformMessage.buildMessage(progress, Address.hubService(HUB_ID, "hub"), request.getSource()).create());
   }

   private static PlatformMessage overTheWire(PlatformMessage message) {
      byte[] wire = JSON.createSerializer(PlatformMessage.class).serialize(message);
      return JSON.createDeserializer(PlatformMessage.class).deserialize(wire);
   }
}
