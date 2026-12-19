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

import static org.easymock.EasyMock.anyObject;
import static org.easymock.EasyMock.createMock;
import static org.easymock.EasyMock.expect;
import static org.easymock.EasyMock.getCurrentArguments;
import static org.easymock.EasyMock.replay;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

public class ConnectionWatchdogCheckTest {
   private static final long SECOND_NS = TimeUnit.SECONDS.toNanos(1);

   private final AtomicReference<GatewayConnection> connection = new AtomicReference<>();
   private final long start = System.nanoTime();
   private final Gateway.ConnectionWatchdogCheck check = new Gateway.ConnectionWatchdogCheck(connection);

   @Test
   public void aConnectionThatHeardFromThePlatformRecentlyKeepsTheCheckPassing() throws Exception {
      connection.set(openConnectionQuietFor(1));

      assertTrue(check.check(afterRebootTime()));
   }

   @Test
   public void anOpenConnectionThatHasHeardNothingForLongerThanTheIdleTimeoutCountsAsDown() throws Exception {
      long idleSecs = TimeUnit.NANOSECONDS.toSeconds(GatewayHandler.IDLE_TIMEOUT) + 1;
      connection.set(openConnectionQuietFor(idleSecs));

      assertFalse(check.check(afterRebootTime()));
   }

   @Test
   public void noConnectionCountsAsDown() throws Exception {
      assertTrue(check.check(start + SECOND_NS));
      assertFalse(check.check(afterRebootTime()));
   }

   private long afterRebootTime() {
      return start + Gateway.UNCONN_FORCE_REBOOT_TIME + SECOND_NS;
   }

   // An open connection whose last message from the platform came this long
   // ago, in whatever unit it's asked for
   private static GatewayConnection openConnectionQuietFor(long secs) {
      GatewayConnection conn = createMock(GatewayConnection.class);
      expect(conn.isConnected()).andReturn(true).anyTimes();
      expect(conn.timeSinceLastPlatformMessage(anyObject(TimeUnit.class)))
         .andAnswer(() -> ((TimeUnit) getCurrentArguments()[0]).convert(secs, TimeUnit.SECONDS))
         .anyTimes();
      replay(conn);
      return conn;
   }
}
