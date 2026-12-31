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

import static org.easymock.EasyMock.anyObject;
import static org.easymock.EasyMock.createMock;
import static org.easymock.EasyMock.createNiceMock;
import static org.easymock.EasyMock.expect;
import static org.easymock.EasyMock.getCurrentArguments;
import static org.easymock.EasyMock.replay;
import static org.easymock.EasyMock.verify;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.iris.agent.zigbee.util.ZBScheduler;
import com.zsmartsystems.zigbee.IeeeAddress;
import com.zsmartsystems.zigbee.ZigBeeCommand;
import com.zsmartsystems.zigbee.ZigBeeEndpoint;
import com.zsmartsystems.zigbee.ZigBeeNetworkManager;
import com.zsmartsystems.zigbee.ZigBeeNode;
import com.zsmartsystems.zigbee.app.otaserver.ZclOtaUpgradeServer;
import com.zsmartsystems.zigbee.app.otaserver.ZigBeeOtaServerStatus;
import com.zsmartsystems.zigbee.internal.NotificationService;
import com.zsmartsystems.zigbee.transaction.ZigBeeTransactionMatcher;
import com.zsmartsystems.zigbee.zcl.ZclCommand;
import com.zsmartsystems.zigbee.zcl.ZclStatus;
import com.zsmartsystems.zigbee.zcl.clusters.ZclOtaUpgradeCluster;
import com.zsmartsystems.zigbee.zcl.clusters.general.ReadAttributesCommand;
import com.zsmartsystems.zigbee.zcl.clusters.otaupgrade.QueryNextImageCommand;
import com.zsmartsystems.zigbee.zcl.clusters.otaupgrade.UpgradeEndCommand;

public class ZBOtaServiceTest {
   private static final long IEEE = 0x00124B0001020304L;
   private static final byte[] IMAGE = "not really a ZigBee OTA image".getBytes(StandardCharsets.US_ASCII);
   private static final int MAX_BYTES = 1024;
   private static final long FIVE_MINUTES_MS = TimeUnit.MINUTES.toMillis(5);
   private static final int OTA_CLUSTER = 0x0019;

   @Rule
   public TemporaryFolder tmp = new TemporaryFolder();

   private final ExecutorService downloads = ZBOtaService.newDownloadExecutor();
   private final ScheduledExecutorService watchdog = ZBOtaService.newWatchdogExecutor();
   // Downloads waiting to run, for the tests that run them by hand
   private final List<Runnable> queued = new ArrayList<>();
   private final List<ZigBeeOtaServerStatus> progress = new CopyOnWriteArrayList<>();
   // Runs the OTA library's status callbacks, for the tests with a network
   private final HeldNotifications notifications = new HeldNotifications();
   private final Logger otaLogger = (Logger) LoggerFactory.getLogger(ZBOtaService.class);
   private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
   private TestServer server;

   @After
   public void stop() throws Exception {
      if (server != null) {
         server.close();
      }
      downloads.shutdownNow();
      watchdog.shutdownNow();
      notifications.shutdown(1000);
      otaLogger.detachAppender(logged);
   }

   @Test(timeout = 30000)
   public void aDownloadFromAServerThatNeverAnswersTimesOut() throws Exception {
      server = new TestServer(null);
      ZBOtaService ota = service(250, FIVE_MINUTES_MS);

      long start = System.nanoTime();
      byte[] image = ota.downloadFirmware(server.url(), IEEE);

      assertNull(image);
      assertTrue(elapsedMs(start) < 10000);
   }

   @Test(timeout = 30000)
   public void aDownloadThatKeepsTricklingInIsCutOffAtTheDeadline() throws Exception {
      server = new TestServer(out -> {
         out.write(ascii("HTTP/1.0 200 OK\r\n\r\n"));
         trickle(out, 0);
      });
      ZBOtaService ota = service(5000, 500);

      long start = System.nanoTime();
      byte[] image = ota.downloadFirmware(server.url(), IEEE);

      assertNull(image);
      assertTrue(elapsedMs(start) < 10000);
   }

   @Test(timeout = 30000)
   public void aServerThatKeepsTricklingInItsHeadersIsCutOffAtTheDeadline() throws Exception {
      // Each byte restarts the read timeout, and the headers never end
      server = new TestServer(out -> {
         out.write(ascii("HTTP/1.0 200 OK\r\nX-Stall: "));
         trickle(out, 'x');
      });
      ZBOtaService ota = service((int) FIVE_MINUTES_MS, 500);

      long start = System.nanoTime();
      byte[] image = ota.downloadFirmware(server.url(), IEEE);

      assertNull(image);
      assertTrue(elapsedMs(start) < 10000);
   }

