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
package com.iris.agent.gateway;

import static com.iris.agent.gateway.GatewayOutboundQueueTest.drainAll;
import static org.easymock.EasyMock.anyObject;
import static org.easymock.EasyMock.createMock;
import static org.easymock.EasyMock.expect;
import static org.easymock.EasyMock.replay;
import static org.easymock.EasyMock.verify;
import static org.junit.Assert.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.Test;

import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.Capability;

public class GatewayRecvTest {
   private final GatewayConnection conn = createMock(GatewayConnection.class);
   private final GatewayOutboundQueue queue = new GatewayOutboundQueue();
   private final PlatformMessage message = valueChange("ON");

   @Test
   public void sendsAMessageQueuedJustAfterTheConnectionWasAuthorized() {
      // not authorized yet when sent...
      expect(conn.send(message)).andReturn(false);
      // ...but authorized, and the queue drained, before it was queued
      expect(conn.isAuthorized()).andReturn(true);
      // so it goes out now instead of waiting for the next reconnect
      expect(conn.send(message)).andReturn(true);
      replay(conn);

      Gateway.sendOrQueue(conn, queue, message);

      verify(conn);
      assertEquals(List.of(), drainAll(queue, System.nanoTime()));
   }

   @Test
   public void keepsAMessageQueuedUntilAuthorized() {
      expect(conn.send(message)).andReturn(false);
      expect(conn.isAuthorized()).andReturn(false);
      replay(conn);

      Gateway.sendOrQueue(conn, queue, message);

      verify(conn);
      assertEquals(List.of(message), drainAll(queue, System.nanoTime()));
   }

   @Test
   public void queuesWithoutAConnection() {
      Gateway.sendOrQueue(null, queue, message);

      assertEquals(List.of(message), drainAll(queue, System.nanoTime()));
   }

   @Test
   public void keepsQueuedMessagesWhenTheConnectionHasClosed() {
      PlatformMessage earlier = valueChange("OFF");
      Gateway.sendOrQueue(null, queue, earlier);

      // close() clears the channel, so every send fails, but the connection still reads as
      // authorized until the event loop handles the close
      expect(conn.send(anyObject(PlatformMessage.class))).andReturn(false).anyTimes();
      expect(conn.isAuthorized()).andReturn(true).anyTimes();
      replay(conn);

      Gateway.sendOrQueue(conn, queue, message);

      assertEquals(List.of(earlier, message), drainAll(queue, System.nanoTime()));
   }

   private static PlatformMessage valueChange(String state) {
      return PlatformMessage
            .buildBroadcast(MessageBody.buildMessage(Capability.EVENT_VALUE_CHANGE, Map.of("swit:state", state)), Address.platformDriverAddress(UUID.randomUUID()))
            .create();
   }
}
