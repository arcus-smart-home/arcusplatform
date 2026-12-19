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
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import org.easymock.EasyMock;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import com.google.common.collect.ImmutableList;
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

   private final Logger logger = (Logger) LoggerFactory.getLogger(CallTreeExecutor.class);
   private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
   private InMemoryPlatformMessageBus bus;
   private CallTreeExecutor executor;

   @Before
   public void setUp() {
      logged.start();
      logger.addAppender(logged);
      bus = new InMemoryPlatformMessageBus();
      bus.setTimeoutMs(3000);
      PlacePopulationCacheManager populations = EasyMock.createMock(PlacePopulationCacheManager.class);
      EasyMock.expect(populations.getPopulationByPlaceId(EasyMock.anyObject(UUID.class))).andReturn(Population.NAME_GENERAL).anyTimes();
      EasyMock.replay(populations);
      executor = new CallTreeExecutor(bus, populations);
   }

   @After
   public void tearDown() {
      logger.detachAppender(logged);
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
      return CallTreeContext.builder()
            .withPlaceId(PLACE_ID)
            .withIncidentAddress(INCIDENT_ADDRESS)
            .withMsgKey(MSG_KEY)
            .withPriority(NotificationCapability.NotifyRequest.PRIORITY_CRITICAL)
            .addCallTreeEntries(ImmutableList.copyOf(entries))
            .withSequentialDelaySecs(1)
            .build();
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
      List<ILoggingEvent> errors = logged.list.stream().filter(e -> e.getLevel() == Level.ERROR).collect(Collectors.toList());
      assertFalse("expected an error for the bad entry", errors.isEmpty());
      for(ILoggingEvent error : errors) {
         assertTrue(error.getFormattedMessage(), error.getFormattedMessage().contains(INCIDENT_ADDRESS.getRepresentation()));
         assertFalse("the entry itself is not logged: " + error.getFormattedMessage(), error.getFormattedMessage().contains(MALFORMED));
         assertEquals("no stack trace quoting the entry", null, error.getThrowableProxy());
      }
   }

   @Test
   public void theSequentialTreeCarriesOnPastAMalformedEntry() throws Exception {
      UUID first = UUID.randomUUID();
      UUID third = UUID.randomUUID();

      executor.startSequential(context(person(first), entry(MALFORMED), person(third)));

      assertEquals(first.toString(), nextPersonCalled());
      assertEquals(third.toString(), nextPersonCalled());
      assertNoMoreCalls();
      assertBadEntryLogged();
   }

   // the tree's key used to stay behind, so the incident's tree could never be started again
   @Test
   public void aTreeThatEndedOnABadEntryCanBeStartedAgain() throws Exception {
      UUID first = UUID.randomUUID();
      CallTreeContext context = context(person(first), entry(MALFORMED));

      executor.startSequential(context);
      assertEquals(first.toString(), nextPersonCalled());
      assertNoMoreCalls(); // the bad entry's turn has come and gone

      executor.startSequential(context);
      assertEquals(first.toString(), nextPersonCalled());
   }

   @Test
   public void theParallelTreeCallsEveryoneElse() throws Exception {
      UUID second = UUID.randomUUID();
      UUID third = UUID.randomUUID();

      executor.notifyParallel(context(entry(MALFORMED), person(second), person(third)));

      assertEquals(second.toString(), nextPersonCalled());
      assertEquals(third.toString(), nextPersonCalled());
      assertBadEntryLogged();
   }
}
