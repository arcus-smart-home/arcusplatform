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
/**
 *
 */
package com.iris.hubcom.server.session;

import io.netty.channel.Channel;

import java.util.Date;
import java.util.concurrent.atomic.AtomicBoolean;

import org.eclipse.jdt.annotation.Nullable;

import com.iris.bridge.metrics.BridgeMetrics;
import com.iris.bridge.server.session.DefaultSessionImpl;
import com.iris.bridge.server.session.Session;
import com.iris.bridge.server.session.SessionRegistry;
import com.iris.platform.partition.PlatformPartition;

/**
 *
 */
public class HubSession extends DefaultSessionImpl {

   public static enum State {
      CONNECTED, PENDING_REG_ACK, REGISTERED, AUTHORIZED;
   }

   public static enum UnauthorizedReason {
      // INVALID_PLACE: the hub reported another place in its own account
      BELOW_MIN_FW, UNREGISTERED, REGISTERING, ORPHANED, INVALID_ACCOUNT, INVALID_PLACE, HANDSHAKING, UNAUTHENTICATED
   }

   private final String hubId;
   private final SessionRegistry registry;
   private volatile State state = State.CONNECTED;
   private volatile UnauthorizedReason unauthReason = UnauthorizedReason.HANDSHAKING;
   private volatile Date lastStateChange = new Date();
   private volatile PlatformPartition partition;
   private volatile String firmwareVersion;
   // setState fires the session listener on every call, so onAuthorized can run
   // more than once per session; this lets listeners act only on the first one
   private final AtomicBoolean authorized = new AtomicBoolean(false);
   private final AtomicBoolean sourceMismatchWarned = new AtomicBoolean(false);
   // offers this hub its firmware upgrade again; set when hub-bridge sends the upgrade request
   private volatile Runnable firmwareUpgradeRetry;
   private final AtomicBoolean firmwareUpgradeRetryPending = new AtomicBoolean(false);

   /**
    * @param channel
    * @param bridgeMetrics
    */
   public HubSession(SessionRegistry parent, Channel channel, BridgeMetrics bridgeMetrics, HubClientToken token) {
      super(parent, channel, bridgeMetrics);
      this.registry = parent;
      setClientType(TYPE_HUB);
      setClientToken(token);
      hubId = token.getRepresentation();
   }

   public String getHubId() {
      return hubId;
   }

   /**
    * True if a newer session for the same hub has replaced this one on this
    * bridge, e.g. the hub reconnected after a network failure before this
    * connection was noticed as closed.
    */
   public boolean isReplaced() {
      Session current = registry.getSession(getClientToken());
      return current != null && current != this;
   }

   public State getState() {
      return state;
   }

   public void setState(State state) {
      this.state = state;
      this.lastStateChange = new Date();
   }

   /**
    * True the first time this is called, false afterwards.
    */
   public boolean firstAuthorization() {
      return authorized.compareAndSet(false, true);
   }

   /**
    * True the first time this is called, so a source-address mismatch can be
    * logged loudly once per session rather than once per dropped message.
    */
   public boolean firstSourceMismatch() {
      return sourceMismatchWarned.compareAndSet(false, true);
   }

   public UnauthorizedReason getUnauthReason() {
      return unauthReason;
   }

   public void setUnauthReason(UnauthorizedReason unauthReason) {
      this.unauthReason = unauthReason;
   }

   /**
    * @return the firmwareVersion
    */
   public String getFirmwareVersion() {
      return firmwareVersion;
   }

   /**
    * @param firmwareVersion the firmwareVersion to set
    */
   public void setFirmwareVersion(String firmwareVersion) {
      this.firmwareVersion = firmwareVersion;
   }

   /**
    * Offers this hub its firmware upgrade again, or null if no upgrade was sent on this session.
    */
   @Nullable
   public Runnable getFirmwareUpgradeRetry() {
      return firmwareUpgradeRetry;
   }

   public void setFirmwareUpgradeRetry(@Nullable Runnable firmwareUpgradeRetry) {
      this.firmwareUpgradeRetry = firmwareUpgradeRetry;
   }

   /**
    * True if no firmware upgrade retry was waiting to run, in which case one now is.
    */
   public boolean startFirmwareUpgradeRetry() {
      return firmwareUpgradeRetryPending.compareAndSet(false, true);
   }

   public void finishFirmwareUpgradeRetry() {
      firmwareUpgradeRetryPending.set(false);
   }

   public Date getLastStateChange() {
      return this.lastStateChange;
   }

   @Nullable
   public PlatformPartition getPartition() {
      return partition;
   }

   public void setPartition(PlatformPartition partition) {
      this.partition = partition;
   }

   /* (non-Javadoc)
    * @see java.lang.Object#toString()
    */
   @Override
   public String toString() {
      return "HubSession [hub=" + hubId + ", state=" + state + ", place=" + getActivePlace() + "]";
   }

}

