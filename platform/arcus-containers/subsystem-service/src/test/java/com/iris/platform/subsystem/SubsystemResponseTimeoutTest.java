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
package com.iris.platform.subsystem;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.easymock.Capture;
import org.easymock.CaptureType;
import org.easymock.EasyMock;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.MoreExecutors;
import com.iris.common.subsystem.Subsystem;
import com.iris.common.subsystem.SubsystemContext.ResponseAction;
import com.iris.common.subsystem.SubsystemExecutor;
import com.iris.common.subsystem.event.SubsystemResponseEvent;
import com.iris.core.messaging.SingleThreadDispatcher;
import com.iris.core.platform.PlatformDispatcherFactory;
import com.iris.core.platform.PlatformMessageBus;
import com.iris.messages.MessageBody;
import com.iris.messages.address.Address;
import com.iris.messages.capability.AlarmSubsystemCapability;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.ClasspathDefinitionRegistry;
import com.iris.messages.capability.PairingSubsystemCapability;
import com.iris.messages.capability.SubsystemCapability;
import com.iris.messages.context.PlaceContext;
import com.iris.messages.context.SimplePlaceContext;
import com.iris.messages.event.AddressableEvent;
import com.iris.messages.event.ScheduledEvent;
import com.iris.messages.model.subs.AlarmSubsystemModel;
import com.iris.messages.model.subs.SubsystemModel;
import com.iris.platform.model.ModelEntity;
import com.iris.platform.subsystem.handler.ListActivityIntervalHandler;
import com.iris.platform.subsystem.handler.ListDetailedActivityHandler;
import com.iris.platform.subsystem.handler.ListHistoryEntriesHandler;
import com.iris.platform.subsystem.handler.ListSubsystemsRequestHandler;
import com.iris.platform.subsystem.handler.ReloadRequestHandler;
import com.iris.platform.subsystem.handler.SubsystemRequestHandler;
import com.iris.platform.subsystem.impl.PlatformSubsystemContext;
import com.iris.platform.subsystem.impl.PlatformSubsystemExecutor;
import com.iris.platform.subsystem.impl.PlatformSubsystemModelStore;
import com.iris.platform.subsystem.resolver.SubsystemExecutorResolver;
import com.iris.util.IrisCorrelator;

import io.netty.util.Timeout;
import io.netty.util.Timer;
import io.netty.util.TimerTask;

/**
 * A request a subsystem sends with sendAndExpectResponse that gets no answer has to come back to
 * that subsystem as a timeout, even when the request went to a hub, whose address has no place in it.
 */
public class SubsystemResponseTimeoutTest {
   private static final Logger logger = LoggerFactory.getLogger(SubsystemResponseTimeoutTest.class);
   private static final Address HUB = Address.hubService("ABC-1234", "hub");

   private final UUID placeId = UUID.randomUUID();
   private final UUID accountId = UUID.randomUUID();

   private ManualTimer timer;
   private IrisCorrelator<ResponseAction<?>> correlator;
   private PlatformMessageBus bus;
   private SubsystemRegistry registry;
   private SubsystemServiceImpl service;

   @Before
   public void setUp() {
      timer = new ManualTimer();
      correlator = new IrisCorrelator<>(timer);
      bus = EasyMock.createNiceMock(PlatformMessageBus.class);
      registry = EasyMock.createMock(SubsystemRegistry.class);
      EasyMock.replay(bus);
      service = new SubsystemServiceImpl(
            bus,
            // run the hand-off to the service's pool on the calling thread
            MoreExecutors.newDirectExecutorService(),
            null,
            registry,
            new PlatformDispatcherFactory(ClasspathDefinitionRegistry.instance(), bus),
            new SubsystemExecutorResolver(registry),
            new ListSubsystemsRequestHandler(),
            new ListActivityIntervalHandler(null, null),
            new ListDetailedActivityHandler(null, null),
            new ListHistoryEntriesHandler(null, null),
            new ReloadRequestHandler(registry),
            new SubsystemRequestHandler(registry)
      );
   }

