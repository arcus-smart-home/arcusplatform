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
package com.iris.hubcom.bus;

import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.inject.Inject;
import com.google.inject.name.Named;
import com.iris.bridge.bus.PlatformBusListener;
import com.iris.bridge.server.netty.BridgeMdcUtil;
import com.iris.bridge.server.session.ClientToken;
import com.iris.bridge.server.session.Session;
import com.iris.bridge.server.session.SessionRegistry;
import com.iris.hubcom.authz.HubMessageFilter;
import com.iris.hubcom.server.session.HubSession;
import com.iris.hubcom.server.session.HubSession.RevokeCause;
import com.iris.hubcom.server.session.HubSession.UnauthorizedReason;
import com.iris.io.Serializer;
import com.iris.io.json.JSON;
import com.iris.messages.HubMessage;
import com.iris.messages.MessageConstants;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.HubAdvancedCapability;
import com.iris.messages.capability.HubCapability;
import com.iris.messages.services.PlatformConstants;
import com.iris.util.MdcContext.MdcContextReference;

public class HubPlatformBusListener implements PlatformBusListener {
   private final static Logger logger = LoggerFactory.getLogger(HubPlatformBusListener.class);
   // WebSocket close status for a normal closure
   static final int CLOSE_DEREGISTERED = 1000;
   // where HubDeleteHandler sends a deleted hub's deregistration from
   private static final Address HUB_SERVICE = Address.platformService(PlatformConstants.SERVICE_HUB);

   // How long a deleted hub's socket stays open after it is sent its deregistration. The agent factory
   // resets on it and then restarts, which closes the socket. Closing it here first would make the
   // agent reconnect at once (its backoff starts at zero after a working connection), still holding
   // its account and place, before the reset: it would then find no row and be recorded as orphaned.
   @Inject(optional = true) @Named("hub.deregister.close.delay.ms")
   long deregisterCloseDelayMs = TimeUnit.MINUTES.toMillis(3);

   private final HubMessageFilter filter;
   private final SessionRegistry sessionRegistry;
   private final Serializer<PlatformMessage> platformSerializer;
   private final Serializer<HubMessage> hubSerializer;

   @Inject
   public HubPlatformBusListener(HubMessageFilter filter, SessionRegistry sessionRegistry) {
      this.filter = filter;
      this.sessionRegistry = sessionRegistry;
      this.platformSerializer = JSON.createSerializer(PlatformMessage.class);
      this.hubSerializer = JSON.createSerializer(HubMessage.class);
   }

   @Override
   public void onMessage(ClientToken ct, PlatformMessage msg) {
      Session session = sessionRegistry.getSession(ct);
      try (MdcContextReference ref = BridgeMdcUtil.captureAndInitializeContext(session, msg)) {
         // these are handled by the platform
         if (HubCapability.DeleteRequest.NAME.equals(msg.getMessageType())) {
            return;
         }

         if (session == null) {
            // these are owned by another bridge or hub-service
            return;
         }

         boolean accepted = filter.acceptFromPlatform((HubSession) session, msg);
         if (!accepted) {
            // increment a counter;
            return;
         }

         HubSession hubSession = (HubSession) session;
         // registering the hub at a place (AbstractRegisterHubHandler): its answer authorizes it, and
         // the filter only lets through an answer to a registration that was sent. An authorized hub,
         // or one that has answered already, is left as it is. So is one whose connect was refused
         // (below the minimum firmware, say): none of them is sent the registration, since the agent
         // would store the account from it while its answer is dropped, and then report that account
         // on its next connect instead of being sent the registration again.
         if (isRegistration(msg)) {
            if (!hubSession.startRegistration()) {
               logger.info("Not forwarding a registration to hub [{}]: its session is in state [{}], unauthorized reason [{}]", hubSession.getHubId(), hubSession.getState(), hubSession.getUnauthReason());
               return;
            }
            hubSession.setUnauthReason(UnauthorizedReason.REGISTERING);
         }

         byte[] payload = platformSerializer.serialize(msg);
         byte[] message = hubSerializer.serialize(HubMessage.createPlatform(payload));
         session.sendMessage(message);

         if (isDeletion(msg)) {
            // The platform sends this when it deletes the hub, just after it removes the hub's row
            // (HubDeleteHandler). The agent factory resets on it. Revoking the session means a hub that
            // ignores it can't go on acting for its old place on this connection: nothing passes either
            // way from now on. The socket is closed after a delay, to let a working hub finish its reset
            // first (see deregisterCloseDelayMs).
            logger.info("Revoking the session of hub [{}], which was deregistered; closing it in {} ms", hubSession.getHubId(), deregisterCloseDelayMs);
            hubSession.revoke(RevokeCause.DEREGISTERED, CLOSE_DEREGISTERED, deregisterCloseDelayMs, TimeUnit.MILLISECONDS);
         }
      }
   }

   private static boolean isRegistration(PlatformMessage msg) {
      return MessageConstants.MSG_HUB_REGISTERED_REQUEST.equals(msg.getMessageType()) && HUB_SERVICE.equals(msg.getSource());
   }

   // only the hub service's event: a client at the hub's place can send a request of the same type
   private static boolean isDeletion(PlatformMessage msg) {
      return
            HubAdvancedCapability.DeregisterEvent.NAME.equals(msg.getMessageType()) &&
            !msg.isRequest() &&
            HUB_SERVICE.equals(msg.getSource());
   }

}

