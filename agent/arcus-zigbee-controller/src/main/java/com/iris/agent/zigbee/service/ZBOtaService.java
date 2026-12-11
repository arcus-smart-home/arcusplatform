/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * Copyright 2019 Arcus Project
 *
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

package com.iris.agent.zigbee.service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.iris.agent.config.ConfigService;
import com.iris.agent.zigbee.ZBServices;
import com.zsmartsystems.zigbee.IeeeAddress;
import com.zsmartsystems.zigbee.ZigBeeEndpoint;
import com.zsmartsystems.zigbee.ZigBeeNetworkManager;
import com.zsmartsystems.zigbee.ZigBeeNode;
import com.zsmartsystems.zigbee.app.otaserver.ZclOtaUpgradeServer;
import com.zsmartsystems.zigbee.app.otaserver.ZigBeeOtaFile;
import com.zsmartsystems.zigbee.app.otaserver.ZigBeeOtaServerStatus;
import com.zsmartsystems.zigbee.app.otaserver.ZigBeeOtaStatusCallback;
import com.zsmartsystems.zigbee.zcl.ZclCluster;
import com.zsmartsystems.zigbee.zcl.clusters.ZclOtaUpgradeCluster;

public class ZBOtaService {
   private static final Logger logger = LoggerFactory.getLogger(ZBOtaService.class);

   private static final int OTA_CLUSTER_ID = 0x0019;

   // Limits on downloading an image; without them a server that stops
   // answering holds the download's thread for good, and one that keeps
   // sending runs the hub out of memory
   static final String CONNECT_TIMEOUT_KEY = "iris.zigbee.ota.timeout.connect";
   static final String READ_TIMEOUT_KEY = "iris.zigbee.ota.timeout.read";
   static final String DOWNLOAD_TIMEOUT_KEY = "iris.zigbee.ota.timeout.download";
   static final String MAX_IMAGE_BYTES_KEY = "iris.zigbee.ota.max.bytes";
   static final int DEFAULT_CONNECT_TIMEOUT_MS = (int) TimeUnit.SECONDS.toMillis(30);
   static final int DEFAULT_READ_TIMEOUT_MS = (int) TimeUnit.SECONDS.toMillis(60);
   static final long DEFAULT_DOWNLOAD_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(5);
   // ZigBee images are a few hundred KB to a few MB
   static final int DEFAULT_MAX_IMAGE_BYTES = 16 * 1024 * 1024;
   // How long the download and watchdog threads stay once there's nothing to do
   private static final long IDLE_THREAD_SECS = 60;

   private final Supplier<ZigBeeNetworkManager> networkManager;
   // Downloads get their own thread, so a slow one can't hold up the pairing
   // timeouts and offline checks on the ZigBee scheduler
   private final Executor downloads;
   // Ends a download that runs past its deadline, see downloadFirmware
   private final ScheduledExecutorService watchdog;
   private final Supplier<Limits> limits;

   // Active OTA servers keyed by IEEE address
   private final Map<Long, ZclOtaUpgradeServer> activeServers = new ConcurrentHashMap<>();

   // The update each device is waiting on, from its request until its server
   // is attached. Cancelling or resetting takes it away, and a download whose
   // update is no longer the one waiting, because it was cancelled or asked
   // for again, is dropped.
   private final Map<Long, Object> pending = new ConcurrentHashMap<>();
   // Held to attach a server and to cancel, so a cancel finds the update
   // either still pending or attached
   private final Object attachLock = new Object();

   // Callback for reporting progress to the platform
   private OtaProgressCallback progressCallback;

   public interface OtaProgressCallback {
      void onProgress(long ieeeAddr, ZigBeeOtaServerStatus status, int percentComplete);
   }

   /**
    * The limits on one download, read from the configuration when it starts.
    */
   static final class Limits {
      final int connectTimeoutMs;
      final int readTimeoutMs;
      final long downloadTimeoutMs;
      final int maxImageBytes;

      Limits(int connectTimeoutMs, int readTimeoutMs, long downloadTimeoutMs, int maxImageBytes) {
         this.connectTimeoutMs = connectTimeoutMs;
         this.readTimeoutMs = readTimeoutMs;
         this.downloadTimeoutMs = downloadTimeoutMs;
         this.maxImageBytes = maxImageBytes;
      }