   @Test
   public void testHubRequestTimeoutReachesTheSubsystem() throws Exception {
      PlaceContext root = new SimplePlaceContext(placeId, "general", accountId, logger, new PlatformSubsystemModelStore());
      PlatformSubsystemContext<AlarmSubsystemModel> context = createContext(root, placeId, AlarmSubsystemCapability.NAMESPACE, AlarmSubsystemModel.class);

      @SuppressWarnings("unchecked")
      Subsystem<AlarmSubsystemModel> subsystem = EasyMock.createMock(Subsystem.class);
      EasyMock.expect(subsystem.getNamespace()).andReturn(AlarmSubsystemCapability.NAMESPACE).anyTimes();
      Capture<AddressableEvent> events = Capture.newInstance(CaptureType.ALL);
      subsystem.onEvent(EasyMock.capture(events), EasyMock.same(context));
      EasyMock.expectLastCall().anyTimes();

      SubsystemFactory factory = EasyMock.createMock(SubsystemFactory.class);
      EasyMock.expect(factory.createContext(EasyMock.same(subsystem), EasyMock.anyObject(), EasyMock.same(root))).andReturn(context);
      EasyMock.replay(subsystem, factory);
      PlatformSubsystemExecutor executor = new PlatformSubsystemExecutor(bus, correlator, factory, root, Collections.<Subsystem<?>>singletonList(subsystem), 10);

      EasyMock.expect(registry.loadByPlace(placeId)).andReturn(Optional.of(executor));
      EasyMock.replay(registry);

      @SuppressWarnings("unchecked")
      ResponseAction<AlarmSubsystemModel> action = EasyMock.createMock(ResponseAction.class);
      context.sendAndExpectResponse(HUB, MessageBody.ping(), 30, TimeUnit.SECONDS, action);
      timer.fireAll();

      EasyMock.verify(registry);
      SubsystemResponseEvent timeout = onlyResponseEvent(events.getValues());
      assertTrue(timeout.isTimeout());
      assertEquals(Address.platformService(placeId, AlarmSubsystemCapability.NAMESPACE), timeout.getAddress());
      assertSame(action, timeout.getAction());
   }

   @Test
   public void testTimeoutCarriesTheSubsystemAddressNotTheDestination() throws Exception {
      PlaceContext root = new SimplePlaceContext(placeId, "general", accountId, logger, new PlatformSubsystemModelStore());
      PlatformSubsystemContext<SubsystemModel> context = createContext(root, placeId, PairingSubsystemCapability.NAMESPACE, SubsystemModel.class);
      SubsystemExecutor executor = EasyMock.createMock(SubsystemExecutor.class);
      Capture<SubsystemResponseEvent> delivered = Capture.newInstance();
      executor.onSubystemResponse(EasyMock.capture(delivered));
      EasyMock.expectLastCall();
      EasyMock.expect(registry.loadByPlace(placeId)).andReturn(Optional.of(executor));
      EasyMock.replay(executor, registry);

      @SuppressWarnings("unchecked")
      ResponseAction<SubsystemModel> action = EasyMock.createMock(ResponseAction.class);
      context.sendAndExpectResponse(HUB, MessageBody.ping(), 30, TimeUnit.SECONDS, action);
      timer.fireAll();

      EasyMock.verify(executor, registry);
      assertEquals(Address.platformService(placeId, PairingSubsystemCapability.NAMESPACE), delivered.getValue().getAddress());
      assertTrue(delivered.getValue().isTimeout());
      assertSame(action, delivered.getValue().getAction());
   }

   @Test
   public void testTimeoutForAPlaceWithAFullQueueIsDroppedInItsOwnTask() throws Exception {
      Address subsystem = Address.platformService(placeId, AlarmSubsystemCapability.NAMESPACE);
      try(FullPlace place = new FullPlace(subsystem)) {
         SubsystemExecutor executor = EasyMock.createMock(SubsystemExecutor.class);
         executor.onSubystemResponse(EasyMock.anyObject());
         EasyMock.expectLastCall().andAnswer(place::offer);
         EasyMock.expect(registry.loadByPlace(placeId)).andReturn(Optional.of(executor));
         EasyMock.replay(executor, registry);

         // The place's queue throws IllegalStateException("Internal queue at capacity!"), which mustn't
         // escape: on the real pool it would end the task in the pool's worker instead of being logged here.
         service.onEvent(SubsystemResponseEvent.timeout(subsystem, null));

         EasyMock.verify(executor, registry);
         assertEquals("the place ran what it had queued, without the timeout", place.queued(), place.drain());
      }
   }

   @Test
   public void testScheduledEventForAPlaceWithAFullQueueIsDroppedInItsOwnTask() throws Exception {
      Address subsystem = Address.platformService(placeId, AlarmSubsystemCapability.NAMESPACE);
      try(FullPlace place = new FullPlace(subsystem)) {
         SubsystemExecutor executor = EasyMock.createMock(SubsystemExecutor.class);
         executor.onScheduledEvent(EasyMock.anyObject());
         EasyMock.expectLastCall().andAnswer(place::offer);
         EasyMock.expect(registry.loadByPlace(placeId)).andReturn(Optional.of(executor));
         EasyMock.replay(executor, registry);

         // as above, the full queue's exception stays in this task
         service.onEvent(new ScheduledEvent(subsystem, System.currentTimeMillis()));

         EasyMock.verify(executor, registry);
         assertEquals("the place ran what it had queued, without the scheduled event", place.queued(), place.drain());
      }
   }

   @Test
   public void testEventWithoutAPlaceIsDropped() {
      EasyMock.replay(registry);

      service.onEvent(SubsystemResponseEvent.timeout(HUB, null));
      service.onEvent(new ScheduledEvent(Address.platformDriverAddress(UUID.randomUUID()), System.currentTimeMillis()));

      // nothing is looked up for an address that isn't a subsystem at a place
      EasyMock.verify(registry);
   }

