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
package com.iris.bridge.server.netty;

import java.io.IOException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.codahale.metrics.Counter;
import com.iris.bridge.server.config.BridgeServerConfig;
import com.iris.metrics.IrisMetricSet;
import com.iris.metrics.IrisMetrics;

import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.util.ReferenceCountUtil;

/**
 * Keeps a peer that reads slowly, or not at all, from tying up memory.
 *
 * Writes to a channel are never refused, they queue in memory until the peer
 * takes them. A message that is dropped would break request/response and leave
 * the peer out of sync, where a reconnect makes it sync again, so a channel
 * that falls too far behind is closed instead:
 * <ul>
 * <li>when more than web.socket.write.pending.max.bytes is waiting to be sent, or</li>
 * <li>when it has been unwritable for web.socket.unwritable.timeout seconds without a break.</li>
 * </ul>
 * While the channel is unwritable nothing is read from it either (unless
 * web.socket.unwritable.pause.reads is off), so that a peer which sends requests
 * and doesn't read the replies stops producing more of them.
 *
 * Everything here runs on the channel's event loop. Nothing waits, so a thread
 * that writes to a session is never held up.
 */
public class OutboundBackPressureHandler extends ChannelDuplexHandler {
   private static final Logger logger = LoggerFactory.getLogger(OutboundBackPressureHandler.class);

   private static final IrisMetricSet METRICS = IrisMetrics.metrics("bridge.backpressure");
   private static final Counter CLOSED_PENDING = METRICS.counter("closed.pending");
   private static final Counter CLOSED_UNWRITABLE = METRICS.counter("closed.unwritable");

   private final long maxPendingWriteBytes;
   private final long unwritableTimeoutMs;
   private final boolean pauseReads;

   private ScheduledFuture<?> unwritableTimeout;
   private boolean readsPaused;
   private boolean closed;

   public OutboundBackPressureHandler(BridgeServerConfig serverConfig) {
      this.maxPendingWriteBytes = serverConfig.getMaxPendingWriteBytes();
      this.unwritableTimeoutMs = TimeUnit.SECONDS.toMillis(serverConfig.getUnwritableTimeout());
      this.pauseReads = serverConfig.isPauseReadsWhenUnwritable();
   }

   @Override
   public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
      if (closed) {
         ReferenceCountUtil.release(msg);
         promise.tryFailure(new IOException("connection closed, the peer is not reading"));
         return;
      }

      long pending = pendingWriteBytes(ctx.channel());
      if (maxPendingWriteBytes > 0 && pending > maxPendingWriteBytes) {
         CLOSED_PENDING.inc();
         logger.warn("closing connection with {} bytes waiting to be sent, the peer is not reading fast enough: {}", pending, ctx.channel());
         ReferenceCountUtil.release(msg);
         promise.tryFailure(new IOException("connection closed, the peer is not reading"));
         close(ctx);
         return;
      }

      super.write(ctx, msg, promise);
   }

   @Override
   public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
      if (ctx.channel().isWritable()) {
         cancelUnwritableTimeout();
         resumeReads(ctx);
      } else if (!closed) {
         pauseReads(ctx);
         if (unwritableTimeoutMs > 0 && unwritableTimeout == null) {
            unwritableTimeout = ctx.executor().schedule(() -> onUnwritableTimeout(ctx), unwritableTimeoutMs, TimeUnit.MILLISECONDS);
         }
      }
      super.channelWritabilityChanged(ctx);
   }

   @Override
   public void channelInactive(ChannelHandlerContext ctx) throws Exception {
      cancelUnwritableTimeout();
      super.channelInactive(ctx);
   }

   @Override
   public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
      cancelUnwritableTimeout();
      resumeReads(ctx);
      super.handlerRemoved(ctx);
   }

   private void onUnwritableTimeout(ChannelHandlerContext ctx) {
      // cancelled whenever the channel turns writable, so getting here means it never did
      unwritableTimeout = null;
      if (closed || !ctx.channel().isActive() || ctx.channel().isWritable()) {
         return;
      }

      CLOSED_UNWRITABLE.inc();
      logger.warn("closing connection that has been unwritable for {} seconds with {} bytes waiting to be sent: {}",
         TimeUnit.MILLISECONDS.toSeconds(unwritableTimeoutMs), pendingWriteBytes(ctx.channel()), ctx.channel());
      close(ctx);
   }

   private void close(ChannelHandlerContext ctx) {
      closed = true;
      cancelUnwritableTimeout();
      // closing fails and releases everything that is still waiting to be sent
      ctx.close();
   }

   private void pauseReads(ChannelHandlerContext ctx) {
      if (pauseReads && !readsPaused) {
         readsPaused = true;
         ctx.channel().config().setAutoRead(false);
      }
   }

   private void resumeReads(ChannelHandlerContext ctx) {
      if (readsPaused) {
         readsPaused = false;
         if (ctx.channel().isOpen()) {
            ctx.channel().config().setAutoRead(true);
         }
      }
   }

   private void cancelUnwritableTimeout() {
      if (unwritableTimeout != null) {
         unwritableTimeout.cancel(false);
         unwritableTimeout = null;
      }
   }

   /**
    * What is waiting to be sent, including writes from other threads that the
    * event loop has not got to yet. Only worked out once the channel is
    * unwritable, which is all that matters for the limit.
    */
   private static long pendingWriteBytes(Channel channel) {
      long bytesBeforeWritable = channel.bytesBeforeWritable();
      // a closed channel has no outbound buffer and answers Long.MAX_VALUE
      if (bytesBeforeWritable <= 0 || bytesBeforeWritable == Long.MAX_VALUE) {
         return 0;
      }
      return bytesBeforeWritable + channel.config().getWriteBufferLowWaterMark();
   }
}
