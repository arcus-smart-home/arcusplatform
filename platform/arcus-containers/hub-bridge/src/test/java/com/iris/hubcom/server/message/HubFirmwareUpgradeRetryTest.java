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

import static org.easymock.EasyMock.anyObject;
import static org.easymock.EasyMock.capture;
import static org.easymock.EasyMock.createMock;
import static org.easymock.EasyMock.createNiceMock;
import static org.easymock.EasyMock.eq;
import static org.easymock.EasyMock.expect;
import static org.easymock.EasyMock.expectLastCall;
import static org.easymock.EasyMock.replay;
import static org.easymock.EasyMock.verify;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.easymock.Capture;
import org.easymock.CaptureType;
import org.easymock.EasyMock;
import org.junit.Test;

import com.google.common.collect.ImmutableMap;
import com.google.inject.Guice;
import com.iris.bridge.bus.PlatformBusService;
import com.iris.bridge.server.client.Client;
import com.iris.capability.attribute.transform.BeanAttributesTransformer;
import com.iris.core.dao.HubDAO;
import com.iris.hubcom.server.session.HubSession;
import com.iris.io.json.JSON;
import com.iris.messages.HubMessage;
import com.iris.messages.MessageBody;
import com.iris.messages.MessageConstants;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.HubAdvancedCapability;
import com.iris.messages.capability.HubCapability;
import com.iris.messages.errors.Errors;
import com.iris.messages.model.Hub;
import com.iris.messages.services.PlatformConstants;
import com.iris.platform.hub.registration.HubRegistrationMessageHandlerAdaptor;
import com.iris.platform.hub.registration.HubRegistrationRegistry;
import com.iris.platform.partition.Partitioner;
import com.iris.population.HubPopulationResolver;
import com.iris.population.PlacePopulationCacheManager;

import io.netty.channel.Channel;

public class HubFirmwareUpgradeRetryTest {
   private static final String HUB_ID = "ABC-1234";
   private static final Address HUB = Address.hubService(HUB_ID, "hub");
   private static final long DELAY_SECS = 600;

   private final AtomicInteger retried = new AtomicInteger();
   private final Capture<Runnable> scheduled = EasyMock.newCapture();

   @Test
   public void aFailedUpgradeIsOfferedAgainAfterTheDelay() {
      ScheduledExecutorService executor = executorExpectingOneTask();
      HubSession session = session(true, true, retried::incrementAndGet);
      session.finishFirmwareUpgradeRetry();
      expectLastCall();
      replay(session);

      assertTrue(new HubFirmwareUpgradeRetry(executor, DELAY_SECS).schedule(session));
      assertEquals("nothing is sent before the delay", 0, retried.get());

      scheduled.getValue().run();
      assertEquals(1, retried.get());
      verify(executor, session);
   }

   @Test
   public void aHubThatDisconnectedBeforeTheDelayIsLeftAlone() {
      ScheduledExecutorService executor = executorExpectingOneTask();
      Channel channel = createMock(Channel.class);
      expect(channel.isActive()).andReturn(true);
      expect(channel.isActive()).andReturn(false);
      HubSession session = createNiceMock(HubSession.class);
      expect(session.getHubId()).andReturn(HUB_ID).anyTimes();
      expect(session.getChannel()).andReturn(channel).anyTimes();
      expect(session.getFirmwareUpgradeRetry()).andReturn(retried::incrementAndGet).anyTimes();
      expect(session.startFirmwareUpgradeRetry()).andReturn(true);
      replay(channel, session);

      assertTrue(new HubFirmwareUpgradeRetry(executor, DELAY_SECS).schedule(session));
      scheduled.getValue().run();
      assertEquals(0, retried.get());
   }

   @Test
   public void onlyOneRetryWaitsAtATime() {
      ScheduledExecutorService executor = executorExpectingNothing();
      HubSession session = session(true, false, retried::incrementAndGet);
      replay(session);

      assertFalse(new HubFirmwareUpgradeRetry(executor, DELAY_SECS).schedule(session));
      verify(executor);
   }

   @Test
   public void aSessionThatWasNeverSentAnUpgradeIsNotRetried() {
      ScheduledExecutorService executor = executorExpectingNothing();
      HubSession session = session(true, true, null);
      replay(session);

      assertFalse(new HubFirmwareUpgradeRetry(executor, DELAY_SECS).schedule(session));
      verify(executor);
   }

   @Test
   public void aDelayOfZeroTurnsRetriesOff() {
      ScheduledExecutorService executor = executorExpectingNothing();
      HubSession session = session(true, true, retried::incrementAndGet);
      replay(session);

      assertFalse(new HubFirmwareUpgradeRetry(executor, 0).schedule(session));
      verify(executor);
   }

   @Test
   public void aRetryThatThrowsDoesNotEscape() {
      ScheduledExecutorService executor = executorExpectingOneTask();
      HubSession session = session(true, true, () -> { throw new IllegalStateException("cassandra is down"); });
      replay(session);

      assertTrue(new HubFirmwareUpgradeRetry(executor, DELAY_SECS).schedule(session));
      scheduled.getValue().run();
   }

   // hub-bridge has no binding for it, so Guice has to be able to build it by itself
   @Test
   public void guiceBuildsItWithTheDefaultDelay() {
      HubFirmwareUpgradeRetry retry = Guice.createInjector().getInstance(HubFirmwareUpgradeRetry.class);
      try {
         HubSession session = session(true, false, retried::incrementAndGet);
         replay(session);
         assertFalse(retry.schedule(session));
      }
      finally {
         retry.stop();
      }
   }

