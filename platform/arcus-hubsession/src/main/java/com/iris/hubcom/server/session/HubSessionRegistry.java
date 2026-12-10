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

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.annotation.PreDestroy;

import org.eclipse.jdt.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.codahale.metrics.Timer;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.google.inject.name.Named;
import com.iris.bridge.server.client.ClientFactory;
import com.iris.bridge.server.session.DefaultSessionRegistryImpl;
import com.iris.bridge.server.session.Session;
import com.iris.bridge.server.session.SessionListener;
import com.iris.core.platform.IntraServiceMessageBus;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.metrics.IrisMetrics;
import com.iris.platform.hubbridge.HeartbeatMessage;
import com.iris.platform.partition.Partitioner;
import com.iris.platform.partition.PlatformPartition;
import com.iris.util.ThreadPoolBuilder;
import com.iris.bootstrap.annotations.WarmUp;

/**
 *
 */
@Singleton
public class HubSessionRegistry extends DefaultSessionRegistryImpl {
   private static final Logger logger = LoggerFactory.getLogger(HubSessionRegistry.class);
   // WebSocket close status for a normal closure
   static final int CLOSE_REPLACED = 1000;

   private final Partitioner partitioner;
   private final IntraServiceMessageBus intraServiceBus;
   private final ScheduledExecutorService executor;

   @Inject(optional = true) @Named("hub.heartbeat.batchSize")
   private int batchSize = 1000;
   @Inject(optional = true) @Named("hub.heartbeat.intervalMs")
   private long heartbeatIntervalMs = TimeUnit.SECONDS.toMillis(1);
   @Inject(optional = true) @Named("hub.heartbeat.partitionsPerHeartbeat")
   private int partitionsPerHeartbeat = 4;

   private final AtomicInteger nextHeartbeatPartition = new AtomicInteger(0);
   private final Timer heartbeatTimer;

   @Inject
   public HubSessionRegistry(
         ClientFactory clientFactory,
         Set<SessionListener> listeners,
         Partitioner partitioner,
         IntraServiceMessageBus intraServiceBus
   ) {
      super(clientFactory, listeners);
      this.partitioner = partitioner;
      this.intraServiceBus = intraServiceBus;
      this.executor = Executors
            .newSingleThreadScheduledExecutor(
                  ThreadPoolBuilder
                     .defaultFactoryBuilder()
                     .setNameFormat("hub-session-heartbeat")
                     .build()
            );
      this.heartbeatTimer = IrisMetrics.metrics("bridge.hub").timer("heartbeat");
   }

   @WarmUp
   public void start() {
      executor.scheduleAtFixedRate(() -> heartbeat(), heartbeatIntervalMs, heartbeatIntervalMs, TimeUnit.MILLISECONDS);
   }

   @PreDestroy
   public void stop() {
      executor.shutdownNow();
   }

   /**
    * A hub that reconnects replaces its old session here, and the old connection used to be left to
    * close on its own. Until it did, the old session stayed authorized for its place and the hub's
    * frames on it were forwarded, so a hub holding two connections kept one acting for the place
    * after the other was revoked (when the hub was deleted, for example). The old session is revoked
    * now. That doesn't touch the new session's connection state: revoke doesn't tell the session
    * listener the hub connected, and the listener ignores the disconnect of a replaced session.
    * Sessions without a valid certificate all share one token, so they don't close each other.
    */
   @Override
   protected void replaced(Session previous, Session current) {
      if(previous instanceof HubSession && !HubClient.UNAUTHENTICATED_HUB_ID.equals(((HubSession) previous).getHubId())) {
         logger.debug("Closing the replaced session of hub [{}]", ((HubSession) previous).getHubId());
         ((HubSession) previous).revoke(HubSession.RevokeCause.REPLACED, CLOSE_REPLACED);
      }
   }

   public void heartbeat() {
      try(Timer.Context timer = heartbeatTimer.time()) {
         Map<PlatformPartition, Set<String>> connectedHubs = new LinkedHashMap<>(2 * partitionsPerHeartbeat);
         int offset = nextHeartbeatPartition.getAndAdd(partitionsPerHeartbeat);
         for(int i=0; i<partitionsPerHeartbeat; i++) {
            connectedHubs.put(
                  partitioner.getPartitionById(Math.floorMod(offset + i, partitioner.getPartitionCount())),
                  new HashSet<>()
            );
         }
         for(Session session: getSessions()) {
            HubSession hs = (HubSession) session;
            // a revoked session can stay registered until its socket closes, but the hub isn't connected
            if(!hs.isRevoked()) {
               accumulate(hs.getPartition(), hs.getHubId(), connectedHubs);
            }
         }
         flush(connectedHubs);
      }
   }

   private void accumulate(@Nullable PlatformPartition partition, String hubId, Map<PlatformPartition, Set<String>> connectedHubs) {
      if(partition == null) {
         return;
      }

      Set<String> hubIds = connectedHubs.get(partition);
      if(hubIds == null) {
         // this partition isn't being collected on this iteration
         return;
      }

      hubIds.add(hubId);
      if(hubIds.size() > batchSize) {
         connectedHubs.put(partition, new HashSet<>());
         sendUpdate(partition, hubIds);
      }
   }

   private void flush(Map<PlatformPartition, Set<String>> connectedHubs) {
      for(Map.Entry<PlatformPartition, Set<String>> partitionAndHubs: connectedHubs.entrySet()) {
         if(!partitionAndHubs.getValue().isEmpty()) {
            sendUpdate(partitionAndHubs.getKey(), partitionAndHubs.getValue());
         }
      }
   }

   private void sendUpdate(PlatformPartition partition, Set<String> hubIds) {
      MessageBody payload =
            HeartbeatMessage
               .builder()
               .withConnectedHubIds(hubIds)
               .build();
      PlatformMessage message =
            PlatformMessage
               .broadcast()
               .from("CLNT:hub-bridge:" + partitioner.getMemberId())
               .withTimeToLive((int) heartbeatIntervalMs)
               .withPayload(payload)
               .create();
      intraServiceBus.send(partition, message);
   }
}

