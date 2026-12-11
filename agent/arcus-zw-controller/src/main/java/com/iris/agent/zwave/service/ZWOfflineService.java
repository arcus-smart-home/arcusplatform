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
package com.iris.agent.zwave.service;

import java.util.Collection;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.iris.agent.zwave.ZWConfig;
import com.iris.agent.zwave.ZWServices;
import com.iris.agent.zwave.node.ZWNode;
import com.iris.agent.zwave.util.ZWScheduler;

//TODO: This should be replaced by ZWave Engine functionality

/**
 * This class handles determining when devices are marked as offline.
 * 
 * It uses the following logic on a cycle:
 * 
 * 1. Iterate through all nodes in the offline check queue and increment each
 * node's strike counter.
 * 
 * 2. Clear the offline check queue and iterate through all nodes in the network
 * except for the controller. If the node hasn't communicated with the hub agent
 * for a period of time greater than the node's offline timeout, then mark the device 
 * offline if it is a wakeup device or place it in the offline check queue if it is 
 * not a wakeup device. That time is measured on a monotonic clock, so a change of
 * the hub's time doesn't count as silence.
 * 
 * 3. Adjust timings based on the size of the queue.
 * 
 * 4. Iterate through the offline check queue and issue a BASIC GET command to
 * each node.
 * 
 * 5. Schedule next cycle. Nothing else starts a cycle, so this happens even when
 * the cycle fails, and a node that fails is skipped rather than ending the cycle.
 * 
 * @author Erik Larson
 */
public class ZWOfflineService {
   private static final Logger logger = LoggerFactory.getLogger(ZWOfflineService.class);

   interface Scheduler {
      void schedule(Runnable task, long delayMs);
   }

   // Queue of nodes that need to be messaged to check for online status.
   private final Queue<ZWNode> offlineCheckQueue = new ConcurrentLinkedQueue<>();
   
   private final Supplier<Collection<ZWNode>> nodes;
   private final IntConsumer basicGet;
   private final Scheduler scheduler;
   // Monotonic: silences are timed on it (ZWNode.getLastHeard)
   private final LongSupplier clock;

   // The minimum time that a device must be silent before being checked.
   private long minimumOfflineTimeout = ZWConfig.getMinimumOfflineTimeoutInSecs() * 1000l;

   public ZWOfflineService() {
      this(() -> ZWServices.INSTANCE.getNetwork().getNodes(),
            nodeId -> ZWServices.INSTANCE.getNetwork().requestBasicGet(nodeId),
            (task, delayMs) -> ZWScheduler.INSTANCE.startProcess(task, delayMs, TimeUnit.MILLISECONDS),
            ZWNode::monotonicMillis);
   }

   ZWOfflineService(Supplier<Collection<ZWNode>> nodes, IntConsumer basicGet, Scheduler scheduler, LongSupplier clock) {
      this.nodes = nodes;
      this.basicGet = basicGet;
      this.scheduler = scheduler;
      this.clock = clock;
   }

   /**
    * Starts the offline checking process. This should only be called as the hub
    * agent is starting. All nodes will be initialized so that their last call 
    * value is equal to the current time if the device was last known to be online. 
    */
   public void start() {
      scheduler.schedule(new ZWOfflineTask(), ZWConfig.getBaseOfflineCheckPeriodInSecs() * 1000l);
      long currentTime = clock.getAsLong();
      long wallTime = System.currentTimeMillis();
      nodes.get().forEach(n -> {
         n.setLastHeard(n.isOnline() ? currentTime : 0l);
         n.setLastCall(n.isOnline() ? wallTime : 0l);
      });
   }
   
   /**
    * Adds a node to the offline check queue.
    * 
    * @param n node to be added
    */
   private void addToOfflineCheckQueue(ZWNode n) {
      if (!offlineCheckQueue.contains(n)) {
         offlineCheckQueue.add(n);
      }
   }

   /**
    * Clears out the offline check queue.
    */
   private void clearOfflineCheckQueue() {
      offlineCheckQueue.clear();
   }
   
   /**
    * Task that performs offline checks. See javadoc for the outer class for
    * a summary of the process.
    * 
    * @author Erik Larson
    */
   private class ZWOfflineTask implements Runnable {

      @Override
      public void run() {
         long nextCheckDelayInMillis = ZWConfig.getBaseOfflineCheckPeriodInSecs() * 1000l;
         try {
            nextCheckDelayInMillis = check();
         } catch (Exception e) {
            logger.error("Z-Wave offline check failed", e);
         } finally {
            // Part Five, Schedule next check; this task is the only thing that keeps it going
            scheduler.schedule(new ZWOfflineTask(), nextCheckDelayInMillis);
         }
      }

      private long check() {
         // Part One, Iterate Through offlineCheckQueue
         offlineCheckQueue.forEach(n -> {
            n.setStrikes(n.getStrikes() + 1);
         });
         
         // Part Two, Iterate Through Nodes
         long currentTime = clock.getAsLong();
         clearOfflineCheckQueue();
         nodes.get().forEach(n -> {
            if (!n.isGateway()) {
               if (n.isOnline()) {
                  long offlineTimeout = Math.max(minimumOfflineTimeout, n.getOfflineTimeout() * 1000l);
                  if ((currentTime - n.getLastHeard()) > offlineTimeout) {
                     if (n.isWakeupDevice()) {
                        markOffline(n);
                     } else {
                        addToOfflineCheckQueue(n);
                     }
                  }
               } else {                  
                  if (!n.isWakeupDevice()) {
                     addToOfflineCheckQueue(n);
                  }
               }
            }
         });
         
         // Part Three, Use offlineCheckQueue to adapt behavior
         int queueSize = offlineCheckQueue.size();
         long nextCheckDelayInMillis = (ZWConfig.getBaseOfflineCheckPeriodInSecs() * 1000)
               + Math.max(0, (queueSize - ZWConfig.getIncreaseFloor()) * ZWConfig.getMeteringIncreaseInMillis());
         minimumOfflineTimeout = (ZWConfig.getMinimumOfflineTimeoutInSecs() * 1000) 
               + (queueSize - ZWConfig.getIncreaseFloor()) * ZWConfig.getMinimumOfflineTimeoutIncreaseInMillis();
         long messageSendingDelay = ZWConfig.getOfflineCheckPollingDelayInMillis() 
               + (queueSize - ZWConfig.getIncreaseFloor()) * ZWConfig.getOfflinePollingDelayIncreaseInMillis();

         
         // Part Four, Issue Basic Gets
         offlineCheckQueue.forEach((n) -> {
           if (n.getStrikes() > ZWConfig.getNumberOfStrikesBeforeDeviceGoesOffline()) {
              markOffline(n);
           }
           try {
              basicGet.accept(n.getNodeId());
           } catch (Exception e) {
              logger.warn("Could not send an offline check to Z-Wave node {}", n.getNodeId(), e);
           }
           try {
              Thread.sleep(messageSendingDelay);
           } catch (InterruptedException e) {
              // Nothing to do
           }
         });
         
         // TODO: Send Offline/Online Events when changing state.
         return nextCheckDelayInMillis;
      }

      /**
       * Marks a node offline. Telling the platform happens on this thread, and
       * a node removed meanwhile or a failed send must not stop the others. A
       * node that fails stays online, so the next check tries it again.
       */
      private void markOffline(ZWNode n) {
         try {
            n.setOnline(false);
         } catch (Exception e) {
            logger.warn("Could not mark Z-Wave node {} offline", n.getNodeId(), e);
         }
      }
   }
}

