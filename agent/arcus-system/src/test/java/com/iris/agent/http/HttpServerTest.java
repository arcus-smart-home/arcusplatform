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
package com.iris.agent.http;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import org.junit.BeforeClass;
import org.junit.Test;

import com.iris.agent.http.spy.AbstractSpyHandler;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;

/**
 * Drives the server's real pipeline with raw HTTP bytes, so the codec, the
 * aggregator and the routing are all in play.
 */
public class HttpServerTest {
   private static final String NOT_FOUND_PAGE =
      "<!DOCTYPE html PUBLIC \"-//W3C//DTD HTML 4.0 Frameset//EN\">" +
      "<html><head></head><body>404 - NOT FOUND</body></html>";

   @BeforeClass
   public static void routes() {
      HttpServer.register("/t/exact", req ->
         HttpServerResponse.ok(HttpServerResponse.TEXT_HTML, req.getParameter("p") + "|" + req.getPathInfo()));
      HttpServer.registerPrefix("/t/pre/", req ->
         HttpServerResponse.ok(HttpServerResponse.TEXT_HTML, "prefix[" + req.getPathInfo() + "]"));
      HttpServer.register("/t/pre/exact", req -> HttpServerResponse.ok(HttpServerResponse.TEXT_HTML, "exact"));
      HttpServer.register("/t/close", req -> HttpServerResponse.ok(HttpServerResponse.TEXT_HTML, "bye").closeConnection());
      HttpServer.register("/t/fail", req -> {
         throw new IllegalStateException("boom");
      });
      HttpServer.register("/t/spy", new TestSpyHandler());
   }

   @Test
   public void exactPathGetsDecodedParameters() {
      Response rsp = request("GET /t/exact?p=Hello%20World HTTP/1.1\r\nHost: hub\r\n\r\n");

      assertEquals(200, rsp.status);
      assertEquals("Hello World|null", rsp.body);
      assertEquals("text/html; charset=UTF-8", rsp.header("content-type"));
      assertEquals(String.valueOf("Hello World|null".length()), rsp.header("content-length"));
      assertTrue(rsp.headers.containsKey("date"));
      assertFalse(rsp.headers.containsKey("server"));
   }

   @Test
   public void prefixPassesTheRestOfThePath() {
      assertEquals("prefix[/device.xml]", request("GET /t/pre/device.xml HTTP/1.1\r\n\r\n").body);
      assertEquals("prefix[]", request("GET /t/pre HTTP/1.1\r\n\r\n").body);
      assertEquals("prefix[/]", request("GET /t/pre/ HTTP/1.1\r\n\r\n").body);
   }

   @Test
   public void prefixDoesNotMatchALongerName() {
      Response rsp = request("GET /t/prefix HTTP/1.1\r\n\r\n");

      assertEquals(404, rsp.status);
      assertEquals(NOT_FOUND_PAGE, rsp.body);
   }

   @Test
   public void exactPathWinsOverPrefix() {
      assertEquals("exact", request("GET /t/pre/exact HTTP/1.1\r\n\r\n").body);
   }

   @Test
   public void unknownPathIsTheNotFoundPage() {
      Response rsp = request("GET /nothing/here HTTP/1.1\r\n\r\n");

      assertEquals(404, rsp.status);
      assertEquals(NOT_FOUND_PAGE, rsp.body);
      assertEquals("text/html; charset=UTF-8", rsp.header("content-type"));
   }

   @Test
   public void otherMethodsAre405WithAllow() {
      Response rsp = request("POST /t/exact HTTP/1.1\r\nContent-Length: 3\r\n\r\nabc");

      assertEquals(405, rsp.status);
      assertEquals("GET, HEAD", rsp.header("allow"));
      assertTrue(rsp.body.contains("<body>405</body>"));
   }

   @Test
   public void headSendsTheHeadersWithoutTheBody() {
      Response get = request("GET /t/exact?p=x HTTP/1.1\r\n\r\n");
      Response head = request("HEAD /t/exact?p=x HTTP/1.1\r\n\r\n");

      assertEquals(200, head.status);
      assertEquals("", head.body);
      assertEquals(get.header("content-length"), head.header("content-length"));
   }

   @Test
   public void http11StaysOpen() {
      EmbeddedChannel channel = channel();
      Response rsp = request(channel, "GET /t/exact HTTP/1.1\r\n\r\n");

      assertNull(rsp.header("connection"));
      assertTrue(channel.isOpen());
      // and a second request on the same connection is answered too
      assertEquals(200, request(channel, "GET /t/exact HTTP/1.1\r\n\r\n").status);
   }

   @Test
   public void connectionCloseRequestIsHonoured() {
      EmbeddedChannel channel = channel();
      Response rsp = request(channel, "GET /t/exact HTTP/1.1\r\nConnection: close\r\n\r\n");

      assertEquals("close", rsp.header("connection"));
      assertFalse(channel.isOpen());
   }

