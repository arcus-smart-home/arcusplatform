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
package com.iris.bridge.server.netty;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Test;

import com.iris.bridge.server.config.BridgeServerConfig;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;

/**
 * An EmbeddedChannel holds what is written to it until it is flushed, which
 * stands in for a peer that isn't reading.
 */
public class OutboundBackPressureHandlerTest {
   // Netty counts some overhead for each queued message on top of its bytes,
   // so these are far enough apart for that not to matter
   private static final int LOW = 1000;
   private static final int HIGH = 2000;
   private static final int MAX_PENDING = 10000;
   private static final int TIMEOUT_SEC = 120;

   private EmbeddedChannel channel;

   @After
   public void tearDown() {
      if (channel != null) {
         channel.finishAndReleaseAll();
      }
   }

   @Test
   public void testReadsPauseWhileUnwritableAndResume() {
      start(config());

      channel.write(bytes(HIGH + 1));
      assertFalse(channel.isWritable());
      assertFalse(channel.config().isAutoRead());

      channel.flush();
      assertTrue(channel.isWritable());
      assertTrue(channel.config().isAutoRead());
      assertTrue(channel.isOpen());
   }

   @Test
   public void testReadsNotPausedWhenTurnedOff() {
      BridgeServerConfig config = config();
      config.setPauseReadsWhenUnwritable(false);
      start(config);

      channel.write(bytes(HIGH + 1));
      assertFalse(channel.isWritable());
      assertTrue(channel.config().isAutoRead());
   }

   @Test
   public void testWritesBelowTheHighMarkChangeNothing() {
      start(config());

      channel.write(bytes(HIGH / 2));
      assertTrue(channel.isWritable());
      assertTrue(channel.config().isAutoRead());

      pass(TIMEOUT_SEC * 2);
      assertTrue(channel.isOpen());
   }

   @Test
   public void testClosedAfterStayingUnwritableForTheTimeout() {
      start(config());

      ByteBuf message = bytes(HIGH + 1);
      channel.write(message);
      pass(TIMEOUT_SEC - 1);
      assertTrue(channel.isOpen());

      pass(2);
      assertFalse(channel.isOpen());
      assertEquals(0, message.refCnt());
   }

   @Test
   public void testNotClosedWhenWritableAgainBeforeTheTimeout() {
      start(config());

      channel.write(bytes(HIGH + 1));
      pass(TIMEOUT_SEC - 1);
      channel.flush();
      pass(TIMEOUT_SEC * 2);

      assertTrue(channel.isOpen());
   }

   @Test
   public void testTimeoutStartsOverEachTimeTheChannelTurnsUnwritable() {
      start(config());

      // slow but draining: unwritable most of the time, never for the whole timeout
      for (int i = 0; i < 5; i++) {
         channel.write(bytes(HIGH + 1));
         pass(TIMEOUT_SEC - 1);
         channel.flush();
         pass(1);
      }
      assertTrue(channel.isOpen());

      channel.write(bytes(HIGH + 1));
      pass(TIMEOUT_SEC + 1);
      assertFalse(channel.isOpen());
   }

   @Test
   public void testNoTimeoutWhenTurnedOff() {
      BridgeServerConfig config = config();
      config.setUnwritableTimeout(0);
      start(config);

      channel.write(bytes(HIGH + 1));
      pass(TIMEOUT_SEC * 10);

      assertTrue(channel.isOpen());
   }

   @Test
   public void testClosedWhenTooMuchIsWaitingToBeSent() {
      start(config());

      ByteBuf first = bytes(MAX_PENDING / 2);
      ByteBuf second = bytes(MAX_PENDING / 2);
      ByteBuf third = bytes(1);
      channel.write(first);
      // under the limit when it is written, takes the total over it
      ChannelFuture overTheLimit = channel.write(second);
      assertTrue(channel.isOpen());

      ChannelFuture refused = channel.write(third);

      assertFalse(channel.isOpen());
      assertTrue(refused.isDone());
      assertFalse(refused.isSuccess());
      assertFalse(overTheLimit.isSuccess());
      assertEquals(0, first.refCnt());
      assertEquals(0, second.refCnt());
      assertEquals(0, third.refCnt());
   }

   @Test
   public void testNoLimitOnWaitingBytesWhenTurnedOff() {
      BridgeServerConfig config = config();
      config.setMaxPendingWriteBytes(0);
      start(config);

      for (int i = 0; i < 10; i++) {
         channel.write(bytes(MAX_PENDING));
      }

      assertTrue(channel.isOpen());
   }

   @Test
   public void testWritesAfterAFlushStartFromZero() {
      start(config());

      for (int i = 0; i < 10; i++) {
         channel.write(bytes(MAX_PENDING));
         channel.flush();
      }

      assertTrue(channel.isOpen());
      assertEquals(10, channel.outboundMessages().size());
   }

   private void start(BridgeServerConfig config) {
      channel = new EmbeddedChannel();
      channel.config().setWriteBufferWaterMark(new WriteBufferWaterMark(LOW, HIGH));
      channel.freezeTime();
      channel.pipeline().addLast(new OutboundBackPressureHandler(config));
   }

   private void pass(int seconds) {
      channel.advanceTimeBy(seconds, TimeUnit.SECONDS);
      channel.runScheduledPendingTasks();
   }

   private static BridgeServerConfig config() {
      BridgeServerConfig config = new BridgeServerConfig();
      config.setMaxPendingWriteBytes(MAX_PENDING);
      config.setUnwritableTimeout(TIMEOUT_SEC);
      return config;
   }

   private static ByteBuf bytes(int size) {
      return Unpooled.wrappedBuffer(new byte[size]);
   }
}