   @Test(timeout = 30000)
   public void aDisconnectThatThrowsDoesNotEndTheWatchdogsRepeats() throws Exception {
      // As when disconnect races the download following a redirect
      CountDownLatch tries = new CountDownLatch(3);
      HttpURLConnection racing = new HttpURLConnection(new URL("http://127.0.0.1/firmware.ota")) {
         @Override
         public void disconnect() {
            tries.countDown();
            throw new NullPointerException("the download dropped its socket meanwhile");
         }

         @Override
         public boolean usingProxy() {
            return false;
         }

         @Override
         public void connect() {
         }
      };

      ScheduledFuture<?> cutOff = watchdog.scheduleWithFixedDelay(() -> ZBOtaService.cutOff(racing),
            0, 10, TimeUnit.MILLISECONDS);
      try {
         assertTrue(tries.await(5, TimeUnit.SECONDS));
      } finally {
         cutOff.cancel(false);
      }
   }

   @Test(timeout = 30000)
   public void aDownloadThatFinishesReturnsTheImage() throws Exception {
      server = new TestServer(out -> sendImage(out, IMAGE, IMAGE.length));
      ZBOtaService ota = service(5000, FIVE_MINUTES_MS);

      byte[] image = ota.downloadFirmware(server.url(), IEEE);

      assertArrayEquals(IMAGE, image);
   }

   @Test(timeout = 30000)
   public void anImageOfTheLargestSizeAllowedIsAccepted() throws Exception {
      byte[] largest = new byte[MAX_BYTES];
      server = new TestServer(out -> sendImage(out, largest, largest.length));
      ZBOtaService ota = service(5000, FIVE_MINUTES_MS);

      byte[] image = ota.downloadFirmware(server.url(), IEEE);

      assertArrayEquals(largest, image);
   }

   @Test(timeout = 30000)
   public void anImageWithoutALengthIsReadToItsEnd() throws Exception {
      server = new TestServer(out -> {
         out.write(ascii("HTTP/1.0 200 OK\r\n\r\n"));
         out.write(IMAGE);
         out.flush();
      });
      ZBOtaService ota = service(5000, FIVE_MINUTES_MS);

      byte[] image = ota.downloadFirmware(server.url(), IEEE);

      assertArrayEquals(IMAGE, image);
   }

   @Test(timeout = 30000)
   public void anImageArrivingInPiecesIsReadWhole() throws Exception {
      byte[] largest = new byte[MAX_BYTES];
      Arrays.fill(largest, (byte) 0x5A);
      server = new TestServer(out -> {
         out.write(ascii("HTTP/1.0 200 OK\r\nContent-Length: " + largest.length + "\r\n\r\n"));
         for (int offset = 0; offset < largest.length; offset += 100) {
            out.write(largest, offset, Math.min(100, largest.length - offset));
            out.flush();
            Thread.sleep(5);
         }
      });
      ZBOtaService ota = service(5000, FIVE_MINUTES_MS);

      byte[] image = ota.downloadFirmware(server.url(), IEEE);

      assertArrayEquals(largest, image);
   }

   @Test(timeout = 30000)
   public void anImageWhoseLengthIsOverTheLimitIsRefusedBeforeItsBody() throws Exception {
      // Says it's one byte too many, then sends nothing: reading the body
      // would wait out the read timeout
      server = new TestServer(out -> {
         out.write(ascii("HTTP/1.0 200 OK\r\nContent-Length: " + (MAX_BYTES + 1) + "\r\n\r\n"));
         out.flush();
         Thread.sleep(Long.MAX_VALUE);
      });
      ZBOtaService ota = service((int) FIVE_MINUTES_MS, FIVE_MINUTES_MS);

      long start = System.nanoTime();
      byte[] image = ota.downloadFirmware(server.url(), IEEE);

      assertNull(image);
      assertTrue(elapsedMs(start) < 10000);
   }

   @Test(timeout = 30000)
   public void anImageThatKeepsComingPastTheLimitIsCutOff() throws Exception {
      // No Content-Length, and no end
      server = new TestServer(out -> {
         out.write(ascii("HTTP/1.0 200 OK\r\n\r\n"));
         byte[] chunk = new byte[512];
         while (true) {
            out.write(chunk);
            out.flush();
         }
      });
      ZBOtaService ota = service(5000, FIVE_MINUTES_MS);

      long start = System.nanoTime();
      byte[] image = ota.downloadFirmware(server.url(), IEEE);

      assertNull(image);
      assertTrue(elapsedMs(start) < 10000);
   }

   @Test(timeout = 30000)
   public void anImageThatEndsShortOfItsLengthIsRefused() throws Exception {
      server = new TestServer(out -> sendImage(out, IMAGE, IMAGE.length + 10));
      ZBOtaService ota = service(5000, FIVE_MINUTES_MS);

      assertNull(ota.downloadFirmware(server.url(), IEEE));
   }

   @Test(timeout = 30000)
   public void aChunkedImageLongerThanItsLengthIsRefused() throws Exception {
      // Chunked wins over the Content-Length, so the body is 20 bytes, not 10
      server = new TestServer(out -> {
         out.write(ascii("HTTP/1.1 200 OK\r\nContent-Length: 10\r\nTransfer-Encoding: chunked\r\n"
               + "Connection: close\r\n\r\n"
               + "14\r\n01234567890123456789\r\n0\r\n\r\n"));
         out.flush();
      });
      ZBOtaService ota = service(5000, FIVE_MINUTES_MS);

      assertNull(ota.downloadFirmware(server.url(), IEEE));
   }