      static Limits fromConfig() {
         return new Limits(
               ConfigService.get(CONNECT_TIMEOUT_KEY, Integer.class, DEFAULT_CONNECT_TIMEOUT_MS),
               ConfigService.get(READ_TIMEOUT_KEY, Integer.class, DEFAULT_READ_TIMEOUT_MS),
               ConfigService.get(DOWNLOAD_TIMEOUT_KEY, Long.class, DEFAULT_DOWNLOAD_TIMEOUT_MS),
               ConfigService.get(MAX_IMAGE_BYTES_KEY, Integer.class, DEFAULT_MAX_IMAGE_BYTES));
      }
   }

   public ZBOtaService() {
      this(ZBOtaService::currentNetworkManager, newDownloadExecutor(), newWatchdogExecutor(), Limits::fromConfig);
   }

   ZBOtaService(Supplier<ZigBeeNetworkManager> networkManager, Executor downloads,
         ScheduledExecutorService watchdog, Supplier<Limits> limits) {
      this.networkManager = networkManager;
      this.downloads = downloads;
      this.watchdog = watchdog;
      this.limits = limits;
   }

   // Updates are rare, so neither thread is kept once it has nothing to do
   static ExecutorService newDownloadExecutor() {
      ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, IDLE_THREAD_SECS, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(), daemon("zigbee-ota-download"));
      executor.allowCoreThreadTimeOut(true);
      return executor;
   }

   static ScheduledExecutorService newWatchdogExecutor() {
      ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, daemon("zigbee-ota-watchdog"));
      // A download that ends in time takes its watchdog task with it, so the
      // thread isn't kept waiting for it
      executor.setRemoveOnCancelPolicy(true);
      executor.setKeepAliveTime(IDLE_THREAD_SECS, TimeUnit.SECONDS);
      executor.allowCoreThreadTimeOut(true);
      return executor;
   }

   private static ThreadFactory daemon(String name) {
      return r -> {
         Thread thread = new Thread(r, name);
         thread.setDaemon(true);
         return thread;
      };
   }

   public void setProgressCallback(OtaProgressCallback callback) {
      this.progressCallback = callback;
   }

   public void startFirmwareUpdate(long ieeeAddr, String url, String md5) {
      logger.info("Starting OTA firmware update for IEEE={} from {}", String.format("%016X", ieeeAddr), url);

      ZigBeeNetworkManager nwkMgr = networkManager.get();
      if (nwkMgr == null) {
         logger.error("Cannot start OTA: network manager not available");
         reportProgress(ieeeAddr, ZigBeeOtaServerStatus.OTA_UPGRADE_FAILED, 0);
         return;
      }

      // Download firmware file in background
      Object update = new Object();
      pending.put(ieeeAddr, update);
      downloads.execute(() -> update(ieeeAddr, url, update, nwkMgr));
   }

   private void update(long ieeeAddr, String url, Object update, ZigBeeNetworkManager nwkMgr) {
      try {
         if (pending.get(ieeeAddr) != update) {
            logger.info("Dropping OTA firmware update for IEEE={}: cancelled before its download",
                  String.format("%016X", ieeeAddr));
            return;
         }

         byte[] firmwareData = downloadFirmware(url, ieeeAddr);
         if (firmwareData == null) {
            failed(ieeeAddr, update);
            return;
         }

         ZigBeeOtaFile otaFile = new ZigBeeOtaFile(firmwareData);
         logger.info("OTA file loaded: mfr=0x{} type=0x{} version=0x{} size={}",
               String.format("%04X", otaFile.getManufacturerCode()),
               String.format("%04X", otaFile.getImageType()),
               String.format("%08X", otaFile.getFileVersion()),
               otaFile.getImageSize());

         synchronized (attachLock) {
            if (pending.get(ieeeAddr) != update) {
               logger.info("Dropping OTA firmware update for IEEE={}: cancelled during its download",
                     String.format("%016X", ieeeAddr));
               return;
            }
            attachOtaServer(ieeeAddr, otaFile, nwkMgr);
            pending.remove(ieeeAddr, update);
         }
      } catch (Exception ex) {
         logger.error("OTA firmware update failed for IEEE={}: {}",
               String.format("%016X", ieeeAddr), ex.getMessage(), ex);
         failed(ieeeAddr, update);
      }
   }

   // Reports the failure, unless the update was cancelled or replaced meanwhile
   private void failed(long ieeeAddr, Object update) {
      if (pending.remove(ieeeAddr, update)) {
         reportProgress(ieeeAddr, ZigBeeOtaServerStatus.OTA_UPGRADE_FAILED, 0);
      }
   }

   public void cancelFirmwareUpdate(long ieeeAddr) {
      boolean wasPending;
      ZclOtaUpgradeServer server;
      synchronized (attachLock) {
         wasPending = pending.remove(ieeeAddr) != null;
         server = activeServers.remove(ieeeAddr);
      }
      if (wasPending) {
         logger.info("Cancelling OTA firmware download for IEEE={}", String.format("%016X", ieeeAddr));
      }
      if (server != null) {
         logger.info("Cancelling OTA firmware update for IEEE={}", String.format("%016X", ieeeAddr));
         server.cancelUpgrade();
      }
   }

   public void reset() {
      List<ZclOtaUpgradeServer> servers;
      synchronized (attachLock) {
         pending.clear();
         servers = new ArrayList<>(activeServers.values());
         activeServers.clear();
      }
      servers.forEach(ZclOtaUpgradeServer::cancelUpgrade);
      logger.info("Cleared all active OTA servers and pending downloads");
   }

   private void attachOtaServer(long ieeeAddr, ZigBeeOtaFile otaFile, ZigBeeNetworkManager nwkMgr) {
      IeeeAddress addr = new IeeeAddress(String.format("%016X", ieeeAddr));
      ZigBeeNode zsNode = nwkMgr.getNode(addr);
      if (zsNode == null) {
         logger.error("Cannot start OTA: zsmartsystems node not found for IEEE={}", String.format("%016X", ieeeAddr));
         reportProgress(ieeeAddr, ZigBeeOtaServerStatus.OTA_UPGRADE_FAILED, 0);
         return;
      }

      // Find or create an endpoint with the OTA cluster
      ZigBeeEndpoint endpoint = findOtaEndpoint(zsNode);
      if (endpoint == null) {
         // Create endpoint 1 with OTA output cluster if no endpoint exists
         endpoint = zsNode.getEndpoint(1);
         if (endpoint == null) {
            endpoint = new ZigBeeEndpoint(zsNode, 1);
            endpoint.setProfileId(0x0104); // HA
            zsNode.addEndpoint(endpoint);
         }
         // Register OTA as an output cluster (server-side, device is client)
         ZclCluster otaCluster = new ZclOtaUpgradeCluster(endpoint);
         endpoint.addOutputCluster(otaCluster);
         logger.debug("Registered OTA output cluster on endpoint {} for IEEE={}",
               endpoint.getEndpointId(), String.format("%016X", ieeeAddr));
      }

      // Create and attach the OTA server application
      ZclOtaUpgradeServer otaServer = new ZclOtaUpgradeServer();
      endpoint.addApplication(otaServer);

      otaServer.addListener(new ZigBeeOtaStatusCallback() {
         @Override
         public void otaStatusUpdate(ZigBeeOtaServerStatus status, int percent) {
            logger.info("OTA status for IEEE={}: {} ({}%)",
                  String.format("%016X", ieeeAddr), status, percent);
            reportProgress(ieeeAddr, status, percent);

            if (status == ZigBeeOtaServerStatus.OTA_TRANSFER_COMPLETE) {
               otaServer.completeUpgrade();
            }

            if (isTerminalStatus(status)) {
               activeServers.remove(ieeeAddr);
            }
         }
      });

      otaServer.setAutoUpgrade(true);
      otaServer.setDataSize(64);
      otaServer.setFirmware(otaFile);

      activeServers.put(ieeeAddr, otaServer);
      reportProgress(ieeeAddr, ZigBeeOtaServerStatus.OTA_WAITING, 0);
      logger.info("OTA server attached for IEEE={}, waiting for device to query",
            String.format("%016X", ieeeAddr));
   }

   private ZigBeeEndpoint findOtaEndpoint(ZigBeeNode zsNode) {
      for (ZigBeeEndpoint ep : zsNode.getEndpoints()) {
         if (ep.getOutputCluster(OTA_CLUSTER_ID) != null) {
            return ep;
         }
      }
      return null;
   }

   /**
    * Downloads the image into memory, or returns null if that fails. Only
    * http and https are allowed: the timeouts mean nothing to a file: URL,
    * and HttpURLConnection follows no redirect to another protocol. The image
    * can't be larger than maxImageBytes, which is checked against the
    * Content-Length before reading and against the bytes as they arrive.
    * Connecting and each read are limited by their timeouts, and the whole
    * download by its own. The read timeout can't end a server that trickles
    * in its headers or its TLS handshake, since each byte restarts it, so
    * from the deadline on the watchdog disconnects the download every second
    * until it ends, which closes its socket under it. While it looks up the
    * name or connects it has no socket yet, and a disconnect does nothing,
    * hence the repeats. Once the body is coming the deadline is also checked
    * after each read, which keeps a disconnect that only cut the body short
    * from passing for the end of it.
    */
   byte[] downloadFirmware(String url, long ieeeAddr) {
      logger.info("Downloading OTA firmware from {} for IEEE={}", url, String.format("%016X", ieeeAddr));
      HttpURLConnection conn = null;
      try {
         Limits limit = limits.get();
         long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limit.downloadTimeoutMs);
         URL firmwareUrl = new URL(url);
         String scheme = firmwareUrl.getProtocol();
         if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new IOException("only http and https images are allowed, not " + scheme);
         }

         conn = (HttpURLConnection) firmwareUrl.openConnection();
         conn.setConnectTimeout(limit.connectTimeoutMs);
         conn.setReadTimeout(limit.readTimeoutMs);
         HttpURLConnection download = conn;
         ScheduledFuture<?> cutOff = watchdog.scheduleWithFixedDelay(() -> cutOff(download),
               limit.downloadTimeoutMs, 1000, TimeUnit.MILLISECONDS);
         try (InputStream in = conn.getInputStream()) {
            long length = conn.getContentLengthLong();
            if (length > limit.maxImageBytes) {
               throw new IOException("image is " + length + " bytes, more than the " + limit.maxImageBytes + " allowed");
            }

            ByteArrayOutputStream image = new ByteArrayOutputStream(length > 0 ? (int) length : 8192);
            byte[] buffer = new byte[8192];
            while (true) {
               int bytesRead = in.read(buffer);
               if (System.nanoTime() - deadline > 0) {
                  throw new IOException("download took longer than " + limit.downloadTimeoutMs + " ms");
               }
               if (bytesRead < 0) {
                  break;
               }
               if (image.size() + bytesRead > limit.maxImageBytes) {
                  throw new IOException("image is more than the " + limit.maxImageBytes + " bytes allowed");
               }
               image.write(buffer, 0, bytesRead);
            }

            // HttpURLConnection ends a body that stops short without an error
            if (length >= 0 && image.size() != length) {
               throw new IOException("image ended after " + image.size() + " of its " + length + " bytes");
            }

            byte[] data = image.toByteArray();
            logger.info("Downloaded {} bytes of OTA firmware for IEEE={}",
                  data.length, String.format("%016X", ieeeAddr));
            return data;
         } finally {
            cutOff.cancel(false);
         }
      } catch (Exception ex) {
         logger.error("Failed to download OTA firmware from {}: {}", url, ex.getMessage(), ex);
         return null;
      } finally {
         if (conn != null) {
            conn.disconnect();
         }
      }
   }

   /**
    * Disconnects a download past its deadline, for the watchdog. A tick that
    * threw would end the repeats, and one can: disconnect reads the
    * connection's state unlocked, while the download may be changing it, as
    * when it follows a redirect, which drops its socket for a new one.
    */
   static void cutOff(HttpURLConnection download) {
      try {
         download.disconnect();
      } catch (RuntimeException ex) {
         logger.debug("Could not disconnect an OTA firmware download past its deadline", ex);
      }
   }

   private void reportProgress(long ieeeAddr, ZigBeeOtaServerStatus status, int percentComplete) {
      if (progressCallback != null) {
         progressCallback.onProgress(ieeeAddr, status, percentComplete);
      }
   }

   private boolean isTerminalStatus(ZigBeeOtaServerStatus status) {
      return status == ZigBeeOtaServerStatus.OTA_UPGRADE_COMPLETE
            || status == ZigBeeOtaServerStatus.OTA_UPGRADE_FAILED
            || status == ZigBeeOtaServerStatus.OTA_CANCELLED;
   }

   private static ZigBeeNetworkManager currentNetworkManager() {
      com.iris.agent.zigbee.ember.ZigbeeDriver driver = ZBServices.INSTANCE.getDriver();
      return driver != null ? driver.getNetworkManager() : null;
   }
}
