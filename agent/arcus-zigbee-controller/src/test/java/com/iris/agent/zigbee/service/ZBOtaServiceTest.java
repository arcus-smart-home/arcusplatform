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
import static org.junit.Assert.assertEquals;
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
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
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

   @Rule
   public TemporaryFolder tmp = new TemporaryFolder();

   private final ExecutorService downloads = ZBOtaService.newDownloadExecutor();
   private TestServer server;

   @After
   public void stop() throws Exception {
      if (server != null) {
         server.close();
      }
      downloads.shutdownNow();
   }

   @Test(timeout = 30000)
   public void aDownloadFromAServerThatNeverAnswersTimesOut() throws Exception {
      server = new TestServer(Response.NOTHING);
      ZBOtaService ota = service(250, TimeUnit.MINUTES.toMillis(5));

      long start = System.nanoTime();
      byte[] image = ota.downloadFirmware(server.url(), IEEE);

      assertNull(image);
      assertTrue(elapsedMs(start) < 10000);
   }

   @Test(timeout = 30000)
   public void aDownloadThatKeepsTricklingInIsCutOffAtTheDeadline() throws Exception {
      server = new TestServer(Response.TRICKLE);
      ZBOtaService ota = service(5000, 500);

      long start = System.nanoTime();
      byte[] image = ota.downloadFirmware(server.url(), IEEE);

      assertNull(image);
      assertTrue(elapsedMs(start) < 10000);
      assertEquals(0, tmp.getRoot().listFiles().length);
   }

   @Test(timeout = 30000)
   public void aDownloadThatFinishesReturnsTheImage() throws Exception {
      server = new TestServer(Response.IMAGE);
      ZBOtaService ota = service(5000, TimeUnit.MINUTES.toMillis(5));

      byte[] image = ota.downloadFirmware(server.url(), IEEE);

      assertArrayEquals(TestServer.IMAGE, image);
      assertEquals(0, tmp.getRoot().listFiles().length);
   }

   @Test(timeout = 30000)
   public void hungDownloadsDoNotHoldUpTheZigBeeScheduler() throws Exception {
      server = new TestServer(Response.NOTHING);
      ZBOtaService ota = service((int) TimeUnit.MINUTES.toMillis(5), TimeUnit.MINUTES.toMillis(5));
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
      return new ZBOtaService(() -> nwkMgr, downloads, tmp.getRoot(),
            () -> 5000, () -> readTimeoutMs, () -> downloadTimeoutMs);
   }

   private static long elapsedMs(long startNs) {
      return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
   }

   private enum Response {
      // Accepts the connection and never answers
      NOTHING,
      // Answers, then sends a byte every 50 ms, forever
      TRICKLE,
      // Answers with IMAGE
      IMAGE
   }

   private static final class TestServer implements Closeable {
      static final byte[] IMAGE = "not really a ZigBee OTA image".getBytes(StandardCharsets.US_ASCII);

      private final ServerSocket listener;
      private final List<Socket> accepted = new CopyOnWriteArrayList<>();

      TestServer(Response response) throws IOException {
         listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
         Thread acceptor = new Thread(() -> {
            try {
               while (true) {
                  Socket socket = listener.accept();
                  accepted.add(socket);
                  if (response != Response.NOTHING) {
                     Thread answer = new Thread(() -> answer(socket, response), "ota-test-answer");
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

      private static void answer(Socket socket, Response response) {
         try {
            readRequest(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            if (response == Response.IMAGE) {
               out.write(("HTTP/1.0 200 OK\r\nContent-Length: " + IMAGE.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
               out.write(IMAGE);
               out.flush();
               socket.close();
            } else {
               out.write("HTTP/1.0 200 OK\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
               while (true) {
                  out.write(0);
                  out.flush();
                  Thread.sleep(50);
               }
            }
         } catch (IOException | InterruptedException e) {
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
