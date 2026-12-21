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
import static org.junit.Assert.assertTrue;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.iris.agent.watchdog.WatchdogPoke;

import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.EventLoopGroup;

public class GatewayPokeHandlerTest {
   private EventLoopGroup eventLoopGroup;
   private CountingPoke watchdog;
   private GatewayPokeHandler handler;

   @Before
   public void setUp() {
      eventLoopGroup = new DefaultEventLoopGroup(1);
      watchdog = new CountingPoke();
      handler = new GatewayPokeHandler(watchdog);
   }

   @After
   public void tearDown() throws Exception {
      eventLoopGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).await(5, TimeUnit.SECONDS);
   }

   // A hub with no DNS or no address on its interface never opens a channel, so nothing in
   // this test does either: the pokes have to come from the event loop alone.
   @Test
   public void pokesWithoutAnyChannel() throws Exception {
      handler.pokeFrom(eventLoopGroup, 10, TimeUnit.MILLISECONDS);

      assertTrue("event loop did not keep poking", watchdog.pokes.tryAcquire(3, 5, TimeUnit.SECONDS));
   }

   // The check is there to catch an event loop that has stopped running tasks.
   @Test
   public void stopsPokingWhenTheEventLoopIsBlocked() throws Exception {
      handler.pokeFrom(eventLoopGroup, 10, TimeUnit.MILLISECONDS);
      assertTrue(watchdog.pokes.tryAcquire(1, 5, TimeUnit.SECONDS));

      Semaphore blocked = new Semaphore(0);
      Semaphore release = new Semaphore(0);
      eventLoopGroup.execute(() -> {
         blocked.release();
         release.acquireUninterruptibly();
      });

      try {
         assertTrue(blocked.tryAcquire(5, TimeUnit.SECONDS));
         watchdog.pokes.drainPermits();
         Thread.sleep(200);
         assertEquals(0, watchdog.pokes.availablePermits());
      } finally {
         release.release();
      }
   }

   private static final class CountingPoke implements WatchdogPoke {
      private final Semaphore pokes = new Semaphore(0);

      @Override
      public void poke() {
         pokes.release();
      }

      @Override
      public void shutdown() {
      }
   }
}