   @Test(timeout = 30000)
   public void aChunkedImageOfItsLengthIsAccepted() throws Exception {
      server = new TestServer(out -> {
         out.write(ascii("HTTP/1.1 200 OK\r\nContent-Length: " + IMAGE.length + "\r\nTransfer-Encoding: chunked\r\n"
               + "Connection: close\r\n\r\n"
               + Integer.toHexString(IMAGE.length) + "\r\n"));
         out.write(IMAGE);
         out.write(ascii("\r\n0\r\n\r\n"));
         out.flush();
      });
      ZBOtaService ota = service(5000, FIVE_MINUTES_MS);

      assertArrayEquals(IMAGE, ota.downloadFirmware(server.url(), IEEE));
   }

   @Test(timeout = 30000)
   public void anImageWhoseServerKeepsTheConnectionOpenIsReturnedAtOnce() throws Exception {
      // Looking for the end of the body mustn't wait for more
      server = new TestServer(out -> {
         out.write(ascii("HTTP/1.1 200 OK\r\nContent-Length: " + IMAGE.length + "\r\n\r\n"));
         out.write(IMAGE);
         out.flush();
         Thread.sleep(Long.MAX_VALUE);
      });
      ZBOtaService ota = service((int) FIVE_MINUTES_MS, FIVE_MINUTES_MS);

      long start = System.nanoTime();
      byte[] image = ota.downloadFirmware(server.url(), IEEE);

      assertArrayEquals(IMAGE, image);
      assertTrue(elapsedMs(start) < 10000);
   }

   @Test(timeout = 30000)
   public void anImageFromAFileUrlIsRefused() throws Exception {
      File file = tmp.newFile("firmware.ota");
      Files.write(file.toPath(), IMAGE);
      ZBOtaService ota = service(5000, FIVE_MINUTES_MS);

      assertNull(ota.downloadFirmware(file.toURI().toString(), IEEE));
   }

   @Test(timeout = 30000)
   public void hungDownloadsDoNotHoldUpTheZigBeeScheduler() throws Exception {
      server = new TestServer(null);
      ZBOtaService ota = service((int) FIVE_MINUTES_MS, FIVE_MINUTES_MS);
      List<ZigBeeOtaServerStatus> failures = new CopyOnWriteArrayList<>();
      ota.setProgressCallback((ieeeAddr, status, percent) -> failures.add(status));

      // More than the scheduler has threads
      for (int i = 0; i < 6; i++) {
         ota.startFirmwareUpdate(IEEE + i, server.url(), null);
      }
      CountDownLatch pairingTimeout = new CountDownLatch(1);
      ZBScheduler.INSTANCE.startProcess(pairingTimeout::countDown, 0);

      assertTrue(pairingTimeout.await(5, TimeUnit.SECONDS));
      assertTrue(failures.isEmpty());
   }

   @Test(timeout = 30000)
   public void anUpdateCancelledWhileItsDownloadIsQueuedIsNotDownloaded() throws Exception {
      server = new TestServer(out -> sendImage(out, otaImage(), otaImage().length));
      // Attaching a server would use it
      ZigBeeNetworkManager nwkMgr = untouchedNetworkManager();
      ZBOtaService ota = queuedService(nwkMgr);

      ota.startFirmwareUpdate(IEEE, server.url(), null);
      ota.cancelFirmwareUpdate(IEEE);
      runQueued();

      assertEquals(0, server.requests());
      assertTrue(progress.isEmpty());
      verify(nwkMgr);
   }

   @Test(timeout = 30000)
   public void anUpdateCancelledDuringItsDownloadIsNotAttached() throws Exception {
      ZigBeeNetworkManager nwkMgr = untouchedNetworkManager();
      ZBOtaService ota = queuedService(nwkMgr);
      // Cancelled once the request is in, before the image comes back
      server = new TestServer(out -> {
         ota.cancelFirmwareUpdate(IEEE);
         sendImage(out, otaImage(), otaImage().length);
      });

      ota.startFirmwareUpdate(IEEE, server.url(), null);
      runQueued();

      assertEquals(1, server.requests());
      assertTrue(progress.isEmpty());
      verify(nwkMgr);
   }

   @Test(timeout = 30000)
   public void aResetDropsQueuedDownloads() throws Exception {
      server = new TestServer(out -> sendImage(out, otaImage(), otaImage().length));
      ZigBeeNetworkManager nwkMgr = untouchedNetworkManager();
      ZBOtaService ota = queuedService(nwkMgr);

      ota.startFirmwareUpdate(IEEE, server.url(), null);
      ota.startFirmwareUpdate(IEEE + 1, server.url(), null);
      ota.reset();
      runQueued();

      assertEquals(0, server.requests());
      assertTrue(progress.isEmpty());
      verify(nwkMgr);
   }

