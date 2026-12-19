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
package com.iris.platform.alarm.notification.calltree;

import com.google.common.base.Preconditions;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.iris.core.platform.PlatformMessageBus;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.NotificationCapability;
import com.iris.messages.type.CallTreeEntry;
import com.iris.platform.alarm.notification.strategy.NotificationConstants;
import com.iris.population.PlacePopulationCacheManager;
import com.iris.util.LoggingUncaughtExceptionHandler;
import io.netty.util.HashedWheelTimer;
import io.netty.util.Timeout;
import io.netty.util.TimerTask;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

@Singleton
public class CallTreeExecutor {

   private static final Logger logger = LoggerFactory.getLogger(CallTreeExecutor.class);

   private final PlatformMessageBus bus;
   private final ConcurrentMap<SequentialCallTaskKey, SequentialCallTask> sequentialTasks = new ConcurrentHashMap<>();
   private final HashedWheelTimer sequentialTimer = new HashedWheelTimer(new ThreadFactoryBuilder()
      .setDaemon(true)
      .setNameFormat("calltree-sequential-%d")
      .setUncaughtExceptionHandler(new LoggingUncaughtExceptionHandler(logger))
      .build()
   );
   private final PlacePopulationCacheManager populationCacheMgr;

   @Inject
   public CallTreeExecutor(PlatformMessageBus bus, PlacePopulationCacheManager populationCacheMgr) {
      this.bus = bus;
      this.populationCacheMgr = populationCacheMgr;
   }

   public void startSequential(CallTreeContext context) {
      Preconditions.checkArgument(context.getSequentialDelaySecs() > 0, "sequential delay must be greater than 0 seconds");
      SequentialCallTaskKey key = new SequentialCallTaskKey(context.getIncidentAddress(), context.getMsgKey());
      SequentialCallTask task = new SequentialCallTask(key, context);
      SequentialCallTask existing = sequentialTasks.putIfAbsent(key, task);
      if(existing != null) {
         logger.debug("{}:  ignoring request to start sequential call tree already in progress", key);
         return;
      }
      sequentialTimer.newTimeout(task, 0, TimeUnit.MILLISECONDS);
   }

   public void stopSequential(Address incidentAddress, String msgKey) {
      SequentialCallTaskKey key = new SequentialCallTaskKey(incidentAddress, msgKey);
      SequentialCallTask task = sequentialTasks.remove(key);
      if(task != null) {
         task.cancel();
      }
   }

   /**
    * Stops every sequential call tree running for the incident, whatever message it is sending.
    */
   public void stopSequential(Address incidentAddress) {
      for(SequentialCallTaskKey key: sequentialTasks.keySet()) {
         if(key.incidentAddress != null && key.incidentAddress.equals(incidentAddress)) {
            SequentialCallTask task = sequentialTasks.remove(key);
            if(task != null) {
               logger.debug("{}: stopping sequential call tree", key);
               task.cancel();
            }
         }
      }
   }

   public void notifyParallel(CallTreeContext context) {
      List<CallTreeEntry> entries = context.getCallTree();
      for(int position = 0; position < entries.size(); position++) {
         if(Boolean.TRUE.equals(entries.get(position).getEnabled())) {
            int entryPosition = position;
            ListenableFuture<Void> sent = tryNotify(context, entries.get(position), position);
            if(sent != null) {
               onSendFailure(sent, e -> logSendFailure(context, entryPosition, e));
            }
         }
      }
   }

   public void notifyOwner(CallTreeContext context) {
      // logged rather than thrown, so the incident's other alerts are still notified
      ListenableFuture<Void> sent = tryNotify(context, context.getCallTree().get(0), 0);
      if(sent != null) {
         onSendFailure(sent, e -> logSendFailure(context, 0, e));
      }
   }

   private ListenableFuture<Void> notifyPerson(CallTreeContext context, String address) {
      return notifyPerson(context, Address.fromString(address));
   }

   /**
    * Sends the notify request for one entry of the tree. An entry whose request cannot be built, such as one
    * with a malformed address or an address without an id, is logged and skipped so the rest of the tree is
    * still called.
    *
    * @return the send, which may have failed, or null if the request could not be built
    */
   private ListenableFuture<Void> tryNotify(CallTreeContext context, CallTreeEntry entry, int position) {
      try {
         return notifyPerson(context, entry.getPerson());
      }
      catch(RuntimeException e) {
         // The exception can quote the entry, which may hold a person's details, so only its type is logged here.
         logger.error("{}-{}: could not notify call tree entry {} ({}), moving on to the next entry",
               context.getIncidentAddress().getRepresentation(), context.getMsgKey(), position + 1, e.getClass().getName());
         logger.debug("Call tree entry {} for incident [{}] failed", position + 1, context.getIncidentAddress().getRepresentation(), e);
         return null;
      }
   }

   /**
    * Runs the callback if the send failed. KafkaMessageBus reports a message it could not hand to Kafka
    * through the future it returns, rather than by throwing, and that future is already complete when send
    * returns, so the callback runs straight away. A future that completes later, which the bus interface
    * allows, is handled the same way.
    */
   private static void onSendFailure(ListenableFuture<Void> sent, Consumer<Throwable> callback) {
      sent.addListener(() -> {
         try {
            Futures.getDone(sent);
         }
         catch(ExecutionException e) {
            callback.accept(e.getCause());
         }
         catch(CancellationException e) {
            callback.accept(e);
         }
      }, MoreExecutors.directExecutor());
   }

   private static void logSendFailure(CallTreeContext context, int position, Throwable cause) {
      // as for an entry that cannot be notified, the cause's message can quote the request, so only its type is logged
      logger.error("{}-{}: the notification for call tree entry {} could not be sent ({}), so nobody was called",
            context.getIncidentAddress().getRepresentation(), context.getMsgKey(), position + 1, cause == null ? null : cause.getClass().getName());
      logger.debug("Sending the notification for call tree entry {} for incident [{}] failed", position + 1, context.getIncidentAddress().getRepresentation(), cause);
   }

