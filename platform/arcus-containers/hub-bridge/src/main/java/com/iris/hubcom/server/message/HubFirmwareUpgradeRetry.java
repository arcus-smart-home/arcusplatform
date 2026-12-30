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
 * Offers a hub its firmware upgrade again if it is still connected, on the same session, some time
 * after hub-bridge sent it an upgrade request.
 *
 * The hub tries a download once per request, and hub-bridge only sends the request when the hub
 * connects. A hub that was sent an upgrade is not authorized, and the agent sends nothing but its
 * connect and registration messages until it is, so it cannot report that a download failed:
 * its error is dropped on the hub. Without this, such a hub sits on its old firmware, cut off,
 * until something makes it reconnect.
 *
 * A successful upgrade reboots the hub, which ends the session, so a session that outlives the
 * delay means the upgrade has not happened. The retry runs what the connect handler ran: it
 * resolves the hub's target firmware again and sends a new request if one is still needed. A hub
 * that is still downloading refuses the duplicate. It keeps going, one attempt per delay, for as
 * long as the session lasts.
 */
@Singleton
public class HubFirmwareUpgradeRetry {
   private static final Logger log = LoggerFactory.getLogger(HubFirmwareUpgradeRetry.class);

   // 0 turns retries off
   @Inject(optional = true)
   @Named("hub.firmware.upgrade.retry.delay.secs")
   private long retryDelaySecs = 900;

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
    * Schedules one retry for the session's hub. False if retries are off, the hub has gone, or a
    * retry is already waiting.
    */
   public boolean schedule(HubSession session, Runnable retry) {
      if (retryDelaySecs <= 0 || !session.getChannel().isActive()) {
         return false;
      }
      if (!session.startFirmwareUpgradeRetry()) {
         return false;
      }
      log.debug("Hub [{}] was sent a firmware upgrade, checking again in {} seconds", session.getHubId(), retryDelaySecs);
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
         log.info("Hub [{}] is still connected {} seconds after it was sent a firmware upgrade, checking again", session.getHubId(), retryDelaySecs);
         retries.inc();
         retry.run();
      }
      catch (Exception e) {
         log.warn("Could not offer hub [{}] its firmware upgrade again", session.getHubId(), e);
      }
   }
}