   @Test(timeout = 30000)
   public void anUpdateAskedForAgainWhileQueuedIsDownloadedOnce() throws Exception {
      server = new TestServer(out -> sendImage(out, otaImage(), otaImage().length));
      ZigBeeNetworkManager nwkMgr = createMock(ZigBeeNetworkManager.class);
      // The device has left, so attaching fails
      expect(nwkMgr.getNode(anyObject(IeeeAddress.class))).andReturn(null).once();
      replay(nwkMgr);
      ZBOtaService ota = queuedService(nwkMgr);

      ota.startFirmwareUpdate(IEEE, server.url(), null);
      ota.startFirmwareUpdate(IEEE, server.url(), null);
      runQueued();

      assertEquals(1, server.requests());
      assertEquals(Arrays.asList(ZigBeeOtaServerStatus.OTA_UPGRADE_FAILED), progress);
      verify(nwkMgr);
   }

   @Test(timeout = 30000)
   public void aSecondUpdateForADeviceIsAttachedAfterTheFirstEnded() throws Exception {
      server = new TestServer(out -> sendImage(out, otaImage(), otaImage().length));
      Network network = new Network();
      ZigBeeEndpoint device = network.join(IEEE);
      ZBOtaService ota = queuedService(network.manager);

      ota.startFirmwareUpdate(IEEE, server.url(), null);
      runQueued();
      ZclOtaUpgradeServer first = serverOn(device);
      assertNotNull(first);
      // The device takes the image, then says it's no good, which fails the update
      queryNextImage(device);
      waitFor(() -> first.getServerStatus() == ZigBeeOtaServerStatus.OTA_TRANSFER_IN_PROGRESS);
      rejectImage(device);
      waitFor(() -> serverOn(device) == null);
      assertTrue(progress.contains(ZigBeeOtaServerStatus.OTA_UPGRADE_FAILED));

      progress.clear();
      ota.startFirmwareUpdate(IEEE, server.url(), null);
      runQueued();

      ZclOtaUpgradeServer second = serverOn(device);
      assertNotNull(second);
      assertNotSame(first, second);
      assertFalse(progress.contains(ZigBeeOtaServerStatus.OTA_UPGRADE_FAILED));
      assertTrue(progress.contains(ZigBeeOtaServerStatus.OTA_WAITING));
      // It was started, so it answers the device
      queryNextImage(device);
      waitFor(() -> second.getServerStatus() == ZigBeeOtaServerStatus.OTA_TRANSFER_IN_PROGRESS);
   }

   @Test(timeout = 30000)
   public void aSecondUpdateForADeviceIsAttachedAfterTheFirstWasCancelled() throws Exception {
      server = new TestServer(out -> sendImage(out, otaImage(), otaImage().length));
      Network network = new Network();
      ZigBeeEndpoint device = network.join(IEEE);
      ZBOtaService ota = queuedService(network.manager);

      ota.startFirmwareUpdate(IEEE, server.url(), null);
      runQueued();
      ZclOtaUpgradeServer first = serverOn(device);
      queryNextImage(device);
      waitFor(() -> first.getServerStatus() == ZigBeeOtaServerStatus.OTA_TRANSFER_IN_PROGRESS);
      ota.cancelFirmwareUpdate(IEEE);
      assertNull(serverOn(device));
      waitFor(() -> progress.contains(ZigBeeOtaServerStatus.OTA_CANCELLED));

      progress.clear();
      ota.startFirmwareUpdate(IEEE, server.url(), null);
      runQueued();

      ZclOtaUpgradeServer second = serverOn(device);
      assertNotNull(second);
      assertNotSame(first, second);
      assertFalse(progress.contains(ZigBeeOtaServerStatus.OTA_UPGRADE_FAILED));
      assertTrue(progress.contains(ZigBeeOtaServerStatus.OTA_WAITING));
   }

   @Test(timeout = 30000)
   public void anUpdateAskedForAgainReplacesTheServerAlreadyAttached() throws Exception {
      server = new TestServer(out -> sendImage(out, otaImage(), otaImage().length));
      Network network = new Network();
      ZigBeeEndpoint device = network.join(IEEE);
      ZBOtaService ota = queuedService(network.manager);
      ota.startFirmwareUpdate(IEEE, server.url(), null);
      runQueued();
      ZclOtaUpgradeServer first = serverOn(device);
      queryNextImage(device);
      waitFor(() -> first.getServerStatus() == ZigBeeOtaServerStatus.OTA_TRANSFER_IN_PROGRESS);

      progress.clear();

      // The old server is cancelled when the new update is asked for, not
      // when its image arrives
      ota.startFirmwareUpdate(IEEE, server.url(), null);
      assertNull(serverOn(device));
      assertEquals(ZigBeeOtaServerStatus.OTA_CANCELLED, first.getServerStatus());

      runQueued();
      assertNotNull(serverOn(device));
      assertNotSame(first, serverOn(device));
      // Once from the library and once from the service, and nothing from
      // the old server, whose update was replaced, not failed
      waitFor(() -> progress.size() >= 2);
      Thread.sleep(100);
      assertEquals(Arrays.asList(ZigBeeOtaServerStatus.OTA_WAITING, ZigBeeOtaServerStatus.OTA_WAITING), progress);
   }

