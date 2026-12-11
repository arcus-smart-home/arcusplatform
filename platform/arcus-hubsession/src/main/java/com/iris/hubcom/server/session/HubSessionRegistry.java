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

   public void heartbeat() {
      try(Timer.Context timer = heartbeatTimer.time()) {
         Map<PlatformPartition, Batch> connectedHubs = new LinkedHashMap<>(2 * partitionsPerHeartbeat);
         int offset = nextHeartbeatPartition.getAndAdd(partitionsPerHeartbeat);
         for(int i=0; i<partitionsPerHeartbeat; i++) {
            connectedHubs.put(
                  partitioner.getPartitionById(Math.floorMod(offset + i, partitioner.getPartitionCount())),
                  new Batch()
            );
         }
         for(Session session: getSessions()) {
            HubSession hs = (HubSession) session;
            accumulate(hs.getPartition(), hs.getHubId(), hs.getState() == HubSession.State.AUTHORIZED, connectedHubs);
         }
         flush(connectedHubs);
      }
   }

   private void accumulate(@Nullable PlatformPartition partition, String hubId, boolean authorized, Map<PlatformPartition, Batch> connectedHubs) {
      if(partition == null) {
         return;
      }

      Batch batch = connectedHubs.get(partition);
      if(batch == null) {
         // this partition isn't being collected on this iteration
         return;
      }

      batch.add(hubId, authorized);
      if(batch.connected.size() > batchSize) {
         connectedHubs.put(partition, new Batch());
         sendUpdate(partition, batch);
      }
   }

   private void flush(Map<PlatformPartition, Batch> connectedHubs) {
      for(Map.Entry<PlatformPartition, Batch> partitionAndHubs: connectedHubs.entrySet()) {
         if(!partitionAndHubs.getValue().connected.isEmpty()) {
            sendUpdate(partitionAndHubs.getKey(), partitionAndHubs.getValue());
         }
      }
   }

   /**
    * The hubs of one heartbeat message. A hub goes into both sets at once and the
    * sets are sent and replaced together, so an authorized hub is always among the
    * connected hubs of the same message.
    */
   private static final class Batch {
      final Set<String> connected = new HashSet<>();
      final Set<String> authorized = new HashSet<>();

      void add(String hubId, boolean isAuthorized) {
         connected.add(hubId);
         if(isAuthorized) {
            authorized.add(hubId);
         }
      }
   }

   private void sendUpdate(PlatformPartition partition, Batch batch) {
      MessageBody payload =
            HeartbeatMessage
               .builder()
               .withConnectedHubIds(batch.connected)
               // lets platform-services repair an authorized hub that isn't stored as ONLINE
               .withAuthorizedHubIds(batch.authorized)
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

