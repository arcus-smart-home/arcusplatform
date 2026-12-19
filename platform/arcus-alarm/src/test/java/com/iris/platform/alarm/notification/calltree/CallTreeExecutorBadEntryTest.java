/*
 * Copyright 2026 Arcus Project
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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.easymock.EasyMock;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.iris.core.messaging.memory.InMemoryPlatformMessageBus;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.NotificationCapability;
import com.iris.messages.capability.PersonCapability;
import com.iris.messages.type.CallTreeEntry;
import com.iris.messages.type.Population;
import com.iris.population.PlacePopulationCacheManager;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * One entry that cannot be notified must not end the call tree, or leave it unable to start again.
 */
public class CallTreeExecutorBadEntryTest {
   private static final UUID PLACE_ID = UUID.randomUUID();
   private static final Address INCIDENT_ADDRESS = Address.platformService(UUID.randomUUID(), "incident");
   private static final String MSG_KEY = "alarm.security.triggered";
   private static final String MALFORMED = "not-an-address";
   // parses, but as the person service rather than a person, so it has no id
   private static final String NO_ID = "SERV:person:";
   // long enough that a test only passes if a failed entry's slot is cut short
   private static final int LONG_DELAY_SECS = 60;

   /** The in-memory bus, except that a send to a chosen person fails the way the Kafka bus reports it. */
   private static class FailingBus extends InMemoryPlatformMessageBus {
      final Map<String, Supplier<ListenableFuture<Void>>> sends = new ConcurrentHashMap<>();

      @Override
      public ListenableFuture<Void> send(PlatformMessage message) {
         Supplier<ListenableFuture<Void>> send = sends.get(NotificationCapability.NotifyRequest.getPersonId(message.getValue()));
         return send != null ? send.get() : super.send(message);
      }
   }

   private final Logger logger = (Logger) LoggerFactory.getLogger(CallTreeExecutor.class);
   private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
   private FailingBus bus;
   private PlacePopulationCacheManager populations;
   private CallTreeExecutor executor;

   @Before
   public void setUp() {
      logged.start();
      logger.addAppender(logged);
      bus = new FailingBus();
      bus.setTimeoutMs(3000);
      populations = EasyMock.createMock(PlacePopulationCacheManager.class);
      executor = new CallTreeExecutor(bus, populations);
   }

   @After
   public void tearDown() {
      logger.detachAppender(logged);
   }

   private void populationsAnswer() {
      EasyMock.expect(populations.getPopulationByPlaceId(EasyMock.anyObject(UUID.class))).andReturn(Population.NAME_GENERAL).anyTimes();
      EasyMock.replay(populations);
   }

   private static CallTreeEntry person(UUID personId) {
      return entry(Address.platformService(personId, PersonCapability.NAMESPACE).getRepresentation());
   }

   private static CallTreeEntry entry(String person) {
      CallTreeEntry entry = new CallTreeEntry();
      entry.setPerson(person);
      entry.setEnabled(true);
      return entry;
   }

   private static CallTreeContext context(CallTreeEntry... entries) {
      return context(1, entries);
   }

   private static CallTreeContext context(int sequentialDelaySecs, CallTreeEntry... entries) {
      return CallTreeContext.builder()
            .withPlaceId(PLACE_ID)
            .withIncidentAddress(INCIDENT_ADDRESS)
            .withMsgKey(MSG_KEY)
            .withPriority(NotificationCapability.NotifyRequest.PRIORITY_CRITICAL)
            .addCallTreeEntries(ImmutableList.copyOf(entries))
            .withSequentialDelaySecs(sequentialDelaySecs)
            .build();
   }

   // what the Kafka bus returns when it cannot hand the message to the producer
   private void sendFails(UUID personId) {
      bus.sends.put(personId.toString(), () -> Futures.immediateFailedFuture(new IllegalStateException("Kafka unavailable")));
   }

   private SettableFuture<Void> sendPending(UUID personId) {
      SettableFuture<Void> send = SettableFuture.create();
      bus.sends.put(personId.toString(), () -> send);
      return send;
   }

   private String nextPersonCalled() throws Exception {
      PlatformMessage message = bus.take();
      assertEquals(NotificationCapability.NotifyRequest.NAME, message.getMessageType());
      return NotificationCapability.NotifyRequest.getPersonId(message.getValue());
   }

   private void assertNoMoreCalls() throws InterruptedException {
      try {
         PlatformMessage message = bus.take();
         fail("no one else should be called, but got " + message);
      }
      catch(TimeoutException expected) {
      }
   }

   private void assertBadEntryLogged() {
      assertBadEntryLogged(MALFORMED);
   }

   private void assertBadEntryLogged(String entry) {
      List<ILoggingEvent> errors = logged.list.stream().filter(e -> e.getLevel() == Level.ERROR).collect(Collectors.toList());
      assertFalse("expected an error for the bad entry", errors.isEmpty());
      for(ILoggingEvent error : errors) {
         assertTrue(error.getFormattedMessage(), error.getFormattedMessage().contains(INCIDENT_ADDRESS.getRepresentation()));
         assertFalse("the entry itself is not logged: " + error.getFormattedMessage(), error.getFormattedMessage().contains(entry));
         assertEquals("no stack trace quoting the entry", null, error.getThrowableProxy());
      }
   }