   @Test(timeout = 30000)
   public void aFailureQueuedByAServerThatIsReplacedIsNotReported() throws Exception {
      server = new TestServer(out -> sendImage(out, otaImage(), otaImage().length));
      Network network = new Network();
      ZigBeeEndpoint device = network.join(IEEE);
      ZBOtaService ota = queuedService(network.manager);
      ota.startFirmwareUpdate(IEEE, server.url(), null);
      runQueued();
      ZclOtaUpgradeServer first = serverOn(device);
      queryNextImage(device);
      waitFor(() -> first.getServerStatus() == ZigBeeOtaServerStatus.OTA_TRANSFER_IN_PROGRESS);

      // The device rejects the image, and the library's report of the
      // failure is still queued when the new update is asked for
      notifications.hold();
      rejectImage(device);
      waitFor(() -> first.getServerStatus() == ZigBeeOtaServerStatus.OTA_UPGRADE_FAILED);
      progress.clear();
      ota.startFirmwareUpdate(IEEE, server.url(), null);
      assertTrue(notifications.release() > 0);

      // Not FAILED for the new update, whose download hasn't even run
      assertTrue(progress.isEmpty());
      assertEquals(1, queued.size());
      runQueued();
      assertNotNull(serverOn(device));
      assertNotSame(first, serverOn(device));
      assertFalse(progress.contains(ZigBeeOtaServerStatus.OTA_UPGRADE_FAILED));
   }

   @Test(timeout = 30000)
   public void aTransferCompleteQueuedByAServerThatIsReplacedIsNotReportedOrCompleted() throws Exception {
      server = new TestServer(out -> sendImage(out, otaImage(), otaImage().length));
      Network network = new Network();
      ZigBeeEndpoint device = network.join(IEEE);
      ZBOtaService ota = queuedService(network.manager);
      ota.startFirmwareUpdate(IEEE, server.url(), null);
      runQueued();
      ZclOtaUpgradeServer first = serverOn(device);
      queryNextImage(device);
      waitFor(() -> first.getServerStatus() == ZigBeeOtaServerStatus.OTA_TRANSFER_IN_PROGRESS);

      // The device takes the whole image, and the library's report of that
      // is still queued when the new update is asked for. With auto upgrade
      // set, the library completes the upgrade itself, which starts by
      // asking the device for its upgrade status; the device doesn't answer,
      // so the library fails it
      notifications.hold();
      acceptImage(device);
      waitFor(() -> network.upgradeStatusReads() == 1
            && first.getServerStatus() == ZigBeeOtaServerStatus.OTA_UPGRADE_FAILED);
      progress.clear();
      ota.startFirmwareUpdate(IEEE, server.url(), null);
      assertTrue(notifications.release() > 0);

      // Not COMPLETE for the new update, and the old server isn't told to
      // complete a second time
      Thread.sleep(200);
      assertTrue(progress.isEmpty());
      assertEquals(1, network.upgradeStatusReads());
      assertEquals(1, queued.size());
   }

   @Test(timeout = 30000)
   public void anUpdateAskedForAgainWithoutANetworkStillReplacesTheServerAttached() throws Exception {
      server = new TestServer(out -> sendImage(out, otaImage(), otaImage().length));
      Network network = new Network();
      ZigBeeEndpoint device = network.join(IEEE);
      AtomicReference<ZigBeeNetworkManager> nwkMgr = new AtomicReference<>(network.manager);
      ZBOtaService ota = queuedService(nwkMgr::get);
      ota.startFirmwareUpdate(IEEE, server.url(), null);
      runQueued();
      ZclOtaUpgradeServer first = serverOn(device);
      queryNextImage(device);
      waitFor(() -> first.getServerStatus() == ZigBeeOtaServerStatus.OTA_TRANSFER_IN_PROGRESS);
      progress.clear();

      // The ZigBee driver is gone, so the new update fails at once
      nwkMgr.set(null);
      ota.startFirmwareUpdate(IEEE, server.url(), null);

      assertNull(serverOn(device));
      assertEquals(ZigBeeOtaServerStatus.OTA_CANCELLED, first.getServerStatus());
      assertTrue(queued.isEmpty());
      // Only the new update's failure, as for any replaced server
      Thread.sleep(100);
      assertEquals(Arrays.asList(ZigBeeOtaServerStatus.OTA_UPGRADE_FAILED), progress);
   }