   // only the hub failing the registry's own upgrade request is retried, not every error a hub sends
   @Test
   public void theErrorHandlerRetriesOnlyAFailedRegistryUpgrade() {
      PlatformMessage error = PlatformMessage.buildMessage(Errors.fromCode("download.failed", "connection reset"),
            HUB, Address.platformService(PlatformConstants.SERVICE_HUB)).create();

      for (boolean failedUpgrade : new boolean[] { true, false }) {
         HubRegistrationMessageHandlerAdaptor adaptor = createMock(HubRegistrationMessageHandlerAdaptor.class);
         expect(adaptor.handleErrorEvent(HUB_ID, error)).andReturn(failedUpgrade);
         HubFirmwareUpgradeRetry retry = createMock(HubFirmwareUpgradeRetry.class);
         HubSession session = createNiceMock(HubSession.class);
         expect(session.getHubId()).andReturn(HUB_ID).anyTimes();
         if (failedUpgrade) {
            expect(retry.schedule(session)).andReturn(true);
         }
         replay(adaptor, retry, session);

         new HubErrorEventHandler(adaptor, retry, createNiceMock(PlatformBusService.class),
               createNiceMock(PlacePopulationCacheManager.class)).handle(session, error);
         verify(adaptor, retry);
      }
   }

   // what the connect handler leaves on the session checks the firmware again and sends a new request
   @SuppressWarnings("unchecked")
   @Test
   public void theConnectHandlersRetrySendsANewUpgradeRequest() {
      MessageBody upgrade = HubAdvancedCapability.FirmwareUpdateRequest.builder()
            .withUrl("https://example.com/hubOS.bin")
            .withPriority(HubAdvancedCapability.FirmwareUpdateRequest.PRIORITY_URGENT)
            .withType(HubAdvancedCapability.FirmwareUpdateRequest.TYPE_FIRMWARE)
            .build();

      HubRegistrationRegistry registry = createMock(HubRegistrationRegistry.class);
      registry.online(HUB_ID);
      expectLastCall().times(2);
      expect(registry.upgradeIfNeeded(anyObject(Hub.class), eq("3.2.0.010"), eq("general"))).andReturn(upgrade).times(2);

      HubPopulationResolver populations = createNiceMock(HubPopulationResolver.class);
      expect(populations.getPopulationNameForHub(anyObject(Hub.class))).andReturn("general").anyTimes();

      Channel channel = createNiceMock(Channel.class);
      expect(channel.isActive()).andReturn(true).anyTimes();
      HubSession session = createNiceMock(HubSession.class);
      expect(session.getHubId()).andReturn(HUB_ID).anyTimes();
      expect(session.getChannel()).andReturn(channel).anyTimes();
      // unauthenticated, so the handler stops right after the upgrade
      expect(session.getClient()).andReturn(createNiceMock(Client.class)).anyTimes();
      Capture<byte[]> sent = EasyMock.newCapture(CaptureType.ALL);
      session.sendMessage(capture(sent));
      expectLastCall().times(2);
      Capture<Runnable> retry = EasyMock.newCapture(CaptureType.ALL);
      session.setFirmwareUpgradeRetry(capture(retry));
      expectLastCall().times(2);
      replay(registry, populations, channel, session);

      HubConnectedHandler handler = new HubConnectedHandler(
            createNiceMock(PlatformBusService.class),
            createNiceMock(BeanAttributesTransformer.class),
            createNiceMock(HubDAO.class),
            createNiceMock(Partitioner.class),
            registry,
            populations,
            createNiceMock(PlacePopulationCacheManager.class));

      MessageBody connected = MessageBody.buildMessage(MessageConstants.MSG_HUB_CONNECTED_EVENT, ImmutableMap.<String, Object>of(
            HubAdvancedCapability.ATTR_OSVER, "3.2.0.010",
            HubAdvancedCapability.ATTR_AGENTVER, "2.13.0",
            HubCapability.ATTR_MODEL, "IH300"));
      handler.handle(session, PlatformMessage.buildMessage(connected, HUB, Address.platformService(PlatformConstants.SERVICE_HUB)).create());
      assertEquals(1, sent.getValues().size());

      retry.getValues().get(0).run();

      verify(registry, session);
      assertEquals(2, sent.getValues().size());
      HubMessage frame = JSON.createDeserializer(HubMessage.class).deserialize(sent.getValues().get(1));
      PlatformMessage request = JSON.createDeserializer(PlatformMessage.class).deserialize(frame.getPayload());
      assertEquals(HubAdvancedCapability.FirmwareUpdateRequest.NAME, request.getMessageType());
      assertTrue(HubRegistrationRegistry.isFirmwareUpgradeReply(
            PlatformMessage.buildResponse(request, Errors.fromCode("download.failed", "connection reset"), HUB).create()));
   }

   private ScheduledExecutorService executorExpectingOneTask() {
      ScheduledExecutorService executor = createMock(ScheduledExecutorService.class);
      expect(executor.schedule(capture(scheduled), eq(DELAY_SECS), eq(TimeUnit.SECONDS))).andReturn(null);
      replay(executor);
      return executor;
   }

   private ScheduledExecutorService executorExpectingNothing() {
      ScheduledExecutorService executor = createMock(ScheduledExecutorService.class);
      replay(executor);
      return executor;
   }

   private HubSession session(boolean active, boolean noRetryWaiting, Runnable retry) {
      Channel channel = createNiceMock(Channel.class);
      expect(channel.isActive()).andReturn(active).anyTimes();
      replay(channel);
      HubSession session = createNiceMock(HubSession.class);
      expect(session.getHubId()).andReturn(HUB_ID).anyTimes();
      expect(session.getChannel()).andReturn(channel).anyTimes();
      expect(session.getFirmwareUpgradeRetry()).andReturn(retry).anyTimes();
      expect(session.startFirmwareUpgradeRetry()).andReturn(noRetryWaiting).anyTimes();
      return session;
   }
}
