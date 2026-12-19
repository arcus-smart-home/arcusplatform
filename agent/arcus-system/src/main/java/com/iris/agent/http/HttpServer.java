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

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.eclipse.jdt.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.iris.agent.hal.IrisHal;
import com.iris.agent.http.spy.SpyApiHandler;
import com.iris.agent.http.spy.SpyHandler;
import com.iris.agent.spy.SpyService;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.DateFormatter;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.concurrent.DefaultEventExecutorGroup;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.EventExecutorGroup;

/**
 * The hub's local HTTP server on port 8080: the OS version page at "/", the
 * UPnP device description under "/upnp", and the spy pages when
 * IRIS_HUB_SPY_ACTIVE is set. It answers GET and HEAD only.
 */
public final class HttpServer {
   private static final Logger log = LoggerFactory.getLogger(HttpServer.class);

   public static final int PORT = 8080;

   // Every request here is a small GET, so the limits are small too.
   static final int MAX_INITIAL_LINE = 4096;
   static final int MAX_HEADER_SIZE = 8192;
   static final int MAX_CHUNK_SIZE = 8192;
   static final int MAX_CONTENT = 8192;
   // Jetty's default idle timeout, which this server used before.
   static final int IDLE_SECONDS = 30;
   private static final long STOP_MILLIS = 500;
   private static final long QUIET_MILLIS = 100;

   private static final Map<String, HttpHandler> exact = new ConcurrentHashMap<>();
   private static final Map<String, HttpHandler> prefixes = new ConcurrentHashMap<>();

   private static final Object LOCK = new Object();
   private static @Nullable Channel serverChannel;
   private static @Nullable EventLoopGroup acceptGroup;
   private static @Nullable EventLoopGroup ioGroup;
   private static @Nullable EventExecutorGroup handlerGroup;

   private HttpServer() {
   }

   /** Answers requests for exactly this path. */
   public static void register(String path, HttpHandler handler) {
      exact.put(path, handler);
   }

   /**
    * Answers requests for this path and everything under it: "/upnp" takes
    * "/upnp" and "/upnp/...", but not "/upnpx". An exact registration wins.
    */
   public static void registerPrefix(String prefix, HttpHandler handler) {
      String normalized = prefix;
      while (normalized.length() > 1 && normalized.endsWith("/")) {
         normalized = normalized.substring(0, normalized.length() - 1);
      }
      prefixes.put(normalized, handler);
   }

   /////////////////////////////////////////////////////////////////////////////
   // Lifecycle support
   /////////////////////////////////////////////////////////////////////////////

   public static void start() {
      synchronized (LOCK) {
         if (serverChannel != null) {
            return;
         }

         register("/", HttpServer::osVersionPage);
         register("/index.html", HttpServer::osVersionPage);
         if (SpyService.INSTANCE.isActive()) {
            register("/spy", new SpyHandler());
            register("/spy/api", new SpyApiHandler());
         }

         EventLoopGroup accept = new NioEventLoopGroup(1, new DefaultThreadFactory("http-accept", true));
         EventLoopGroup io = new NioEventLoopGroup(1, new DefaultThreadFactory("http-io", true));
         EventExecutorGroup handlers = new DefaultEventExecutorGroup(2, new DefaultThreadFactory("http", true));
         try {
            ServerBootstrap bootstrap = new ServerBootstrap()
               .group(accept, io)
               .channel(NioServerSocketChannel.class)
               .option(ChannelOption.SO_REUSEADDR, true)
               .childHandler(new ChannelInitializer<SocketChannel>() {
                  @Override
                  protected void initChannel(SocketChannel ch) {
                     initPipeline(ch.pipeline(), handlers);
                  }
               });

            serverChannel = bootstrap.bind(PORT).syncUninterruptibly().channel();
            acceptGroup = accept;
            ioGroup = io;
            handlerGroup = handlers;
         } catch (Exception ex) {
            log.warn("failed to start http server:", ex);
            stopGroups(accept, io, handlers);
         }
      }
   }

   public static void shutdown() {
      synchronized (LOCK) {
         Channel channel = serverChannel;
         serverChannel = null;
         if (channel != null) {
            channel.close().awaitUninterruptibly(STOP_MILLIS);
         }

         stopGroups(acceptGroup, ioGroup, handlerGroup);
         acceptGroup = null;
         ioGroup = null;
         handlerGroup = null;
      }
   }

   /**
    * Stops the groups in order, each with a short quiet period. Closing a
    * connection hands its pipeline teardown from the io loop to the handler
    * executor and back, so an io loop that stopped at once would refuse the
    * second hop.
    */
   private static void stopGroups(@Nullable EventExecutorGroup... groups) {
      for (EventExecutorGroup group : groups) {
         if (group != null) {
            group.shutdownGracefully(QUIET_MILLIS, STOP_MILLIS, TimeUnit.MILLISECONDS).awaitUninterruptibly(2 * STOP_MILLIS);
         }
      }
   }

