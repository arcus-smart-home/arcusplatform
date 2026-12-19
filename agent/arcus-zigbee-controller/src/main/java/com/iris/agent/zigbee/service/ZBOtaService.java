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
import com.zsmartsystems.zigbee.ZigBeeStatus;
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

   // Active OTA servers keyed by IEEE address, each with the endpoint it's
   // attached to. A server taken out of here is taken off its endpoint too:
   // an endpoint holds one OTA server and won't take another while it does.
   private final Map<Long, Attached> activeServers = new ConcurrentHashMap<>();

   // The update each device is waiting on, from its request until its server
   // is attached. Cancelling or resetting takes it away, and a download whose
   // update is no longer the one waiting, because it was cancelled or asked
   // for again, is stopped, or dropped if it hasn't started.
   private final Map<Long, Update> pending = new ConcurrentHashMap<>();
   // Held to ask for, attach, detach and cancel an update, so a cancel finds
   // it either still pending or attached, and a server is on its endpoint
   // while it's in activeServers
   private final Object attachLock = new Object();

   // Callback for reporting progress to the platform
   private OtaProgressCallback progressCallback;

   public interface OtaProgressCallback {
      void onProgress(long ieeeAddr, ZigBeeOtaServerStatus status, int percentComplete);
   }

   /**
    * An OTA server attached to a device's endpoint, and the listener that
    * reports its progress.
    */
   private final class Attached implements ZigBeeOtaStatusCallback {
      final long ieeeAddr;
      final ZclOtaUpgradeServer server;
      final ZigBeeEndpoint endpoint;

      // Set, holding attachLock, when its update is replaced, cancelled or
      // reset, or it fails to set up. The OTA library hands each status to
      // a thread pool, so one already queued can still arrive after that,
      // even once the listener is removed. From then on it reports nothing
      // and isn't told to complete, so the device's next update isn't
      // reported failed or complete by a server that's gone.
      // A server whose update ended isn't retired. With auto upgrade on,
      // the library and this listener each complete the upgrade, and each
      // completion reports its own outcome, which is all still passed on.
      private boolean retired;
      // Set with retired when a cancel or reset cancelled its transfer,
      // whose cancellation is still reported, as before
      private boolean reportsCancel;

      Attached(long ieeeAddr, ZclOtaUpgradeServer server, ZigBeeEndpoint endpoint) {
         this.ieeeAddr = ieeeAddr;
         this.server = server;
         this.endpoint = endpoint;
      }

      // attachLock is held throughout, so a server can't be retired between
      // the check and its report
      @Override
      public void otaStatusUpdate(ZigBeeOtaServerStatus status, int percent) {
         synchronized (attachLock) {
            if (retired && !(reportsCancel && status == ZigBeeOtaServerStatus.OTA_CANCELLED)) {
               logger.debug("Ignoring OTA status {} for IEEE={} from a server no longer attached",
                     status, String.format("%016X", ieeeAddr));
               return;
            }

            logger.info("OTA status for IEEE={}: {} ({}%)",
                  String.format("%016X", ieeeAddr), status, percent);
            reportProgress(ieeeAddr, status, percent);

            if (status == ZigBeeOtaServerStatus.OTA_TRANSFER_COMPLETE) {
               server.completeUpgrade();
            }

            if (isTerminalStatus(status)) {
               ended(this);
            }
         }
      }
   }

   /**
    * One requested update, from its request until its server is attached.
    * Cancelling, replacing or resetting it stops it. From then on the
    * watchdog disconnects its download every second until the download
    * ends, as it does one past its deadline, since a disconnect does nothing
    * before the download has a socket. So the download thread is free for
    * the next update within a second or so, not at the deadline.
    */
   private static final class Update {
      private HttpURLConnection download;
      private ScheduledFuture<?> cutOff;
      private boolean stopped;

      // Gives the update its download, or returns false if it's stopped
      synchronized boolean downloading(HttpURLConnection conn) {
         if (stopped) {
            return false;
         }
         download = conn;
         return true;
      }

      // Its download has ended, so there's nothing left to cut off
      synchronized void downloaded() {
         download = null;
         if (cutOff != null) {
            cutOff.cancel(false);
         }
      }

      synchronized boolean isStopped() {
         return stopped;
      }

      synchronized void stop(ScheduledExecutorService watchdog) {
         stopped = true;
         if (download != null && cutOff == null) {
            HttpURLConnection conn = download;
            cutOff = watchdog.scheduleWithFixedDelay(() -> cutOff(conn), 0, 1000, TimeUnit.MILLISECONDS);
         }
      }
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

      // Asking again replaces the device's update: an earlier request's
      // download is stopped, or dropped if it hasn't started, and a server
      // attached for one is cancelled and taken off its endpoint now, so the
      // device isn't offered the old image while the new one downloads. That
      // holds even if the new one can't start.
      Update update = new Update();
      Update earlier;
      Attached replaced;
      synchronized (attachLock) {
         earlier = pending.put(ieeeAddr, update);
         replaced = activeServers.remove(ieeeAddr);
         if (replaced != null) {
            // Nothing more is reported for it, cancelled included: the
            // device's update is now the new one, as when a download is
            // replaced, whose failure isn't reported either
            retire(replaced, false);
         }
      }
      if (earlier != null) {
         earlier.stop(watchdog);
      }
      if (replaced != null) {
         logger.info("Replaced the OTA server attached for IEEE={} with the new update",
               String.format("%016X", ieeeAddr));
      }

      ZigBeeNetworkManager nwkMgr = networkManager.get();
      if (nwkMgr == null) {
         logger.error("Cannot start OTA: network manager not available");
         failed(ieeeAddr, update);
         return;
      }
      downloads.execute(() -> update(ieeeAddr, url, update, nwkMgr));
   }

   private void update(long ieeeAddr, String url, Update update, ZigBeeNetworkManager nwkMgr) {
      try {
         if (pending.get(ieeeAddr) != update) {
            logger.info("Dropping OTA firmware update for IEEE={}: cancelled before its download",
                  String.format("%016X", ieeeAddr));
            return;
         }

         byte[] firmwareData = downloadFirmware(url, ieeeAddr, update);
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
            if (attachOtaServer(ieeeAddr, otaFile, nwkMgr)) {
               pending.remove(ieeeAddr, update);
            } else {
               failed(ieeeAddr, update);
            }
         }
      } catch (Exception ex) {
         logger.error("OTA firmware update failed for IEEE={}: {}",
               String.format("%016X", ieeeAddr), ex.getMessage(), ex);
         failed(ieeeAddr, update);
      }
   }

   // Reports the failure, unless the update was cancelled or replaced meanwhile
   private void failed(long ieeeAddr, Update update) {
      if (pending.remove(ieeeAddr, update)) {
         reportProgress(ieeeAddr, ZigBeeOtaServerStatus.OTA_UPGRADE_FAILED, 0);
      }
   }

   public void cancelFirmwareUpdate(long ieeeAddr) {
      Update update;
      Attached attached;
      synchronized (attachLock) {
         update = pending.remove(ieeeAddr);
         attached = activeServers.remove(ieeeAddr);
         if (attached != null) {
            retire(attached, true);
         }
      }
      if (update != null) {
         logger.info("Cancelling OTA firmware download for IEEE={}", String.format("%016X", ieeeAddr));
         update.stop(watchdog);
      }
      if (attached != null) {
         logger.info("Cancelling OTA firmware update for IEEE={}", String.format("%016X", ieeeAddr));
      }
   }

   public void reset() {
      List<Update> updates;
      synchronized (attachLock) {
         updates = new ArrayList<>(pending.values());
         pending.clear();
         activeServers.values().forEach(attached -> retire(attached, true));
         activeServers.clear();
      }
      updates.forEach(update -> update.stop(watchdog));
      logger.info("Cleared all active OTA servers and pending downloads");
   }

   /**
    * Attaches a server offering the image to the device, or returns false if
    * it can't. Called holding attachLock.
    */
   private boolean attachOtaServer(long ieeeAddr, ZigBeeOtaFile otaFile, ZigBeeNetworkManager nwkMgr) {
      IeeeAddress addr = new IeeeAddress(String.format("%016X", ieeeAddr));
      ZigBeeNode zsNode = nwkMgr.getNode(addr);
      if (zsNode == null) {
         logger.error("Cannot start OTA: zsmartsystems node not found for IEEE={}", String.format("%016X", ieeeAddr));
         return false;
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

      // Create and attach the OTA server application. While the endpoint
      // holds another OTA server it refuses this one with INVALID_STATE and
      // never starts it, and a server that isn't started can't be used.
      ZclOtaUpgradeServer otaServer = new ZclOtaUpgradeServer();
      ZigBeeStatus added = endpoint.addApplication(otaServer);
      if (added != ZigBeeStatus.SUCCESS) {
         logger.error("Cannot start OTA for IEEE={}: endpoint {} refused its OTA server with {}",
               String.format("%016X", ieeeAddr), endpoint.getEndpointId(), added);
         return false;
      }
      Attached attached = new Attached(ieeeAddr, otaServer, endpoint);
      activeServers.put(ieeeAddr, attached);

      try {
         otaServer.addListener(attached);
         otaServer.setAutoUpgrade(true);
         otaServer.setDataSize(64);
         otaServer.setFirmware(otaFile);
      } catch (RuntimeException ex) {
         // Left on the endpoint, it would refuse the device's next update.
         // The update is reported failed, so nothing it queued is passed on.
         activeServers.remove(ieeeAddr, attached);
         attached.retired = true;
         detach(attached);
         throw ex;
      }

      reportProgress(ieeeAddr, ZigBeeOtaServerStatus.OTA_WAITING, 0);
      logger.info("OTA server attached for IEEE={}, waiting for device to query",
            String.format("%016X", ieeeAddr));
      return true;
   }

   // A server whose update ended leaves its endpoint, so the device's next
   // update can attach there
   private void ended(Attached attached) {
      synchronized (attachLock) {
         activeServers.remove(attached.ieeeAddr, attached);
         detach(attached);
      }
   }

   /**
    * Stops a server taken out of activeServers and takes it off its
    * endpoint. One still serving the device is cancelled; the OTA library
    * then reports a transfer under way as cancelled, which is passed on only
    * if reportCancel is set. One whose update ended has nothing to cancel.
    * Called holding attachLock.
    */
   private void retire(Attached attached, boolean reportCancel) {
      attached.retired = true;
      if (!isTerminalStatus(attached.server.getServerStatus())) {
         attached.reportsCancel = reportCancel;
         attached.server.cancelUpgrade();
      }
      detach(attached);
   }

   /**
    * Takes a server off its endpoint, unless it's off already. That shuts it
    * down: it stops answering the device and its timer thread ends. Called
    * holding attachLock.
    */
   private void detach(Attached attached) {
      if (attached.endpoint.getApplication(OTA_CLUSTER_ID) == attached.server) {
         attached.endpoint.removeApplication(OTA_CLUSTER_ID);
      }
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
    * With a Content-Length the image is read straight into an array of that
    * size; without one, into a buffer that grows.
    * Connecting and each read are limited by their timeouts, and the whole
    * download by its own. The read timeout can't end a server that trickles
    * in its headers or its TLS handshake, since each byte restarts it, so
    * from the deadline on the watchdog disconnects the download every second
    * until it ends, which closes its socket under it. While it looks up the
    * name or connects it has no socket yet, and a disconnect does nothing,
    * hence the repeats. Once the body is coming the deadline is also checked
    * after each read, which keeps a disconnect that only cut the body short
    * from passing for the end of it. Stopping the download's update ends it
    * the same way, see Update.
    */
   byte[] downloadFirmware(String url, long ieeeAddr) {
      return downloadFirmware(url, ieeeAddr, new Update());
   }

   private byte[] downloadFirmware(String url, long ieeeAddr, Update update) {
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
         if (!update.downloading(conn)) {
            throw new IOException("its update was cancelled or replaced");
         }
         HttpURLConnection download = conn;
         ScheduledFuture<?> cutOff = watchdog.scheduleWithFixedDelay(() -> cutOff(download),
               limit.downloadTimeoutMs, 1000, TimeUnit.MILLISECONDS);
         try (InputStream in = conn.getInputStream()) {
            long length = conn.getContentLengthLong();
            if (length > limit.maxImageBytes) {
               throw new IOException("image is " + length + " bytes, more than the " + limit.maxImageBytes + " allowed");
            }

            byte[] data = length >= 0
                  ? readImage(in, (int) length, deadline, limit, update)
                  : readImageOfUnknownLength(in, deadline, limit, update);
            logger.info("Downloaded {} bytes of OTA firmware for IEEE={}",
                  data.length, String.format("%016X", ieeeAddr));
            return data;
         } finally {
            cutOff.cancel(false);
         }
      } catch (Exception ex) {
         if (update.isStopped()) {
            logger.info("Stopped downloading OTA firmware from {} for IEEE={}: its update was cancelled or replaced",
                  url, String.format("%016X", ieeeAddr));
         } else {
            logger.error("Failed to download OTA firmware from {}: {}", url, ex.getMessage(), ex);
         }
         return null;
      } finally {
         update.downloaded();
         if (conn != null) {
            conn.disconnect();
         }
      }
   }

   /**
    * Reads an image whose Content-Length is known, and within the limit,
    * straight into an array of that size, so it's held once, not copied out
    * of a buffer. The body has to end there. A response that is chunked as
    * well is read by its chunks, which can go on past the Content-Length,
    * and stopping at it would offer the device the start of a longer image.
    */
   private static byte[] readImage(InputStream in, int length, long deadline, Limits limit, Update update)
         throws IOException {
      byte[] image = new byte[length];
      int count = 0;
      while (count < length) {
         int bytesRead = in.read(image, count, length - count);
         checkStillDownloading(deadline, limit, update);
         // HttpURLConnection ends a body that stops short without an error
         if (bytesRead < 0) {
            throw new IOException("image ended after " + count + " of its " + length + " bytes");
         }
         count += bytesRead;
      }
      int more = in.read();
      checkStillDownloading(deadline, limit, update);
      if (more >= 0) {
         throw new IOException("image is longer than its Content-Length of " + length + " bytes");
      }
      return image;
   }

   /**
    * Reads an image without a Content-Length into a buffer that grows as it
    * arrives, up to the limit.
    */
   private static byte[] readImageOfUnknownLength(InputStream in, long deadline, Limits limit, Update update)
         throws IOException {
      ByteArrayOutputStream image = new ByteArrayOutputStream(8192);
      byte[] buffer = new byte[8192];
      while (true) {
         int bytesRead = in.read(buffer);
         checkStillDownloading(deadline, limit, update);
         if (bytesRead < 0) {
            return image.toByteArray();
         }
         if (image.size() + bytesRead > limit.maxImageBytes) {
            throw new IOException("image is more than the " + limit.maxImageBytes + " bytes allowed");
         }
         image.write(buffer, 0, bytesRead);
      }
   }

   // Ends a download whose update was stopped, or that ran past its deadline
   private static void checkStillDownloading(long deadline, Limits limit, Update update) throws IOException {
      if (update.isStopped()) {
         throw new IOException("its update was cancelled or replaced");
      }
      if (System.nanoTime() - deadline > 0) {
         throw new IOException("download took longer than " + limit.downloadTimeoutMs + " ms");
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
