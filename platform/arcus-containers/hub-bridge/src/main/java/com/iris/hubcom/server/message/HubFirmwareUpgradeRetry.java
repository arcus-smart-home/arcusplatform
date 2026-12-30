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

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import javax.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.codahale.metrics.Counter;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.google.inject.name.Named;
import com.iris.hubcom.server.session.HubSession;
import com.iris.metrics.IrisMetrics;
import com.iris.util.ThreadPoolBuilder;

/**
 * Offers a hub its firmware upgrade again after the hub reports that the upgrade failed.
 *
 * The hub tries a download once per request and hub-bridge only sends the request when the hub
 * connects, so a hub that fails a download and stays connected would otherwise sit on its old
 * firmware, unauthorized, until something made it reconnect.
 *
 * The retry runs what the connect handler ran: it resolves the hub's target firmware again and
 * sends a new request if one is still needed. It keeps going, one attempt per delay, for as long
 * as the hub stays connected and keeps reporting failures. A hub that reconnects gets a request
 * from the connect handler as before.
 */
@Singleton
public class HubFirmwareUpgradeRetry {
   private static final Logger log = LoggerFactory.getLogger(HubFirmwareUpgradeRetry.class);

   // 0 turns retries off
   @Inject(optional = true)
   @Named("hub.firmware.upgrade.retry.delay.secs")
   private long retryDelaySecs = 600;

   private final ScheduledExecutorService executor;
   private final Counter retries = IrisMetrics.metrics("hub.registration").counter("firmware.upgrade.retries");

   public HubFirmwareUpgradeRetry() {
      this(ThreadPoolBuilder.newSingleThreadedScheduler("hub-firmware-upgrade-retry"));
   }

   HubFirmwareUpgradeRetry(ScheduledExecutorService executor) {
      this.executor = executor;
   }

   HubFirmwareUpgradeRetry(ScheduledExecutorService executor, long retryDelaySecs) {
      this(executor);
      this.retryDelaySecs = retryDelaySecs;
   }

   @PreDestroy
   public void stop() {
      executor.shutdownNow();
   }

   /**
    * Schedules one retry for the session's hub. False if retries are off, no upgrade was sent on
    * this session, the hub has gone, or a retry is already waiting.
    */
   public boolean schedule(HubSession session) {
      Runnable retry = session.getFirmwareUpgradeRetry();
      if (retryDelaySecs <= 0 || retry == null || !session.getChannel().isActive()) {
         return false;
      }
      if (!session.startFirmwareUpgradeRetry()) {
         return false;
      }
      log.info("Hub [{}] failed its firmware upgrade, offering it again in {} seconds", session.getHubId(), retryDelaySecs);
      executor.schedule(() -> run(session, retry), retryDelaySecs, TimeUnit.SECONDS);
      return true;
   }

   private void run(HubSession session, Runnable retry) {
      session.finishFirmwareUpgradeRetry();
      if (!session.getChannel().isActive()) {
         log.debug("Hub [{}] disconnected before its firmware upgrade retry", session.getHubId());
         return;
      }
      try {
         retries.inc();
         retry.run();
      }
      catch (Exception e) {
         log.warn("Could not offer hub [{}] its firmware upgrade again", session.getHubId(), e);
      }
   }
}