   @Test(timeout = 30000)
   public void anUpdateAskedForAgainWithoutANetworkStillDropsTheDownloadQueued() throws Exception {
      server = new TestServer(out -> sendImage(out, otaImage(), otaImage().length));
      AtomicReference<ZigBeeNetworkManager> nwkMgr = new AtomicReference<>(untouchedNetworkManager());
      ZBOtaService ota = queuedService(nwkMgr::get);
      ota.startFirmwareUpdate(IEEE, server.url(), null);

      nwkMgr.set(null);
      ota.startFirmwareUpdate(IEEE, server.url(), null);
      runQueued();

      assertEquals(0, server.requests());
      assertEquals(Arrays.asList(ZigBeeOtaServerStatus.OTA_UPGRADE_FAILED), progress);
   }

   @Test(timeout = 30000)
   public void anUpdateWhoseServerTheEndpointRefusesIsReportedFailed() throws Exception {
      server = new TestServer(out -> sendImage(out, otaImage(), otaImage().length));
      Network network = new Network();
      ZigBeeEndpoint device = network.join(IEEE);
      // An OTA server this service didn't attach
      ZclOtaUpgradeServer other = new ZclOtaUpgradeServer();
      device.addApplication(other);
      ZBOtaService ota = queuedService(network.manager);
      logged.start();
      otaLogger.addAppender(logged);

      ota.startFirmwareUpdate(IEEE, server.url(), null);
      runQueued();

      assertEquals(Arrays.asList(ZigBeeOtaServerStatus.OTA_UPGRADE_FAILED), progress);
      assertSame(other, serverOn(device));
      assertTrue(logged.list.stream().anyMatch(event -> event.getLevel() == Level.ERROR
            && event.getFormattedMessage().contains("refused its OTA server with INVALID_STATE")));
      // Not the server's failure to start
      assertTrue(logged.list.stream().allMatch(event -> event.getThrowableProxy() == null));
   }

   @Test(timeout = 30000)
   public void cancellingARunningDownloadFreesTheNextDevicesUpdate() throws Exception {
      CountDownLatch stalled = new CountDownLatch(1);
      try (TestServer stalling = stallingServer(stalled)) {
         server = new TestServer(out -> sendImage(out, otaImage(), otaImage().length));
         Network network = new Network();
         ZigBeeEndpoint next = network.join(IEEE + 1);
         ZBOtaService ota = service(network.manager, downloads, (int) FIVE_MINUTES_MS, FIVE_MINUTES_MS);

         ota.startFirmwareUpdate(IEEE, stalling.url(), null);
         assertTrue(stalled.await(5, TimeUnit.SECONDS));
         ota.startFirmwareUpdate(IEEE + 1, server.url(), null);
         ota.cancelFirmwareUpdate(IEEE);

         waitFor(() -> serverOn(next) != null);
         assertFalse(progress.contains(ZigBeeOtaServerStatus.OTA_UPGRADE_FAILED));
      }
   }

   @Test(timeout = 30000)
   public void anUpdateAskedForAgainDuringItsDownloadStopsIt() throws Exception {
      CountDownLatch stalled = new CountDownLatch(1);
      try (TestServer stalling = stallingServer(stalled)) {
         server = new TestServer(out -> sendImage(out, otaImage(), otaImage().length));
         Network network = new Network();
         ZigBeeEndpoint device = network.join(IEEE);
         ZBOtaService ota = service(network.manager, downloads, (int) FIVE_MINUTES_MS, FIVE_MINUTES_MS);

         ota.startFirmwareUpdate(IEEE, stalling.url(), null);
         assertTrue(stalled.await(5, TimeUnit.SECONDS));
         ota.startFirmwareUpdate(IEEE, server.url(), null);

         waitFor(() -> serverOn(device) != null);
         assertFalse(progress.contains(ZigBeeOtaServerStatus.OTA_UPGRADE_FAILED));
         assertEquals(1, stalling.requests());
      }
   }

   @Test(timeout = 30000)
   public void aResetStopsARunningDownload() throws Exception {
      CountDownLatch stalled = new CountDownLatch(1);
      try (TestServer stalling = stallingServer(stalled)) {
         server = new TestServer(out -> sendImage(out, otaImage(), otaImage().length));
         Network network = new Network();
         ZigBeeEndpoint device = network.join(IEEE + 1);
         ZBOtaService ota = service(network.manager, downloads, (int) FIVE_MINUTES_MS, FIVE_MINUTES_MS);

         ota.startFirmwareUpdate(IEEE, stalling.url(), null);
         assertTrue(stalled.await(5, TimeUnit.SECONDS));
         ota.reset();
         ota.startFirmwareUpdate(IEEE + 1, server.url(), null);

         waitFor(() -> serverOn(device) != null);
         assertFalse(progress.contains(ZigBeeOtaServerStatus.OTA_UPGRADE_FAILED));
      }
   }

   private ZBOtaService service(int readTimeoutMs, long downloadTimeoutMs) {
      ZigBeeNetworkManager nwkMgr = createMock(ZigBeeNetworkManager.class);
      return new ZBOtaService(() -> nwkMgr, downloads, watchdog,
            () -> new ZBOtaService.Limits(5000, readTimeoutMs, downloadTimeoutMs, MAX_BYTES));
   }

