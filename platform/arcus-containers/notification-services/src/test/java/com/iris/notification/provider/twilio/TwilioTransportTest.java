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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.hc.core5.http.ConnectionRequestTimeoutException;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.NoHttpResponseException;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.sun.net.httpserver.HttpServer;
import com.twilio.exception.ApiException;
import com.twilio.http.HttpClient;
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
         assertEquals(String.valueOf(e.getCause()), TwilioCallOutcome.AMBIGUOUS, TwilioCallOutcome.of(e, attempt.wasConnected(), attempt.getStatus()));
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

   /**
    * A server on the loopback interface that hands each accepted connection to a handler on a thread of its
    * own, and counts the connections.
    */
   private static class RawServer implements AutoCloseable {
      final ServerSocket socket;
      final AtomicInteger connections = new AtomicInteger();
      private final ExecutorService executor = Executors.newCachedThreadPool();

      RawServer(SocketHandler handler) throws IOException {
         socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
         executor.execute(() -> {
            while(!socket.isClosed()) {
               try {
                  Socket accepted = socket.accept();
                  connections.incrementAndGet();
                  executor.execute(() -> {
                     try {
                        handler.handle(accepted);
                     }
                     catch(Exception e) {
                        // the client went away
                     }
                  });
               }
               catch(IOException e) {
                  return;
               }
            }
         });
      }

      int port() {
         return socket.getLocalPort();
      }

      HttpHost asProxy() {
         return new HttpHost("http", InetAddress.getLoopbackAddress(), port());
      }

      @Override
      public void close() throws IOException {
         socket.close();
         executor.shutdownNow();
      }
   }

   private interface SocketHandler {
      void handle(Socket socket) throws Exception;
   }

   // reads one request's head and body, or returns false at the end of the stream
   private static boolean readRequest(InputStream in) throws IOException {
      StringBuilder head = new StringBuilder();
      int b;
      while((b = in.read()) != -1) {
         head.append((char) b);
         if(head.length() >= 4 && head.substring(head.length() - 4).equals("\r\n\r\n")) {
            Matcher length = Pattern.compile("(?i)content-length:\\s*(\\d+)").matcher(head);
            if(length.find()) {
               in.readNBytes(Integer.parseInt(length.group(1)));
            }
            return true;
         }
      }
      return false;
   }

   private static void sleepQuietly(long ms) {
      try {
         Thread.sleep(ms);
      }
      catch(InterruptedException e) {
         Thread.currentThread().interrupt();
      }
   }

   private static Request createCall(String url) {
      return new Request(HttpMethod.POST, url);
   }

   private static ApiException failure(SingleAttemptHttpClient attempt, Request request) {
      try {
         Response response = attempt.reliableRequest(request);
         fail("expected the request to fail, got HTTP " + response.getStatusCode());
         return null;
      }
      catch(ApiException e) {
         return e;
      }
   }

   private static TwilioCallOutcome outcomeOf(SingleAttemptHttpClient attempt, Request request) {
      ApiException e = failure(attempt, request);
      return TwilioCallOutcome.of(e, attempt.wasConnected(), attempt.getStatus());
   }

   // reads one request's head and returns its first line
   private static String readRequestLine(InputStream in) throws IOException {
      StringBuilder head = new StringBuilder();
      int b;
      while((b = in.read()) != -1) {
         head.append((char) b);
         if(head.length() >= 4 && head.substring(head.length() - 4).equals("\r\n\r\n")) {
            break;
         }
      }
      return head.toString().split("\r\n", 2)[0];
   }

   private static boolean causedBy(Throwable error, Class<? extends Throwable> type) {
      for(Throwable cause = error; cause != null; cause = cause.getCause()) {
         if(type.isInstance(cause)) {
            return true;
         }
      }
      return false;
   }

   // Production reaches Twilio through a CONNECT proxy, so the TLS handshake runs in the tunnel and a
   // handshake that times out is a plain SocketTimeoutException. Nothing was sent.
   @Test
   public void aTlsHandshakeTimeoutBehindAProxyWasNotPlaced() throws Exception {
      List<String> tunnels = new CopyOnWriteArrayList<>();
      try(RawServer proxy = new RawServer(socket -> {
         tunnels.add(readRequestLine(socket.getInputStream()));
         socket.getOutputStream().write("HTTP/1.1 200 Connection established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
         socket.getOutputStream().flush();
         sleepQuietly(3000); // and never answer the ClientHello
         socket.close();
      })) {
         SingleAttemptHttpClient attempt = new SingleAttemptHttpClient(TwilioSender.newTransport(TwilioHttpConfig.DEFAULT_CONNECT_TIMEOUT_MS, 300, 20, proxy.asProxy()));

         ApiException e = failure(attempt, createCall("https://api.twilio.invalid/2010-04-01/Accounts/ACtest/Calls.json"));

         assertEquals(List.of("CONNECT api.twilio.invalid:443 HTTP/1.1"), tunnels);
         // the same exception as a read timeout after sending; only the marker tells them apart
         assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof SocketTimeoutException);
         assertFalse(attempt.wasConnected());
         assertEquals(TwilioCallOutcome.NOT_PLACED, TwilioCallOutcome.of(e, attempt.wasConnected(), attempt.getStatus()));
      }
   }

   @Test
   public void aProxyThatDoesNotAnswerTheConnectWasNotPlaced() throws Exception {
      List<String> tunnels = new CopyOnWriteArrayList<>();
      try(RawServer proxy = new RawServer(socket -> {
         tunnels.add(readRequestLine(socket.getInputStream()));
         sleepQuietly(3000);
         socket.close();
      })) {
         SingleAttemptHttpClient attempt = new SingleAttemptHttpClient(TwilioSender.newTransport(TwilioHttpConfig.DEFAULT_CONNECT_TIMEOUT_MS, 300, 20, proxy.asProxy()));

         ApiException e = failure(attempt, createCall("https://api.twilio.invalid/2010-04-01/Accounts/ACtest/Calls.json"));

         assertEquals(List.of("CONNECT api.twilio.invalid:443 HTTP/1.1"), tunnels);
         assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof SocketTimeoutException);
         assertEquals(TwilioCallOutcome.NOT_PLACED, TwilioCallOutcome.of(e, attempt.wasConnected(), attempt.getStatus()));
      }
   }

   // A proxy that will not open the tunnel answers the CONNECT itself, and Apache HttpClient hands that answer
   // back as the response. The status is the proxy's, and nothing reached Twilio.
   @Test
   public void aProxyThatRefusesTheTunnelWasNotPlaced() throws Exception {
      for(int status : new int[] { 502, 504, 500, 403 }) {
         List<String> tunnels = new CopyOnWriteArrayList<>();
         try(RawServer proxy = new RawServer(socket -> {
            tunnels.add(readRequestLine(socket.getInputStream()));
            socket.getOutputStream().write(("HTTP/1.1 " + status + " Refused\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            socket.close();
         })) {
            SingleAttemptHttpClient attempt = new SingleAttemptHttpClient(TwilioSender.newTransport(TwilioHttpConfig.DEFAULT_CONNECT_TIMEOUT_MS, TwilioHttpConfig.DEFAULT_READ_TIMEOUT_MS, 20, proxy.asProxy()));

            Response response = attempt.reliableRequest(createCall("https://api.twilio.invalid/2010-04-01/Accounts/ACtest/Calls.json"));

            assertEquals(List.of("CONNECT api.twilio.invalid:443 HTTP/1.1"), tunnels);
            assertEquals(status, response.getStatusCode());
            assertFalse(attempt.wasConnected());
            // what CallCreator throws for an error page without a Twilio body
            assertEquals("HTTP " + status, TwilioCallOutcome.NOT_PLACED,
                  TwilioCallOutcome.of(new ApiException("Server Error, no content"), attempt.wasConnected(), attempt.getStatus()));
         }
      }
   }

   // every connection is busy with another call, so this one never gets one
   @Test
   public void noFreeConnectionWasNotPlaced() throws Exception {
      HttpClient transport = TwilioSender.newTransport(200, TwilioHttpConfig.DEFAULT_READ_TIMEOUT_MS, 1, null);
      ExecutorService busy = Executors.newSingleThreadExecutor();
      try {
         busy.submit(() -> new SingleAttemptHttpClient(transport).reliableRequest(createCall(server.getAddress().getPort(), "/slow")));
         while(slowRequests.get() == 0) {
            Thread.sleep(10);
         }
         SingleAttemptHttpClient attempt = new SingleAttemptHttpClient(transport);
         try {
            attempt.reliableRequest(createCall(server.getAddress().getPort()));
            fail("expected to time out waiting for a connection");
         }
         catch(ApiException e) {
            assertTrue(String.valueOf(e.getCause()), causedBy(e, ConnectionRequestTimeoutException.class));
            assertEquals(TwilioCallOutcome.NOT_PLACED, TwilioCallOutcome.of(e, attempt.wasConnected(), attempt.getStatus()));
         }
         assertEquals("the second call never reached the server", 0, requests.get());
      }
      finally {
         busy.shutdownNow();
      }
   }

   // the request reached the server, which closed the connection without answering
   @Test
   public void noAnswerAfterSendingIsAmbiguous() throws Exception {
      try(RawServer twilio = new RawServer(socket -> {
         readRequest(socket.getInputStream());
         socket.close();
      })) {
         SingleAttemptHttpClient attempt = new SingleAttemptHttpClient(TwilioSender.newTransport(TwilioHttpConfig.DEFAULT_CONNECT_TIMEOUT_MS, TwilioHttpConfig.DEFAULT_READ_TIMEOUT_MS));
         Request request = createCall("http://" + InetAddress.getLoopbackAddress().getHostAddress() + ":" + twilio.port() + "/2010-04-01/Accounts/ACtest/Calls.json");
         try {
            attempt.reliableRequest(request);
            fail("expected no answer");
         }
         catch(ApiException e) {
            assertTrue(String.valueOf(e.getCause()), causedBy(e, NoHttpResponseException.class));
            assertEquals(TwilioCallOutcome.AMBIGUOUS, TwilioCallOutcome.of(e, attempt.wasConnected(), attempt.getStatus()));
         }
      }
   }

   @Test
   public void aResetAfterSendingIsAmbiguous() throws Exception {
      try(RawServer twilio = new RawServer(socket -> {
         readRequest(socket.getInputStream());
         socket.setSoLinger(true, 0); // close with a RST
         socket.close();
      })) {
         SingleAttemptHttpClient attempt = new SingleAttemptHttpClient(TwilioSender.newTransport(TwilioHttpConfig.DEFAULT_CONNECT_TIMEOUT_MS, TwilioHttpConfig.DEFAULT_READ_TIMEOUT_MS));

         assertEquals(TwilioCallOutcome.AMBIGUOUS, outcomeOf(attempt, createCall("http://" + InetAddress.getLoopbackAddress().getHostAddress() + ":" + twilio.port() + "/2010-04-01/Accounts/ACtest/Calls.json")));
         assertTrue(attempt.wasConnected());
      }
   }

   // a pooled connection that went stale while idle fails only once the request is on it, too late to know
   @Test
   public void connectionsAreNotReused() throws Exception {
      byte[] created = "{\"sid\": \"CA00000000000000000000000000000001\"}".getBytes(StandardCharsets.UTF_8);
      try(RawServer twilio = new RawServer(socket -> {
         // answers as many requests as the client sends on the connection, offering to keep it open
         while(readRequest(socket.getInputStream())) {
            OutputStream out = socket.getOutputStream();
            out.write(("HTTP/1.1 201 Created\r\nContent-Type: application/json\r\nConnection: keep-alive\r\nKeep-Alive: timeout=60\r\nContent-Length: " + created.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(created);
            out.flush();
         }
         socket.close();
      })) {
         HttpClient transport = TwilioSender.newTransport(TwilioHttpConfig.DEFAULT_CONNECT_TIMEOUT_MS, TwilioHttpConfig.DEFAULT_READ_TIMEOUT_MS);
         String url = "http://" + InetAddress.getLoopbackAddress().getHostAddress() + ":" + twilio.port() + "/2010-04-01/Accounts/ACtest/Calls.json";

         assertEquals(201, new SingleAttemptHttpClient(transport).reliableRequest(createCall(url)).getStatusCode());
         assertEquals(201, new SingleAttemptHttpClient(transport).reliableRequest(createCall(url)).getStatusCode());

         assertEquals(2, twilio.connections.get());
      }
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
         assertEquals(String.valueOf(e.getCause()), TwilioCallOutcome.NOT_PLACED, TwilioCallOutcome.of(e, attempt.wasConnected(), attempt.getStatus()));
      }
   }
}
