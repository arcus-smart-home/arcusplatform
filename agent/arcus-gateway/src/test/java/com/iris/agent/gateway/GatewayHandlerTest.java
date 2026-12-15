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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.net.URI;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshakerFactory;
import io.netty.handler.codec.http.websocketx.WebSocketVersion;

public class GatewayHandlerTest {
   private final GatewayHandler handler = new GatewayHandler(WebSocketClientHandshakerFactory.newHandshaker(
         URI.create("ws://localhost/hub/1.0"), WebSocketVersion.V13, null, false, new DefaultHttpHeaders()));
   private final EmbeddedChannel channel = new EmbeddedChannel(new HttpClientCodec(), handler);

   @Test
   public void runsATaskOnTheEventLoopLater() {
      AtomicInteger runs = new AtomicInteger();

      assertTrue(handler.execute(runs::incrementAndGet));
      assertEquals(0, runs.get());

      channel.runPendingTasks();
      assertEquals(1, runs.get());
   }

   @Test
   public void refusesATaskOnceClosed() {
      AtomicInteger runs = new AtomicInteger();
      handler.close();

      assertFalse(handler.execute(runs::incrementAndGet));
      channel.runPendingTasks();
      assertEquals(0, runs.get());
   }
}