   @Test
   public void http10ClosesUnlessAskedToKeepAlive() {
      EmbeddedChannel plain = channel();
      Response rsp = request(plain, "GET /t/exact HTTP/1.0\r\n\r\n");
      assertEquals("HTTP/1.0", rsp.version);
      assertFalse(plain.isOpen());

      EmbeddedChannel kept = channel();
      rsp = request(kept, "GET /t/exact HTTP/1.0\r\nConnection: keep-alive\r\n\r\n");
      assertEquals("keep-alive", rsp.header("connection"));
      assertTrue(kept.isOpen());
   }

   @Test
   public void handlerCanCloseTheConnection() {
      EmbeddedChannel channel = channel();
      Response rsp = request(channel, "GET /t/close HTTP/1.1\r\n\r\n");

      assertEquals("bye", rsp.body);
      assertEquals("close", rsp.header("connection"));
      assertFalse(channel.isOpen());
   }

   @Test
   public void handlerExceptionIs500() {
      Response rsp = request("GET /t/fail HTTP/1.1\r\n\r\n");

      assertEquals(500, rsp.status);
      assertTrue(rsp.body.contains("<body>500</body>"));
   }

   @Test
   public void malformedEscapeIs400() {
      assertEquals(400, request("GET /t/exact?p=%zz HTTP/1.1\r\n\r\n").status);
   }

   @Test
   public void unparseableRequestIs400AndCloses() {
      EmbeddedChannel channel = channel();
      Response rsp = request(channel, "GARBAGE\r\n\r\n");

      assertEquals(400, rsp.status);
      assertFalse(channel.isOpen());
   }

   @Test
   public void overlongRequestLineIs400AndCloses() {
      StringBuilder uri = new StringBuilder("/t/exact?p=");
      while (uri.length() < HttpServer.MAX_INITIAL_LINE + 10) {
         uri.append('a');
      }
      EmbeddedChannel channel = channel();
      Response rsp = request(channel, "GET " + uri + " HTTP/1.1\r\n\r\n");

      assertEquals(400, rsp.status);
      assertFalse(channel.isOpen());
   }

   @Test
   public void bodyOverTheLimitIsRefused() {
      EmbeddedChannel channel = channel();
      Response rsp = request(channel, "GET /t/exact HTTP/1.1\r\nContent-Length: " + (HttpServer.MAX_CONTENT + 1) + "\r\n\r\n");

      assertEquals(413, rsp.status);
   }

   @Test
   public void spyPageIsChosenByTheP() {
      assertEquals("default", request("GET /t/spy HTTP/1.1\r\n\r\n").body);
      assertEquals("load:LOAD", request("GET /t/spy?p=LOAD HTTP/1.1\r\n\r\n").body);
      assertEquals("", request("GET /t/spy?p=missing HTTP/1.1\r\n\r\n").body);
      assertEquals("", request("GET /t/spy?p HTTP/1.1\r\n\r\n").body);
   }

   /////////////////////////////////////////////////////////////////////////////

   private static final class TestSpyHandler extends AbstractSpyHandler {
      TestSpyHandler() {
         addDefaultPage(r -> "default");
         addPage("Load", r -> "load:" + r.getParameter("p"));
      }
   }

   private static EmbeddedChannel channel() {
      EmbeddedChannel channel = new EmbeddedChannel();
      HttpServer.initPipeline(channel.pipeline(), null);
      return channel;
   }

   private static Response request(String raw) {
      return request(channel(), raw);
   }

   private static Response request(EmbeddedChannel channel, String raw) {
      channel.writeInbound(Unpooled.copiedBuffer(raw, StandardCharsets.ISO_8859_1));
      channel.runPendingTasks();

      StringBuilder out = new StringBuilder();
      ByteBuf buf;
      while ((buf = channel.readOutbound()) != null) {
         out.append(buf.toString(StandardCharsets.UTF_8));
         buf.release();
      }
      return new Response(out.toString());
   }

   private static final class Response {
      final String version;
      final int status;
      final Map<String, String> headers = new LinkedHashMap<>();
      final String body;

      Response(String raw) {
         int split = raw.indexOf("\r\n\r\n");
         assertTrue("no complete response in: " + raw, split >= 0);
         String[] lines = raw.substring(0, split).split("\r\n");
         String[] statusLine = lines[0].split(" ", 3);
         version = statusLine[0];
         status = Integer.parseInt(statusLine[1]);
         for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            headers.put(lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT), lines[i].substring(colon + 1).trim());
         }
         body = raw.substring(split + 4);
      }

      String header(String name) {
         return headers.get(name);
      }
   }
}