   /////////////////////////////////////////////////////////////////////////////
   // Request handling
   /////////////////////////////////////////////////////////////////////////////

   /**
    * The handler runs on its own executor (null runs it on the channel's event
    * loop, which the tests use), so a slow handler doesn't hold up the network.
    */
   static void initPipeline(ChannelPipeline pipeline, @Nullable EventExecutorGroup handlers) {
      pipeline.addLast("idle", new IdleStateHandler(0, 0, IDLE_SECONDS));
      pipeline.addLast("idle-close", new CloseWhenIdle());
      pipeline.addLast("codec", new HttpServerCodec(MAX_INITIAL_LINE, MAX_HEADER_SIZE, MAX_CHUNK_SIZE));
      pipeline.addLast("aggregator", new HttpObjectAggregator(MAX_CONTENT));
      pipeline.addLast(handlers, "handler", new RequestHandler());
   }

   static HttpServerResponse respond(HttpMethod method, String uri) {
      if (!HttpMethod.GET.equals(method) && !HttpMethod.HEAD.equals(method)) {
         return HttpServerResponse.error(405);
      }

      String path;
      Map<String, List<String>> parameters;
      try {
         QueryStringDecoder decoder = new QueryStringDecoder(uri);
         path = decoder.path();
         parameters = decoder.parameters();
      } catch (IllegalArgumentException ex) {
         // A malformed %-escape.
         return HttpServerResponse.error(400);
      }

      HttpHandler handler = exact.get(path);
      String pathInfo = null;
      if (handler == null) {
         String match = null;
         for (String prefix : prefixes.keySet()) {
            boolean under = path.equals(prefix) || path.startsWith(prefix.equals("/") ? prefix : prefix + "/");
            if (under && (match == null || prefix.length() > match.length())) {
               match = prefix;
            }
         }
         if (match == null) {
            return HttpServerResponse.notFound();
         }
         handler = prefixes.get(match);
         pathInfo = path.substring(match.length());
      }

      try {
         return handler.handle(new HttpServerRequest(method.name(), path, pathInfo, parameters));
      } catch (Exception ex) {
         log.warn("http handler for {} failed:", path, ex);
         return HttpServerResponse.error(500);
      }
   }

   private static HttpServerResponse osVersionPage(HttpServerRequest request) {
      return HttpServerResponse.page(200, IrisHal.getOperatingSystemVersion());
   }

   private static final class RequestHandler extends SimpleChannelInboundHandler<FullHttpRequest> {
      @Override
      protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) {
         if (request.decoderResult().isFailure()) {
            write(ctx, HttpVersion.HTTP_1_1, false, false, HttpServerResponse.error(400).closeConnection());
            return;
         }

         HttpMethod method = request.method();
         HttpServerResponse response = respond(method, request.uri());
         write(ctx, request.protocolVersion(), HttpUtil.isKeepAlive(request), HttpMethod.HEAD.equals(method), response);
      }

      @Override
      public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
         log.debug("http connection failed:", cause);
         ctx.close();
      }

      private static void write(ChannelHandlerContext ctx, HttpVersion version, boolean requestKeepAlive, boolean head, HttpServerResponse response) {
         byte[] body = response.getBody().getBytes(StandardCharsets.UTF_8);
         FullHttpResponse out = new DefaultFullHttpResponse(
            version,
            HttpResponseStatus.valueOf(response.getStatus()),
            head ? Unpooled.EMPTY_BUFFER : Unpooled.wrappedBuffer(body)
         );

         out.headers().set(HttpHeaderNames.DATE, DateFormatter.format(new Date()));
         out.headers().set(HttpHeaderNames.CONTENT_TYPE, response.getContentType());
         if (response.getStatus() == 405) {
            out.headers().set(HttpHeaderNames.ALLOW, "GET, HEAD");
         }
         HttpUtil.setContentLength(out, body.length);

         boolean keepAlive = requestKeepAlive && !response.isCloseConnection();
         HttpUtil.setKeepAlive(out, keepAlive);

         ChannelFuture future = ctx.writeAndFlush(out);
         if (!keepAlive) {
            future.addListener(ChannelFutureListener.CLOSE);
         }
      }
   }

   private static final class CloseWhenIdle extends ChannelDuplexHandler {
      @Override
      public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
         if (evt instanceof IdleStateEvent) {
            ctx.close();
         } else {
            super.userEventTriggered(ctx, evt);
         }
      }
   }
}
