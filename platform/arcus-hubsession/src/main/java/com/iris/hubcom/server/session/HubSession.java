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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.eclipse.jdt.annotation.Nullable;

import com.codahale.metrics.Counter;
import com.iris.bridge.metrics.BridgeMetrics;
import com.iris.bridge.server.session.DefaultSessionImpl;
import com.iris.bridge.server.session.Session;
import com.iris.bridge.server.session.SessionRegistry;
import com.iris.metrics.IrisMetrics;
import com.iris.platform.partition.PlatformPartition;

/**
 *
 */
public class HubSession extends DefaultSessionImpl {

   public static enum State {
      CONNECTED, PENDING_REG_ACK, REGISTERED, AUTHORIZED;
   }

   /** Why hub-bridge revoked a session; each is counted as bridge.hub.sessions.revoked.&lt;cause&gt;. */
   public static enum RevokeCause {
      SECOND_CONNECT, OTHER_HUB, REFUSED_CONNECT, CONNECT_ERROR, REPLACED, DEREGISTERED;

      private final Counter counter =
            IrisMetrics.metrics("bridge.hub.sessions").counter("revoked." + name().toLowerCase());
   }

   public static enum UnauthorizedReason {
      // INVALID_PLACE: the hub reported another place in its own account; REVOKED: hub-bridge closed the session
      BELOW_MIN_FW, UNREGISTERED, REGISTERING, ORPHANED, INVALID_ACCOUNT, INVALID_PLACE, REVOKED, HANDSHAKING, UNAUTHENTICATED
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
   private final AtomicBoolean revoked = new AtomicBoolean(false);
   private final AtomicBoolean disconnected = new AtomicBoolean(false);
   private final AtomicBoolean connectSeen = new AtomicBoolean(false);
   // guarded by this
   private boolean refused = false;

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
      if(registry == null) {
         return false;
      }
      Session current = registry.getSession(getClientToken());
      return current != null && current != this;
   }

   /**
    * True the first time this is called. The agent sends one connect event per connection.
    */
   public boolean firstConnect() {
      return connectSeen.compareAndSet(false, true);
   }

   /**
    * True if hub-bridge lets nothing through for this session any more: it was revoked, or a newer
    * session for the hub replaced it. Sessions without a valid certificate all share one token, and
    * each new one replaces the one before in the registry, so for them only a revoke counts.
    */
   public boolean isClosed() {
      return revoked.get() || (!HubClient.UNAUTHENTICATED_HUB_ID.equals(hubId) && isReplaced());
   }

   /**
    * True once {@link #revoke} has been called. hub-bridge's message filter refuses everything to or
    * from a revoked session.
    */
   public boolean isRevoked() {
      return revoked.get();
   }

   /**
    * True the first time this is called. A session can be destroyed more than once (revoked, and
    * then its socket closes), and the session listener should hear of the disconnect once.
    */
   public boolean firstDisconnect() {
      return disconnected.compareAndSet(false, true);
   }

   public State getState() {
      return state;
   }

   /**
    * Changes the state, unless the session has been revoked, which leaves it as revoke set it.
    */
   public void setState(State state) {
      synchronized(this) {
         if(revoked.get()) {
            return;
         }
         change(state);
      }
      stateChanged(state);
   }

   /**
    * Marks a registration as sent to the hub, so that its answer is let through. Not when the hub
    * has already answered one (REGISTERED) or is authorized: a second registration would take it
    * back to waiting for an answer it never sends, since the agent ignores a registration once it
    * has an account. Nor when the session is revoked, or its connect was refused.
    *
    * @return true if the session is now waiting for an answer
    */
   public boolean startRegistration() {
      synchronized(this) {
         if(revoked.get() || refused || state == State.REGISTERED || state == State.AUTHORIZED) {
            return false;
         }
         change(State.PENDING_REG_ACK);
      }
      stateChanged(State.PENDING_REG_ACK);
      return true;
   }

   /**
    * Notes that the hub's connect was refused, so no registration is started on this session from
    * now on, and no answer can authorize it.
    *
    * @return true if nothing else was under way; false if a registration was pending or answered,
    *    or had authorized the session, in which case the caller should revoke it
    */
   public boolean markRefused() {
      synchronized(this) {
         refused = true;
         return state == State.CONNECTED;
      }
   }

   /**
    * Notes the hub's answer to a registration it was sent.
    *
    * @return true if a registration was waiting for it
    */
   public boolean answerRegistration() {
      synchronized(this) {
         if(revoked.get() || state != State.PENDING_REG_ACK) {
            return false;
         }
         change(State.REGISTERED);
      }
      stateChanged(State.REGISTERED);
      return true;
   }

   private void change(State state) {
      this.state = state;
      this.lastStateChange = new Date();
   }

   /**
    * Called after each change of state, outside the session's lock.
    */
   protected void stateChanged(State state) {
   }

   /**
    * True the first time this is called, false afterwards.
    */
   public boolean firstAuthorization() {
      return authorized.compareAndSet(false, true);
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

   public Date getLastStateChange() {
      return this.lastStateChange;
   }

   /**
    * Ends whatever the session was authorized for and closes it, once. From then on hub-bridge's
    * message filter refuses anything the hub sends on it and anything for it; a frame already past the
    * filter still goes on (hub-bridge forwards a connect event onto the bus as it hands it to its
    * handler, so the connect that leads to a revoke is forwarded with the session's place). The hub's
    * next connection is handled from the start.
    * <p>
    * The state is reset without telling the session listener the hub connected, which would broadcast
    * a HANDSHAKE connection state for its place (after the ONLINE of the session that replaced it, if
    * one did). The listener hears of the disconnect while the session still has its place, and
    * ignores it if a newer session has replaced this one.
    */
   public void revoke(RevokeCause cause, int closeStatus) {
      revoke(cause, closeStatus, 0, TimeUnit.MILLISECONDS);
   }

   /**
    * As {@link #revoke(RevokeCause, int)}, but the socket is closed only after the given delay, unless the hub
    * closes it first. The session is refused at once and drops out of hub-bridge's heartbeat; it
    * leaves the registry when the socket closes. It keeps its place until then, so that the
    * disconnect is routed to the platform member tracking the hub at that place; the filter and the
    * other paths refuse a revoked session whatever its place. (Destroying it at once would drop its
    * reference to the socket, and the next frame from the hub would then close the socket with an
    * error.) Revoking a session that has already been destroyed does nothing more.
    */
   public void revoke(RevokeCause cause, int closeStatus, long closeAfter, TimeUnit unit) {
      synchronized(this) {
         if(!revoked.compareAndSet(false, true)) {
            return;
         }
         change(State.CONNECTED);
         this.unauthReason = UnauthorizedReason.REVOKED;
      }
      cause.counter.inc();
      if(closeAfter <= 0) {
         close(closeStatus);
      }
      else {
         Channel channel;
         try {
            channel = getChannel();
         }
         catch(IllegalStateException e) {
            // destroyed between being looked up and revoked: its socket has gone already
            close(closeStatus);
            return;
         }
         channel.eventLoop().schedule(() -> close(closeStatus), closeAfter, unit);
      }
   }

   // also safe once the socket has closed by itself and the session was destroyed then
   private void close(int closeStatus) {
      disconnect(closeStatus);
      destroy();
      setActivePlace(null);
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