   // Its downloads wait in queued until runQueued
   private ZBOtaService queuedService(ZigBeeNetworkManager nwkMgr) {
      return queuedService(() -> nwkMgr);
   }

   private ZBOtaService queuedService(Supplier<ZigBeeNetworkManager> nwkMgr) {
      Executor byHand = queued::add;
      return service(nwkMgr, byHand, 5000, FIVE_MINUTES_MS);
   }

   // Reports its progress to progress
   private ZBOtaService service(ZigBeeNetworkManager nwkMgr, Executor executor, int readTimeoutMs,
         long downloadTimeoutMs) {
      return service(() -> nwkMgr, executor, readTimeoutMs, downloadTimeoutMs);
   }

   private ZBOtaService service(Supplier<ZigBeeNetworkManager> nwkMgr, Executor executor, int readTimeoutMs,
         long downloadTimeoutMs) {
      ZBOtaService ota = new ZBOtaService(nwkMgr, executor, watchdog,
            () -> new ZBOtaService.Limits(5000, readTimeoutMs, downloadTimeoutMs, MAX_BYTES));
      ota.setProgressCallback((ieeeAddr, status, percent) -> progress.add(status));
      return ota;
   }

   // Trickles in its headers, which only a disconnect ends, once it has
   // counted down requested
   private static TestServer stallingServer(CountDownLatch requested) throws IOException {
      return new TestServer(out -> {
         requested.countDown();
         out.write(ascii("HTTP/1.0 200 OK\r\nX-Stall: "));
         trickle(out, 'x');
      });
   }

   private void runQueued() {
      while (!queued.isEmpty()) {
         queued.remove(0).run();
      }
   }

   // Fails the test if anything is asked of it
   private static ZigBeeNetworkManager untouchedNetworkManager() {
      ZigBeeNetworkManager nwkMgr = createMock(ZigBeeNetworkManager.class);
      replay(nwkMgr);
      return nwkMgr;
   }

   private static void waitFor(BooleanSupplier condition) throws InterruptedException {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (!condition.getAsBoolean()) {
         assertTrue("timed out waiting", System.nanoTime() - deadline < 0);
         Thread.sleep(10);
      }
   }

   // The OTA server attached to the device's endpoint, or null
   private static ZclOtaUpgradeServer serverOn(ZigBeeEndpoint device) {
      return (ZclOtaUpgradeServer) device.getApplication(OTA_CLUSTER);
   }

   // The device asks for an image newer than its own, and is offered the one
   // its server has
   private static void queryNextImage(ZigBeeEndpoint device) {
      sendFrom(device, new QueryNextImageCommand(0, 0x1234, 1, 1, null));
   }

   // The device ends the transfer saying the image is no good
   private static void rejectImage(ZigBeeEndpoint device) {
      sendFrom(device, new UpgradeEndCommand(ZclStatus.INVALID_IMAGE, 0x1234, 1, 2));
   }

   // The device ends the transfer saying it has the whole image
   private static void acceptImage(ZigBeeEndpoint device) {
      sendFrom(device, new UpgradeEndCommand(ZclStatus.SUCCESS, 0x1234, 1, 2));
   }

   private static void sendFrom(ZigBeeEndpoint device, ZclCommand command) {
      command.setSourceAddress(device.getEndpointAddress());
      command.setTransactionId(1);
      device.commandReceived(command);
   }

   /**
    * ZigBee devices on the OTA library's own classes, with a network that
    * drops what's sent on it.
    */
   private final class Network {
      final ZigBeeNetworkManager manager = createNiceMock(ZigBeeNetworkManager.class);
      private final Map<IeeeAddress, ZigBeeNode> nodes = new ConcurrentHashMap<>();
      private final List<ZigBeeCommand> sent = new CopyOnWriteArrayList<>();
      private int nextNetworkAddress = 0x1000;

      Network() {
         expect(manager.getNotificationService()).andReturn(notifications).anyTimes();
         expect(manager.getNode(anyObject(IeeeAddress.class)))
               .andAnswer(() -> nodes.get((IeeeAddress) getCurrentArguments()[0])).anyTimes();
         // No answer comes back
         expect(manager.sendTransaction(anyObject(ZigBeeCommand.class), anyObject(ZigBeeTransactionMatcher.class)))
               .andAnswer(() -> {
                  sent.add((ZigBeeCommand) getCurrentArguments()[0]);
                  return null;
               }).anyTimes();
         replay(manager);
      }

      // How often a device was asked for its OTA upgrade status, which is
      // how the OTA server starts completing an upgrade
      long upgradeStatusReads() {
         return sent.stream()
               .filter(command -> command instanceof ReadAttributesCommand
                     && Integer.valueOf(OTA_CLUSTER).equals(command.getClusterId())
                     && ((ReadAttributesCommand) command).getIdentifiers()
                           .contains(ZclOtaUpgradeCluster.ATTR_IMAGEUPGRADESTATUS))
               .count();
      }

