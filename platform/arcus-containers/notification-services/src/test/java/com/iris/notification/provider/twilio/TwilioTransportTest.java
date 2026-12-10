/*
 * Copyright 2026 Arcus Project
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
package com.iris.notification.provider.twilio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.sun.net.httpserver.HttpServer;
import com.twilio.exception.ApiException;
import com.twilio.http.HttpMethod;
import com.twilio.http.Request;
import com.twilio.http.Response;

/**
 * Runs the transport TwilioSender uses against a server on the loopback interface.
 */
public class TwilioTransportTest {
   private static final byte[] UNAVAILABLE = "{\"code\": 20503, \"message\": \"Service Unavailable\", \"status\": 503}".getBytes(StandardCharsets.UTF_8);

   private HttpServer server;
   private final AtomicInteger requests = new AtomicInteger();
   private final AtomicInteger slowRequests = new AtomicInteger();

   @Before
   public void startServer() throws Exception {
      server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
      server.setExecutor(Executors.newCachedThreadPool());
      server.createContext("/slow", exchange -> {
         slowRequests.incrementAndGet();
         try {
            Thread.sleep(3000);
         }
         catch(InterruptedException e) {
            Thread.currentThread().interrupt();
         }
         exchange.sendResponseHeaders(201, -1);
         exchange.close();
      });
      server.createContext("/", exchange -> {
         requests.incrementAndGet();
         exchange.getRequestBody().readAllBytes();
         exchange.getResponseHeaders().add("Content-Type", "application/json");
         exchange.sendResponseHeaders(503, UNAVAILABLE.length);
         try(OutputStream body = exchange.getResponseBody()) {
            body.write(UNAVAILABLE);
         }
      });
      server.start();
   }

   @After
   public void stopServer() {
      server.stop(0);
   }

   private static Request createCall(int port) {
      return createCall(port, "/2010-04-01/Accounts/ACtest/Calls.json");
   }

   private static Request createCall(int port, String path) {
      return new Request(HttpMethod.POST, "http://" + InetAddress.getLoopbackAddress().getHostAddress() + ":" + port + path);
   }

   // Twilio got the request but has not answered: it may have placed the call
   @Test
   public void aReadTimeoutGivesUpOnTimeAndIsAmbiguous() {
      SingleAttemptHttpClient attempt = new SingleAttemptHttpClient(TwilioSender.newTransport(TwilioHttpConfig.DEFAULT_CONNECT_TIMEOUT_MS, 300));
      long start = System.nanoTime();
      try {
         attempt.reliableRequest(createCall(server.getAddress().getPort(), "/slow"));
         fail("expected the read to time out");
      }
      catch(ApiException e) {
         long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
         assertTrue("took " + elapsedMs + " ms", elapsedMs < 2000);
         assertEquals(String.valueOf(e.getCause()), TwilioCallOutcome.AMBIGUOUS, TwilioCallOutcome.of(e, attempt.wasSent(), attempt.getStatus()));
      }
      // and it was not sent again
      assertEquals(1, slowRequests.get());
   }

   // Apache HttpClient's default retry strategy would send this POST a second time.
   @Test
   public void unavailableIsSentOnce() {
      SingleAttemptHttpClient attempt = new SingleAttemptHttpClient(TwilioSender.newTransport(TwilioHttpConfig.DEFAULT_CONNECT_TIMEOUT_MS, TwilioHttpConfig.DEFAULT_READ_TIMEOUT_MS));

      Response response = attempt.reliableRequest(createCall(server.getAddress().getPort()));

      assertEquals(503, response.getStatusCode());
      assertEquals(503, attempt.getStatus().intValue());
      assertEquals(1, requests.get());
   }

   @Test
   public void aRefusedConnectionWasNotPlaced() throws Exception {
      int closedPort;
      try(ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
         closedPort = socket.getLocalPort();
      }
      SingleAttemptHttpClient attempt = new SingleAttemptHttpClient(TwilioSender.newTransport(TwilioHttpConfig.DEFAULT_CONNECT_TIMEOUT_MS, TwilioHttpConfig.DEFAULT_READ_TIMEOUT_MS));
      try {
         attempt.reliableRequest(createCall(closedPort));
         fail("expected the connection to be refused");
      }
      catch(ApiException e) {
         assertEquals(String.valueOf(e.getCause()), TwilioCallOutcome.NOT_PLACED, TwilioCallOutcome.of(e, attempt.wasSent(), attempt.getStatus()));
      }
   }
}
