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
package com.iris.platform.services.hub.handlers;

import java.util.UUID;

import org.easymock.EasyMock;
import org.junit.Test;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.inject.Inject;
import com.iris.capability.attribute.transform.BeanAttributesTransformer;
import com.iris.core.dao.HubDAO;
import com.iris.core.messaging.memory.InMemoryMessageModule;
import com.iris.core.messaging.memory.InMemoryPlatformMessageBus;
import com.iris.core.platform.ContextualEventMessageHandler;
import com.iris.messages.ErrorEvent;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.Capability;
import com.iris.messages.errors.Errors;
import com.iris.messages.model.Hub;
import com.iris.platform.services.hub.HubService;
import com.iris.test.IrisMockTestCase;
import com.iris.test.Mocks;
import com.iris.test.Modules;

/**
 * Hub ids are short and guessable, so a refused read of SERV:hub:&lt;id&gt; has to get the answer a
 * read of an id that doesn't exist gets, or a caller could test which ids exist. Each test sends
 * the same read twice, once while no hub has the id and once while the hub is at another place,
 * and compares the whole answer HubService sends: error code and message.
 */
@Mocks({HubDAO.class})
@Modules(InMemoryMessageModule.class)
public class HubGetAttributesNotFoundTest extends IrisMockTestCase {
   private static final String HUB_ID = "ABC-1234";

   @Inject private HubDAO hubDao;
   @Inject private InMemoryPlatformMessageBus bus;

   private final UUID hubPlace = UUID.randomUUID();
   private final UUID otherPlace = UUID.randomUUID();
   private BeanAttributesTransformer<Hub> transformer;
   private Hub hub;
   private HubService service;

   @SuppressWarnings("unchecked")
   @Override
   public void setUp() throws Exception {
      super.setUp();
      hub = new Hub();
      hub.setId(HUB_ID);
      hub.setPlace(hubPlace);
      // a refused read must not build the hub's attributes
      transformer = EasyMock.createMock(BeanAttributesTransformer.class);
      service = new HubService(bus, MoreExecutors.directExecutor(), ImmutableSet.of(new HubGetAttributesHandler(transformer)), ImmutableSet.<ContextualEventMessageHandler<Hub>>of(), hubDao);
   }

   private static PlatformMessage read(Address source, UUID place) {
      return PlatformMessage
            .buildRequest(Capability.CMD_GET_ATTRIBUTES, ImmutableMap.<String, Object>of(), source, Address.fromString("SERV:hub:" + HUB_ID))
            .withPlaceId(place)
            .withCorrelationId("test")
            .create();
   }

   private MessageBody answer(PlatformMessage request) {
      service.handleMessage(request);
      PlatformMessage response = bus.poll();
      assertNotNull("no answer", response);
      assertNull("more than one answer", bus.poll());
      return response.getValue();
   }

   private void assertAnsweredAsAMissingHub(PlatformMessage request) {
      EasyMock.expect(hubDao.findById(HUB_ID)).andReturn(null).andReturn(hub);
      replay();
      EasyMock.replay(transformer);

      MessageBody missing = answer(request);
      MessageBody refused = answer(request);

      // the second read found the hub, so its place check refused it
      verify();
      EasyMock.verify(transformer);
      assertEquals(ErrorEvent.MESSAGE_TYPE, missing.getMessageType());
      assertEquals(Errors.CODE_NOT_FOUND, missing.getAttributes().get(ErrorEvent.CODE_ATTR));
      assertEquals(missing, refused);
   }

   @Test
   public void testClientAtAnotherPlaceGetsTheMissingHubAnswer() {
      assertAnsweredAsAMissingHub(read(Address.clientAddress("android", "1"), otherPlace));
   }

   @Test
   public void testAnotherHubGetsTheMissingHubAnswer() {
      // hub-bridge stamps the sending hub's place on everything it forwards
      assertAnsweredAsAMissingHub(read(Address.hubService("DEF-5678", "hub"), otherPlace));
   }
}