      // Adds a device with the OTA cluster on endpoint 1, and returns that endpoint
      ZigBeeEndpoint join(long ieeeAddr) {
         IeeeAddress address = new IeeeAddress(String.format("%016X", ieeeAddr));
         ZigBeeNode node = new ZigBeeNode(manager, address, nextNetworkAddress++);
         ZigBeeEndpoint endpoint = new ZigBeeEndpoint(node, 1);
         endpoint.addOutputCluster(new ZclOtaUpgradeCluster(endpoint));
         node.addEndpoint(endpoint);
         nodes.put(address, node);
         return endpoint;
      }
   }

   // The smallest valid OTA file: a header with no optional fields and no tags
   private static byte[] otaImage() {
      ByteBuffer image = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN);
      image.putInt(0x0BEEF11E);       // file identifier
      image.putShort((short) 0x0100); // header version
      image.putShort((short) 56);     // header length
      image.putShort((short) 0);      // header field control
      image.putShort((short) 0x1234); // manufacturer code
      image.putShort((short) 0x0001); // image type
      image.putInt(2);                // file version
      image.putShort((short) 2);      // ZigBee stack version: PRO
      image.put(new byte[32]);        // header string
      image.putInt(56);               // total image size
      return image.array();
   }

   private static long elapsedMs(long startNs) {
      return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
   }

   private static byte[] ascii(String text) {
      return text.getBytes(StandardCharsets.US_ASCII);
   }

   private static void sendImage(OutputStream out, byte[] image, int contentLength) throws IOException {
      out.write(ascii("HTTP/1.0 200 OK\r\nContent-Length: " + contentLength + "\r\n\r\n"));
      out.write(image);
      out.flush();
   }

   // Sends a byte every 50 ms, forever
   private static void trickle(OutputStream out, int b) throws IOException, InterruptedException {
      while (true) {
         out.write(b);
         out.flush();
         Thread.sleep(50);
      }
   }

   /**
    * Can hold the OTA library's status reports to its listeners, as a busy
    * notification thread would, and then run them.
    */
   private static final class HeldNotifications extends NotificationService {
      private final List<Runnable> held = new ArrayList<>();
      private boolean holding;

      synchronized void hold() {
         holding = true;
      }

      // Runs the reports held, on this thread, and returns how many
      int release() {
         List<Runnable> reports;
         synchronized (this) {
            holding = false;
            reports = new ArrayList<>(held);
            held.clear();
         }
         reports.forEach(Runnable::run);
         return reports.size();
      }

      @Override
      public void execute(Runnable task) {
         synchronized (this) {
            if (holding && isStatusReport(task)) {
               held.add(task);
               return;
            }
         }
         super.execute(task);
      }

      // The task the OTA server queues for each listener when its status
      // changes, the one that carries the status
      private static boolean isStatusReport(Runnable task) {
         return task.getClass().getEnclosingClass() == ZclOtaUpgradeServer.class
               && Arrays.stream(task.getClass().getDeclaredFields())
                     .anyMatch(field -> field.getType() == ZigBeeOtaServerStatus.class);
      }
   }

   private interface Responder {
      void respond(OutputStream out) throws Exception;
   }

   private static final class TestServer implements Closeable {
      private final ServerSocket listener;
      private final List<Socket> accepted = new CopyOnWriteArrayList<>();

      // A null responder accepts the connection and never answers
      TestServer(Responder responder) throws IOException {
         listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
         Thread acceptor = new Thread(() -> {
            try {
               while (true) {
                  Socket socket = listener.accept();
                  accepted.add(socket);
                  if (responder != null) {
                     Thread answer = new Thread(() -> answer(socket, responder), "ota-test-answer");
                     answer.setDaemon(true);
                     answer.start();
                  }
               }
            } catch (IOException e) {
               // Closed
            }
         }, "ota-test-accept");
         acceptor.setDaemon(true);
         acceptor.start();
      }

      String url() {
         return "http://127.0.0.1:" + listener.getLocalPort() + "/firmware.ota";
      }

      // Connections made to it
      int requests() {
         return accepted.size();
      }

      private static void answer(Socket socket, Responder responder) {
         try {
            readRequest(socket.getInputStream());
            responder.respond(socket.getOutputStream());
            socket.close();
         } catch (Exception e) {
            // The client gave up
         }
      }

      private static void readRequest(InputStream in) throws IOException {
         int matched = 0;
         byte[] end = { '\r', '\n', '\r', '\n' };
         while (matched < end.length) {
            int b = in.read();
            if (b < 0) {
               throw new IOException("request ended early");
            }
            matched = (b == end[matched]) ? matched + 1 : (b == end[0] ? 1 : 0);
         }
      }

      @Override
      public void close() throws IOException {
         listener.close();
         for (Socket socket : accepted) {
            socket.close();
         }
      }
   }
}
