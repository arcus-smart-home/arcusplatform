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

import static org.easymock.EasyMock.createMock;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.iris.agent.zigbee.util.ZBScheduler;
import com.zsmartsystems.zigbee.ZigBeeNetworkManager;
import com.zsmartsystems.zigbee.app.otaserver.ZigBeeOtaServerStatus;

public class ZBOtaServiceTest {
   private static final long IEEE = 0x00124B0001020304L;
   private static final byte[] IMAGE = "not really a ZigBee OTA image".getBytes(StandardCharsets.US_ASCII);
   private static final int MAX_BYTES = 1024;
   private static final long FIVE_MINUTES_MS = TimeUnit.MINUTES.toMillis(5);

   @Rule
   public TemporaryFolder tmp = new TemporaryFolder();

   private final ExecutorService downloads = ZBOtaService.newDownloadExecutor();
   private final ScheduledExecutorService watchdog = ZBOtaService.newWatchdogExecutor();
   private TestServer server;

   @After
   public void stop() throws Exception {
      if (server != null) {
         server.close();
      }
      downloads.shutdownNow();
      watchdog.shutdownNow();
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

   private ZBOtaService service(int readTimeoutMs, long downloadTimeoutMs) {
      ZigBeeNetworkManager nwkMgr = createMock(ZigBeeNetworkManager.class);
      return new ZBOtaService(() -> nwkMgr, downloads, watchdog,
            () -> new ZBOtaService.Limits(5000, readTimeoutMs, downloadTimeoutMs, MAX_BYTES));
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
