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

import java.util.Set;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.CompositeByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.ContinuationWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketCloseStatus;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.iris.bridge.metrics.BridgeMetrics;
import com.iris.bridge.server.client.ClientFactory;
import com.iris.bridge.server.config.BridgeServerConfig;
import com.iris.bridge.server.http.RequestAuthorizer;
import com.iris.bridge.server.http.RequestHandler;
import com.iris.bridge.server.http.RequestMatcher;
import com.iris.bridge.server.message.DeviceMessageHandler;
import com.iris.bridge.server.session.Session;
import com.iris.bridge.server.session.SessionFactory;
import com.iris.bridge.server.session.SessionListener;
import com.iris.bridge.server.session.SessionRegistry;
import com.iris.util.MdcContext.MdcContextReference;

public class Binary10WebSocketServerHandler extends BaseWebSocketServerHandler {
   private static final Logger logger = LoggerFactory.getLogger(Binary10WebSocketServerHandler.class);
	private static final Logger comlog = LoggerFactory.getLogger("COMLOG");

   private CompositeByteBuf compositeByteBuf = null;
   private boolean messageTooBig = false;
   protected final DeviceMessageHandler<ByteBuf> deviceMessageHandler;

   public Binary10WebSocketServerHandler(
      BridgeServerConfig serverConfig,
      BridgeMetrics metrics,
      SessionFactory sessionFactory,
      Set<SessionListener> sessionListeners,
      SessionRegistry sessionRegistry,
      Set<RequestHandler> handlers,
      RequestMatcher webSocketUpgradeMatcher,
      RequestAuthorizer sessionAuthorizer,
      DeviceMessageHandler<ByteBuf> deviceMessageHandler,
      ClientFactory clientFactory
      ) {
      super(serverConfig, metrics, sessionFactory, sessionListeners, sessionRegistry,
         handlers, webSocketUpgradeMatcher, sessionAuthorizer, clientFactory);
      this.deviceMessageHandler = deviceMessageHandler;
   }

   @Override
   protected void handleWebSocketFrame(ChannelHandlerContext ctx, WebSocketFrame frame) {
      if (messageTooBig) {
         // The close for the oversized message is already on its way, ignore whatever was sent behind it.
         return;
      }

      if (frame instanceof CloseWebSocketFrame) {
         // A message that never got its final fragment is incomplete, drop it.
         releasePartialMessage();
         terminateSocketSessionWithExtremePrejudice(ctx.channel());
         closeWebSocket(ctx, (CloseWebSocketFrame)frame.retain());
         return;
      }

      if (frame instanceof BinaryWebSocketFrame) {
         metrics.incFramesReceivedCounter();
         releasePartialMessage();
         if (isMessageTooBig(0, frame)) {
            closeMessageTooBig(ctx);
            return;
         }
         ByteBuf frameBuffer = frame.content().retain();
         compositeByteBuf = ByteBufAllocator.DEFAULT.compositeBuffer();
         compositeByteBuf.addComponent(true, frameBuffer);
      }
      else if (frame instanceof ContinuationWebSocketFrame){
         metrics.incFramesReceivedCounter();
         if (compositeByteBuf != null) {
            if (isMessageTooBig(compositeByteBuf.readableBytes(), frame)) {
               closeMessageTooBig(ctx);
               return;
            }
            ByteBuf frameBuffer = frame.content().retain();
            compositeByteBuf.addComponent(true, frameBuffer);
         }
         else {
            comlog.warn("Continuation frame received without initial frame.");
         }
      }
      else {
         super.handleWebSocketFrame(ctx, frame);
         return;
      }

      // Check if Text or Continuation Frame is final fragment and handle if needed.
      if (compositeByteBuf != null && frame.isFinalFragment()) {
         ByteBuf message = compositeByteBuf;
         compositeByteBuf = null;
         handleMessageCompleted(ctx, message);
      }
   }

   @Override
   public void channelInactive(ChannelHandlerContext ctx) throws Exception {
      releasePartialMessage();
      super.channelInactive(ctx);
   }

   @Override
   public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
      releasePartialMessage();
      super.handlerRemoved(ctx);
   }

   /**
    * The frame decoder only limits one frame, so a message split into fragments
    * is held to the same limit here.
    */
   private boolean isMessageTooBig(int bytesSoFar, WebSocketFrame frame) {
      return (long)bytesSoFar + frame.content().readableBytes() > serverConfig.getMaxFrameSize();
   }

   private void closeMessageTooBig(ChannelHandlerContext ctx) {
      comlog.warn("Closing web socket, message is larger than {} bytes", serverConfig.getMaxFrameSize());
      messageTooBig = true;
      releasePartialMessage();
      closeWebSocket(ctx, new CloseWebSocketFrame(WebSocketCloseStatus.MESSAGE_TOO_BIG));
   }

   private void releasePartialMessage() {
      if (compositeByteBuf != null) {
         compositeByteBuf.release();
         compositeByteBuf = null;
      }
   }

	protected void handleMessageCompleted(ChannelHandlerContext ctx, ByteBuf byteBuf) {
	   try {
	      Session socketSession = getSocketSession(ctx.channel());
	      if (socketSession == null) {
            logger.warn("Received a message from the Web Socket but couldn't find a session socket. That should never happen.");
            socketSession = createAndSetSocketSession(clientFactory.get(ctx.channel()), ctx.channel(), metrics);
         }

	      try(MdcContextReference ref = BridgeMdcUtil.captureAndInitializeContext(socketSession)) {
            ByteBuf response = deviceMessageHandler.handleMessage(socketSession, byteBuf);
            if (response != null) {
               ctx.writeAndFlush(new BinaryWebSocketFrame(response));
            }
	      }
      } finally {
         byteBuf.release();
      }
	}
}