   private ListenableFuture<Void> notifyPerson(CallTreeContext context, Address personAddress) {
      // An address with no id, such as SERV:person:, parses to the all-zero id, and the notification would go to
      // nobody while a sequential tree waited out this entry's slot.
      Object personId = personAddress.getId();
      Preconditions.checkArgument(personId instanceof UUID && !Address.ZERO_UUID.equals(personId), "call tree entry has no person id");
      NotificationCapability.NotifyRequest.Builder builder = NotificationCapability.NotifyRequest.builder()
            .withMsgKey(context.getMsgKey())
            .withPlaceId(context.getPlaceId().toString())
            .withPersonId(personId.toString())
            .withPriority(context.getPriority());

      if(!context.getParams().isEmpty()) {
         builder.withMsgParams(context.getParams());
      }

      MessageBody body = builder.build();
      PlatformMessage message =  PlatformMessage.builder()
            .from(NotificationConstants.ALARMSERVICE_ADDRESS)
            .to(NotificationConstants.NOTIFICATIONSERVICE_ADDRESS)
            .withPlaceId(context.getPlaceId())
            .withPopulation(populationCacheMgr.getPopulationByPlaceId(context.getPlaceId()))
            .withActor(NotificationConstants.ALARMSERVICE_ADDRESS)
            .withPayload(body)
            .create();

      return bus.send(message);
   }

   private class SequentialCallTaskKey {
      private final Address incidentAddress;
      private final String msgKey;

      SequentialCallTaskKey(Address incidentAddress, String msgKey) {
         this.incidentAddress = incidentAddress;
         this.msgKey = msgKey;
      }

      @Override
      public boolean equals(Object o) {
         if (this == o) return true;
         if (o == null || getClass() != o.getClass()) return false;

         SequentialCallTaskKey that = (SequentialCallTaskKey) o;

         if (incidentAddress != null ? !incidentAddress.equals(that.incidentAddress) : that.incidentAddress != null)
            return false;
         return msgKey != null ? msgKey.equals(that.msgKey) : that.msgKey == null;

      }

      @Override
      public int hashCode() {
         int result = incidentAddress != null ? incidentAddress.hashCode() : 0;
         result = 31 * result + (msgKey != null ? msgKey.hashCode() : 0);
         return result;
      }

      @Override
      public String toString() {
         return incidentAddress.getRepresentation() + "-" + msgKey;
      }
   }

   /** An entry of a sequential tree whose notification was handed to the bus, and the send. */
   private static final class Notified {
      final int position;
      final ListenableFuture<Void> sent;

      Notified(int position, ListenableFuture<Void> sent) {
         this.position = position;
         this.sent = sent;
      }
   }

   private class SequentialCallTask implements TimerTask {

      private final SequentialCallTaskKey key;
      private final CallTreeContext context;
      private volatile boolean cancelled = false;
      private volatile int index = 0;
      private volatile Timeout nextTimeout = null;

      SequentialCallTask(SequentialCallTaskKey key, CallTreeContext context) {
         this.key = key;
         this.context = context;
      }

      @Override
      public void run(Timeout timeout) throws Exception {
         if(cancelled) {
            logger.debug("{}: sequential call tree stopping because it has been cancelled", key);
            sequentialTasks.remove(key, this);
            return;
         }
         boolean scheduled = false;
         try {
            Notified notified = notifyNext();
            if(notified != null) {
               Timeout slot = sequentialTimer.newTimeout(this, context.getSequentialDelaySecs(), TimeUnit.SECONDS);
               this.nextTimeout = slot;
               scheduled = true;
               // added only now, so a send that has already failed finds this entry's slot to cut short
               onSendFailure(notified.sent, e -> sendFailed(notified.position, slot, e));
            } else {
               logger.debug("{}: sequential call tree terminated with no additional people to call", key);
            }
         }
         finally {
            if(!scheduled) {
               // However the tree ended, the next alarm for this incident must be able to start it again,
               // and a tree started since then must not be removed.
               sequentialTasks.remove(key, this);
            }
         }
      }

      /**
       * Notifies the next enabled entry whose request can be built. An entry that fails is skipped straight
       * away, since nobody was called and there is nothing to wait for.
       *
       * @return the entry notified, or null once there is nobody left to call
       */
      private Notified notifyNext() {
         List<CallTreeEntry> entries = context.getCallTree();
         while(index < entries.size()) {
            int position = index++;
            CallTreeEntry entry = entries.get(position);
            if(Boolean.TRUE.equals(entry.getEnabled())) {
               ListenableFuture<Void> sent = tryNotify(context, entry, position);
               if(sent != null) {
                  return new Notified(position, sent);
               }
            }
         }
         return null;
      }

      /**
       * The notification for an entry never left this service, such as when Kafka is down, so nobody is
       * being called. The next entry is called now rather than when this entry's slot runs out.
       */
      private void sendFailed(int position, Timeout slot, Throwable cause) {
         logSendFailure(context, position, cause);
         // false if the slot has already run out, or the tree was stopped and the slot cancelled with it
         if(slot.cancel()) {
            logger.debug("{}: moving on to the next entry now", key);
            this.nextTimeout = sequentialTimer.newTimeout(this, 0, TimeUnit.MILLISECONDS);
         }
      }

      void cancel() {
         if(cancelled) {
            return;
         }
         cancelled = true;
         if(this.nextTimeout != null && !this.nextTimeout.isCancelled()) {
            this.nextTimeout.cancel();
         }
      }
   }
}

