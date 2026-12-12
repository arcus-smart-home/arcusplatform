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
package com.iris.hubcom.server.message;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.iris.bridge.bus.PlatformBusService;
import com.iris.bridge.server.session.Session;
import com.iris.core.dao.HubDAO;
import com.iris.hubcom.server.session.HubSession;
import com.iris.hubcom.server.session.HubSession.State;
import com.iris.messages.MessageBody;
import com.iris.messages.MessageConstants;
import com.iris.messages.PlatformMessage;
import com.iris.messages.capability.Capability;
import com.iris.messages.model.Model;
import com.iris.messages.model.hub.HubModel;
import com.iris.platform.partition.Partitioner;
import com.iris.population.PlacePopulationCacheManager;
import com.iris.util.LogThrottle;

@Singleton
public class HubRegisteredResponseHandler extends DirectMessageHandler {
   private static final Logger log = LoggerFactory.getLogger(HubRegisteredResponseHandler.class);

   private final LogThrottle warnings = new LogThrottle(1, TimeUnit.HOURS);
   private final HubDAO hubDao;
   private final Partitioner partitioner;

   @Inject
   public HubRegisteredResponseHandler(
         PlatformBusService bus,
         HubDAO hubDao,
         Partitioner partitioner,
         PlacePopulationCacheManager populationCacheMgr
   ) {
      super(bus, populationCacheMgr);
      this.hubDao = hubDao;
      this.partitioner = partitioner;
   }

   @Override
   public String supportsMessageType() {
      return MessageConstants.MSG_HUB_REGISTERED_RESPONSE;
   }

   @Override
   protected void doHandle(Session session, PlatformMessage msg) {
      HubSession hubSession = (HubSession) session;
      String hubId = hubSession.getHubId();
      // The message filter only lets through an answer to a registration hub-bridge sent or forwarded
      // on this session, and marks the session REGISTERED as it does. Checked again here, since this
      // authorizes the hub without the checks HubConnectedHandler makes.
      if(hubSession.getState() != State.REGISTERED) {
         warnings.warn(log, hubId + " unsolicited", "Ignoring a registration answer from hub [{}], which wasn't sent a registration", hubId);
         return;
      }
      Model m = hubDao.findHubModel(hubId);
      String placeId = m == null ? null : HubModel.getPlace(m);
      if(placeId == null) {
         warnings.warn(log, hubId + " no place", "Ignoring a registration answer from hub [{}], which isn't registered at a place", hubId);
         return;
      }
      authorized(session, m, msg.getCorrelationId());
      sendHubAdded(m, msg.getCorrelationId(), getPlacePopulationCacheManager().getPopulationByPlaceId(UUID.fromString(placeId)));
      ((HubSession) session).setPartition(partitioner.getPartitionForPlaceId(placeId));
   }

   private void sendHubAdded(Model hub, String correlationId, String population) {
      MessageBody hubAdded = MessageBody.buildMessage(Capability.EVENT_ADDED, hub.toMap());
      sendToPlatform(PlatformMessage.buildBroadcast(
            hubAdded,
            hub.getAddress())
            .withCorrelationId(correlationId)
            .withPlaceId(HubModel.getPlace(hub))
            .withPopulation(population)
            .create());
   }
}

