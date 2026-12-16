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
package com.iris.bridge.server.http.health;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.google.inject.name.Named;
import com.iris.bridge.metrics.BridgeMetrics;
import com.iris.bridge.server.http.HttpSender;
import com.iris.bridge.server.http.RequestAuthorizer;

import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.FullHttpRequest;

/**
 * Guards the health port's session pages (/sessions and /adhocsession). The
 * health port has no login, and the pages list every connected client and can
 * log out or disconnect any of them, so they are off unless
 * healthcheck.sessions.enabled is set. When off they answer 404, the same as
 * a path that doesn't exist.
 */
@Singleton
public class SessionPagesAuth implements RequestAuthorizer {
   public static final String NAME_SESSIONS_ENABLED = "healthcheck.sessions.enabled";

   @Inject(optional = true) @Named(NAME_SESSIONS_ENABLED)
   private boolean enabled = false;

   private final HttpSender httpSender;

   @Inject
   public SessionPagesAuth(BridgeMetrics metrics) {
      this.httpSender = new HttpSender(SessionPagesAuth.class, metrics);
   }

   public boolean isEnabled() {
      return enabled;
   }

   public void setEnabled(boolean enabled) {
      this.enabled = enabled;
   }

   @Override
   public boolean isAuthorized(ChannelHandlerContext ctx, FullHttpRequest req) {
      return enabled;
   }

   @Override
   public boolean handleFailedAuth(ChannelHandlerContext ctx, FullHttpRequest req) {
      httpSender.sendError(ctx, HttpSender.STATUS_NOT_FOUND, req);
      return true;
   }
}
