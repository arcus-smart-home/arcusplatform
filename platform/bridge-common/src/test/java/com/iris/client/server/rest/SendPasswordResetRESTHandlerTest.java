/*
 * Copyright 2026 Arcus Project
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
package com.iris.client.server.rest;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.util.UUID;

import org.easymock.Capture;
import org.easymock.EasyMock;
import org.junit.Before;
import org.junit.Test;

import com.google.common.util.concurrent.Futures;
import com.iris.bridge.metrics.BridgeMetrics;
import com.iris.bridge.server.http.impl.auth.AlwaysAllow;
import com.iris.core.dao.PersonDAO;
import com.iris.core.notification.Notifications;
import com.iris.core.platform.PlatformMessageBus;
import com.iris.io.json.JSON;
import com.iris.messages.ClientMessage;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.capability.NotificationCapability;
import com.iris.messages.model.Person;
import com.iris.messages.service.PersonService;

import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.CharsetUtil;

/**
 * A password reset goes by email whatever method is asked for: no phone channel has a password reset message.
 */
public class SendPasswordResetRESTHandlerTest {
   private static final String EMAIL = "reset@example.invalid";

   private final Person person = new Person();
   private PersonDAO personDao;
   private PlatformMessageBus bus;
   private SendPasswordResetRESTHandler handler;

   @Before
   public void setUp() {
      person.setId(UUID.randomUUID());
      person.setEmail(EMAIL);
      personDao = EasyMock.createMock(PersonDAO.class);
      bus = EasyMock.createMock(PlatformMessageBus.class);
      handler = new SendPasswordResetRESTHandler(personDao, bus, EasyMock.createNiceMock(BridgeMetrics.class), new AlwaysAllow());
   }

   private static FullHttpRequest request(String email, String method) {
      MessageBody body = PersonService.SendPasswordResetRequest.builder()
            .withEmail(email)
            .withMethod(method)
            .build();
      ClientMessage message = ClientMessage.builder()
            .withCorrelationId("correlation")
            .withPayload(body)
            .create();
      return new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/person/SendPasswordReset",
            Unpooled.copiedBuffer(JSON.toJson(message), CharsetUtil.UTF_8));
   }

   private MessageBody sentFor(String method) throws Exception {
      EasyMock.expect(personDao.findByEmail(EMAIL)).andReturn(person);
      EasyMock.expect(personDao.generatePasswordResetToken(EMAIL)).andReturn("token");
      Capture<PlatformMessage> sent = EasyMock.newCapture();
      EasyMock.expect(bus.send(EasyMock.capture(sent))).andReturn(Futures.immediateFuture(null)).once();
      EasyMock.replay(personDao, bus);

      FullHttpResponse response = handler.respond(request(EMAIL, method), null);

      assertEquals(HttpResponseStatus.OK, response.status());
      EasyMock.verify(personDao, bus);
      MessageBody notify = sent.getValue().getValue();
      assertEquals(NotificationCapability.NotifyRequest.NAME, notify.getMessageType());
      assertEquals(Notifications.PasswordReset.KEY, NotificationCapability.NotifyRequest.getMsgKey(notify));
      assertEquals(person.getId().toString(), NotificationCapability.NotifyRequest.getPersonId(notify));
      assertEquals("token", NotificationCapability.NotifyRequest.getMsgParams(notify).get(Notifications.PasswordReset.PARAM_TOKEN));
      return notify;
   }

   // HIGH would try the phone first: a call without a place is refused, and the push that follows has no
   // template, so on a person with a mobile device the reset reached nobody
   @Test
   public void aResetAskedForByPhoneGoesByEmail() throws Exception {
      MessageBody notify = sentFor(PersonService.SendPasswordResetRequest.METHOD_IVR);
      assertEquals(NotificationCapability.NotifyRequest.PRIORITY_LOW, NotificationCapability.NotifyRequest.getPriority(notify));
      assertNull("a reset is not for a place", NotificationCapability.NotifyRequest.getPlaceId(notify));
   }

   @Test
   public void aResetAskedForByEmailGoesByEmail() throws Exception {
      MessageBody notify = sentFor(PersonService.SendPasswordResetRequest.METHOD_EMAIL);
      assertEquals(NotificationCapability.NotifyRequest.PRIORITY_LOW, NotificationCapability.NotifyRequest.getPriority(notify));
   }

   // the answer does not say whether the address is known
   @Test
   public void anUnknownAddressSendsNothing() throws Exception {
      EasyMock.expect(personDao.findByEmail(EMAIL)).andReturn(null);
      EasyMock.replay(personDao, bus);

      FullHttpResponse response = handler.respond(request(EMAIL, PersonService.SendPasswordResetRequest.METHOD_IVR), null);

      assertEquals(HttpResponseStatus.OK, response.status());
      EasyMock.verify(personDao, bus);
   }
}