   @Test
   public void theSequentialTreeCarriesOnPastAMalformedEntry() throws Exception {
      populationsAnswer();
      UUID first = UUID.randomUUID();
      UUID third = UUID.randomUUID();

      executor.startSequential(context(person(first), entry(MALFORMED), person(third)));

      assertEquals(first.toString(), nextPersonCalled());
      assertEquals(third.toString(), nextPersonCalled());
      assertNoMoreCalls();
      assertBadEntryLogged();
   }

   @Test
   public void theSequentialTreeCarriesOnPastAnEntryWithNoId() throws Exception {
      populationsAnswer();
      UUID second = UUID.randomUUID();

      executor.startSequential(context(LONG_DELAY_SECS, entry(NO_ID), person(second)));

      assertEquals(second.toString(), nextPersonCalled());
      assertNoMoreCalls();
      assertBadEntryLogged(NO_ID);
   }

   // with Kafka down nobody is called, so the next person must not wait out the slot first
   @Test
   public void theSequentialTreeMovesOnAtOnceWhenASendFails() throws Exception {
      populationsAnswer();
      UUID first = UUID.randomUUID();
      UUID second = UUID.randomUUID();
      sendFails(first);

      executor.startSequential(context(LONG_DELAY_SECS, person(first), person(second)));

      assertEquals(second.toString(), nextPersonCalled());
      assertNoMoreCalls();
      assertBadEntryLogged(first.toString());
   }

   // KafkaMessageBus's future is already complete when send returns, but the bus interface allows a later one
   @Test
   public void theSequentialTreeMovesOnWhenASendFailsLater() throws Exception {
      populationsAnswer();
      UUID first = UUID.randomUUID();
      UUID second = UUID.randomUUID();
      SettableFuture<Void> send = sendPending(first);

      executor.startSequential(context(LONG_DELAY_SECS, person(first), person(second)));
      assertNoMoreCalls(); // waiting on the first person's slot
      send.setException(new IllegalStateException("Kafka unavailable"));

      assertEquals(second.toString(), nextPersonCalled());
      assertBadEntryLogged(first.toString());
   }

   // a send that fails after the incident was cancelled must not start calling again
   @Test
   public void aStoppedTreeStaysStoppedWhenASendFailsLater() throws Exception {
      populationsAnswer();
      UUID first = UUID.randomUUID();
      SettableFuture<Void> send = sendPending(first);

      executor.startSequential(context(LONG_DELAY_SECS, person(first), person(UUID.randomUUID())));
      assertNoMoreCalls();
      executor.stopSequential(INCIDENT_ADDRESS);
      send.setException(new IllegalStateException("Kafka unavailable"));

      assertNoMoreCalls();
   }

   // the last entry's send failing ends the tree at once, so the incident's tree can be started again
   @Test
   public void aTreeWhoseLastSendFailedCanBeStartedAgain() throws Exception {
      populationsAnswer();
      UUID first = UUID.randomUUID();
      UUID second = UUID.randomUUID();
      sendFails(second);
      CallTreeContext context = context(LONG_DELAY_SECS, person(second));

      executor.startSequential(context);
      Thread.sleep(500); // a timer tick or two for the failed send to end the tree

      bus.sends.clear();
      executor.startSequential(context(LONG_DELAY_SECS, person(first)));
      assertEquals(first.toString(), nextPersonCalled());
   }

   // the tree's key used to stay behind, so the incident's tree could never be started again
   @Test
   public void aTreeThatEndedOnABadEntryCanBeStartedAgain() throws Exception {
      populationsAnswer();
      UUID first = UUID.randomUUID();
      CallTreeContext context = context(person(first), entry(MALFORMED));

      executor.startSequential(context);
      assertEquals(first.toString(), nextPersonCalled());
      assertNoMoreCalls(); // the bad entry's turn has come and gone

      executor.startSequential(context);
      assertEquals(first.toString(), nextPersonCalled());
   }

   @Test
   public void aTreeWithNoGoodEntryEndsAndCanBeStartedAgain() throws Exception {
      populationsAnswer();
      CallTreeContext context = context(entry(MALFORMED));

      executor.startSequential(context);
      assertNoMoreCalls();

      UUID person = UUID.randomUUID();
      executor.startSequential(context(person(person)));
      assertEquals(person.toString(), nextPersonCalled());
   }

   @Test
   public void aBadOwnerEntryIsLoggedNotThrown() throws Exception {
      populationsAnswer();

      executor.notifyOwner(context(entry(NO_ID)));

      assertNoMoreCalls();
      assertBadEntryLogged(NO_ID);
   }

   @Test
   public void theParallelTreeLogsAFailedSend() throws Exception {
      populationsAnswer();
      UUID first = UUID.randomUUID();
      UUID second = UUID.randomUUID();
      sendFails(first);

      executor.notifyParallel(context(person(first), person(second)));

      assertEquals(second.toString(), nextPersonCalled());
      assertBadEntryLogged(first.toString());
   }

   @Test
   public void theParallelTreeCallsEveryoneElse() throws Exception {
      populationsAnswer();
      UUID second = UUID.randomUUID();
      UUID third = UUID.randomUUID();

      executor.notifyParallel(context(entry(MALFORMED), person(second), person(third)));

      assertEquals(second.toString(), nextPersonCalled());
      assertEquals(third.toString(), nextPersonCalled());
      assertBadEntryLogged();
   }
}