   @Test
   public void testScheduledEventIsDeliveredWithoutAnError() {
      SubsystemExecutor executor = EasyMock.createMock(SubsystemExecutor.class);
      Capture<ScheduledEvent> delivered = Capture.newInstance();
      executor.onScheduledEvent(EasyMock.capture(delivered));
      EasyMock.expectLastCall();
      EasyMock.expect(registry.loadByPlace(placeId)).andReturn(Optional.of(executor));
      EasyMock.replay(executor, registry);

      ScheduledEvent event = new ScheduledEvent(Address.platformService(placeId, AlarmSubsystemCapability.NAMESPACE), System.currentTimeMillis());
      // used to throw IllegalArgumentException after handing the event off, every time
      service.onEvent(event);

      EasyMock.verify(executor, registry);
      assertSame(event, delivered.getValue());
   }

   private SubsystemResponseEvent onlyResponseEvent(List<AddressableEvent> events) {
      SubsystemResponseEvent found = null;
      for(AddressableEvent event: events) {
         if(event instanceof SubsystemResponseEvent) {
            assertEquals("more than one response event", null, found);
            found = (SubsystemResponseEvent) event;
         }
      }
      assertTrue("no response event reached the subsystem", found != null);
      return found;
   }

   private <M extends SubsystemModel> PlatformSubsystemContext<M> createContext(PlaceContext root, UUID place, String namespace, Class<M> type) throws Exception {
      Address address = Address.platformService(place, namespace);
      ModelEntity entity = new ModelEntity(
            ImmutableMap.of(
                  Capability.ATTR_ID, namespace + ":" + place,
                  Capability.ATTR_TYPE, SubsystemCapability.NAMESPACE,
                  Capability.ATTR_ADDRESS, address.getRepresentation(),
                  Capability.ATTR_CAPS, ImmutableSet.of(Capability.NAMESPACE, SubsystemCapability.NAMESPACE, namespace),
                  SubsystemCapability.ATTR_PLACE, place.toString()
            )
      );
      entity.setCreated(new Date());
      entity.setModified(new Date());
      return PlatformSubsystemContext
            .builder()
            .withPlaceId(place)
            .withPopulation("general")
            .withAccountId(accountId)
            .withLogger(logger)
            .withModels(root.models())
            .withPlatformBus(bus)
            .withCorrelator(correlator)
            .withScheduledEventListener(service)
            .build(type, entity);
   }

   /**
    * A place's event queue, the SingleThreadDispatcher that PlatformSubsystemExecutor hands events to,
    * with no room left: its event loop is busy on another thread and one more event waits behind it,
    * so anything else handed to it throws IllegalStateException("Internal queue at capacity!").
    */
   private static class FullPlace implements AutoCloseable {
      private final CountDownLatch busy = new CountDownLatch(1);
      private final CountDownLatch release = new CountDownLatch(1);
      private final List<AddressableEvent> dispatched = Collections.synchronizedList(new ArrayList<>());
      private final SingleThreadDispatcher<AddressableEvent> queue = new SingleThreadDispatcher<>(this::dispatch, 1);
      private final List<AddressableEvent> queued;
      private final Thread loop;

      FullPlace(Address subsystem) throws InterruptedException {
         ScheduledEvent running = new ScheduledEvent(subsystem, 1);
         ScheduledEvent waiting = new ScheduledEvent(subsystem, 2);
         queued = Arrays.asList(running, waiting);
         loop = new Thread(() -> queue.dispatchOrQueue(running), "busy-place");
         loop.start();
         assertTrue("the place's event loop never started", busy.await(10, TimeUnit.SECONDS));
         assertFalse("the second event should wait behind the first", queue.dispatchOrQueue(waiting));
      }

      /** Answers the mock executor by handing its event to the queue, as PlatformSubsystemExecutor does. */
      Object offer() {
         queue.dispatchOrQueue((AddressableEvent) EasyMock.getCurrentArguments()[0]);
         return null;
      }

      List<AddressableEvent> queued() {
         return queued;
      }

      /** Lets the event loop finish, and returns everything it ran. */
      List<AddressableEvent> drain() throws InterruptedException {
         release.countDown();
         loop.join(TimeUnit.SECONDS.toMillis(10));
         assertFalse("the place's event loop never finished", loop.isAlive());
         return new ArrayList<>(dispatched);
      }

      @Override
      public void close() {
         release.countDown();
      }

      private void dispatch(AddressableEvent event) {
         dispatched.add(event);
         if(busy.getCount() > 0) {
            busy.countDown();
            try {
               release.await(10, TimeUnit.SECONDS);
            }
            catch(InterruptedException e) {
               Thread.currentThread().interrupt();
            }
         }
      }
   }

   /** Holds timer tasks until the test fires them. */
   private static class ManualTimer implements Timer {
      private final List<TimerTask> tasks = new ArrayList<>();

      @Override
      public Timeout newTimeout(TimerTask task, long delay, TimeUnit unit) {
         tasks.add(task);
         return null;
      }

      @Override
      public Set<Timeout> stop() {
         return Collections.emptySet();
      }

      void fireAll() throws Exception {
         List<TimerTask> due = new ArrayList<>(tasks);
         tasks.clear();
         for(TimerTask task: due) {
            task.run(null);
         }
      }
   }
}
