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
package com.iris.platform.services.hub;

import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import org.eclipse.jdt.annotation.Nullable;

import com.iris.core.dao.HubDAO;
import com.iris.io.json.JSON;
import com.iris.messages.capability.HubCapability;
import com.iris.messages.capability.HubConnectionCapability;

/**
 * Orders writes of a hub's connection state by hubconn:lastchange.
 * <p>
 * The state is written from several places that can run out of order or on different
 * instances: HANDSHAKE and ONLINE from the hub-bridge arrive on different partitions,
 * and platform-services confirms ONLINE itself when a hub is authorized and when a
 * hub-bridge keeps reporting it as authorized. Each of them reads the stored state,
 * gives way if it is newer than what they have, and otherwise writes on the condition
 * that the stored hubconn:lastchange hasn't changed since the read.
 */
public final class HubConnectionState {
   /** How often a write is retried when the stored state changed between its read and write. */
   public static final int MAX_ATTEMPTS = 3;

   private HubConnectionState() {
   }

   /** The connection state on the hub's record. */
   public static final class Stored {
      @Nullable public final String state;
      @Nullable public final Date lastChange;
      /** hubconn:lastchange as persisted: the conditional write compares against it as-is. */
      @Nullable public final String rawLastChange;
      /** hub:state, which is NORMAL while the connection state is ONLINE and DOWN while it's OFFLINE. */
      @Nullable public final String hubState;

      Stored(Map<String, String> stored) {
         String rawState = stored.get(HubConnectionCapability.ATTR_STATE);
         String rawHubState = stored.get(HubCapability.ATTR_STATE);
         this.rawLastChange = stored.get(HubConnectionCapability.ATTR_LASTCHANGE);
         this.state = rawState != null ? JSON.fromJson(rawState, String.class) : null;
         this.lastChange = rawLastChange != null ? (Date) HubConnectionCapability.TYPE_LASTCHANGE.coerce(JSON.fromJson(rawLastChange, Object.class)) : null;
         this.hubState = rawHubState != null ? JSON.fromJson(rawHubState, String.class) : null;
      }

      public boolean matches(String incomingState, Object incomingLastChange) {
         return
               lastChange != null &&
               Objects.equals(state, incomingState) &&
               lastChange.equals(HubConnectionCapability.TYPE_LASTCHANGE.coerce(incomingLastChange));
      }

      /** True if the record says the hub is up and connected: there is nothing to repair. */
      public boolean isOnline() {
         return HubConnectionCapability.STATE_ONLINE.equals(state) && !HubCapability.STATE_DOWN.equals(hubState);
      }
   }

   public static Stored find(HubDAO hubDao, String hubId) {
      return new Stored(hubDao.findConnectionState(hubId));
   }

   /**
    * A connection state is stale if it changed before the stored one. On a fast
    * reconnect HANDSHAKE and ONLINE can share a millisecond, so on a tie the
    * stored state wins over an incoming HANDSHAKE.
    */
   public static boolean isStale(Object storedState, Object storedLastChange, Object incomingState, Object incomingLastChange) {
      Date stored = (Date) HubConnectionCapability.TYPE_LASTCHANGE.coerce(storedLastChange);
      Date incoming = (Date) HubConnectionCapability.TYPE_LASTCHANGE.coerce(incomingLastChange);
      if(stored == null || incoming == null) {
         return false;
      }
      if(incoming.before(stored)) {
         return true;
      }
      return
            incoming.equals(stored) &&
            HubConnectionCapability.STATE_HANDSHAKE.equals(incomingState) &&
            !HubConnectionCapability.STATE_HANDSHAKE.equals(storedState);
   }

   public enum Outcome {
      /** Nothing was written: the record was online already, or its state is newer. */
      UNCHANGED,
      /** The record was online already and its hubconn:lastchange was moved up. */
      CONFIRMED,
      /** The record wasn't online and now is; {@link Online#changes} is what changed. */
      REPAIRED,
      /** Nothing was written, because the stored state changed on every attempt. */
      CONTENDED
   }

   public static final class Online {
      public final Outcome outcome;
      /** The record as last read, before any write. */
      public final Stored stored;
      /** The attributes whose value changed, for a ValueChange; empty unless REPAIRED. */
      public final Map<String, Object> changes;

      private Online(Outcome outcome, Stored stored, Map<String, Object> changes) {
         this.outcome = outcome;
         this.stored = stored;
         this.changes = changes;
      }
   }

   /**
    * Makes the hub's record say it is online, given that a hub-bridge had it authorized
    * at {@code asOf} (by the bridge's clock, like the hubconn:lastchange the bridge sends).
    * <ul>
    *   <li>A stored state that changed after {@code asOf} is left alone: a HANDSHAKE from
    *   a later reconnect or an OFFLINE from a disconnect is newer than what the caller
    *   knows.</li>
    *   <li>Otherwise a record that isn't ONLINE is set to ONLINE as of {@code asOf}. If
    *   hub:state is DOWN it is set to NORMAL in the same write, so the two never disagree;
    *   any other hub:state is left as it is, since only DOWN contradicts ONLINE.</li>
    *   <li>A record that is ONLINE already is only written if {@code confirm} is set, to
    *   move hubconn:lastchange up to {@code asOf}.</li>
    * </ul>
    * The cost is one serial read, and one conditional write if anything changes.
    *
    * @param confirm whether to move hubconn:lastchange up when the record is ONLINE as of
    *    an earlier time. HubRegistry stamps ONLINE with the platform-services clock, so
    *    doing this on authorization keeps a late HANDSHAKE from the same connection
    *    (bridge clock) stale even if the clocks differ.
    */
   public static Online ensureOnline(HubDAO hubDao, String hubId, Date asOf, boolean confirm) {
      Stored stored = null;
      for(int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
         stored = find(hubDao, hubId);
         boolean online = stored.isOnline();
         if(
               isStale(stored.state, stored.lastChange, HubConnectionCapability.STATE_ONLINE, asOf) ||
               (online && (!confirm || asOf.equals(stored.lastChange)))
         ) {
            return new Online(Outcome.UNCHANGED, stored, new LinkedHashMap<>());
         }
         boolean down = HubCapability.STATE_DOWN.equals(stored.hubState);
         boolean applied = down
               ? hubDao.connectedAsOf(hubId, asOf, stored.rawLastChange)
               : hubDao.updateConnectionState(hubId, HubConnectionCapability.STATE_ONLINE, asOf, stored.rawLastChange);
         if(applied) {
            if(online) {
               return new Online(Outcome.CONFIRMED, stored, new LinkedHashMap<>());
            }
            Map<String, Object> changes = new LinkedHashMap<>();
            if(down) {
               changes.put(HubCapability.ATTR_STATE, HubCapability.STATE_NORMAL);
            }
            changes.put(HubConnectionCapability.ATTR_STATE, HubConnectionCapability.STATE_ONLINE);
            changes.put(HubConnectionCapability.ATTR_LASTCHANGE, asOf);
            return new Online(Outcome.REPAIRED, stored, changes);
         }
         // another writer changed it since the read; check again against the new value
      }
      return new Online(Outcome.CONTENDED, stored, new LinkedHashMap<>());
   }
}
