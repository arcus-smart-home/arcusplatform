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
package com.iris.bridge.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Map;

import org.junit.Test;

import com.iris.bridge.server.config.BridgeServerConfig;

import io.netty.channel.ChannelOption;
import io.netty.channel.WriteBufferWaterMark;

public class BridgeConfigModuleTest {

   @Test
   public void testChildChannelsGetTheConfiguredWriteBufferWaterMark() {
      BridgeServerConfig config = new BridgeServerConfig();
      config.setWriteBufferLowWaterMark(1000);
      config.setWriteBufferHighWaterMark(2000);

      Map<ChannelOption<?>, Object> options = new BridgeConfigModule(null).provideTcpChannelOptions(config);

      WriteBufferWaterMark waterMark = (WriteBufferWaterMark) options.get(ChannelOption.WRITE_BUFFER_WATER_MARK);
      assertEquals(1000, waterMark.low());
      assertEquals(2000, waterMark.high());
   }

   @Test
   public void testDefaultWriteBufferWaterMark() {
      Map<ChannelOption<?>, Object> options = new BridgeConfigModule(null).provideTcpChannelOptions(new BridgeServerConfig());

      WriteBufferWaterMark waterMark = (WriteBufferWaterMark) options.get(ChannelOption.WRITE_BUFFER_WATER_MARK);
      assertEquals(32 * 1024, waterMark.low());
      assertEquals(64 * 1024, waterMark.high());
   }

   @Test
   public void testHighWaterMarkBelowLowNamesTheSettings() {
      BridgeServerConfig config = new BridgeServerConfig();
      config.setWriteBufferLowWaterMark(2000);
      config.setWriteBufferHighWaterMark(1000);

      assertInvalidWaterMark(config, "[low=2000, high=1000]");
   }

   @Test
   public void testNegativeLowWaterMarkNamesTheSettings() {
      BridgeServerConfig config = new BridgeServerConfig();
      config.setWriteBufferLowWaterMark(-1);

      assertInvalidWaterMark(config, "[low=-1, high=65536]");
   }

   @Test
   public void testEqualWaterMarksAreAllowed() {
      BridgeServerConfig config = new BridgeServerConfig();
      config.setWriteBufferLowWaterMark(1000);
      config.setWriteBufferHighWaterMark(1000);

      Map<ChannelOption<?>, Object> options = new BridgeConfigModule(null).provideTcpChannelOptions(config);

      WriteBufferWaterMark waterMark = (WriteBufferWaterMark) options.get(ChannelOption.WRITE_BUFFER_WATER_MARK);
      assertEquals(1000, waterMark.low());
      assertEquals(1000, waterMark.high());
   }

   private static void assertInvalidWaterMark(BridgeServerConfig config, String values) {
      try {
         new BridgeConfigModule(null).provideTcpChannelOptions(config);
         fail("Expected the water marks to be refused");
      } catch (IllegalArgumentException e) {
         assertTrue(e.getMessage(), e.getMessage().contains("web.socket.write.buffer.low.bytes"));
         assertTrue(e.getMessage(), e.getMessage().contains("web.socket.write.buffer.high.bytes"));
         assertTrue(e.getMessage(), e.getMessage().contains(values));
      }
   }
}
