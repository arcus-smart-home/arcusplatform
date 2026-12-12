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
package com.iris.notification.retry;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.iris.notification.NotificationServiceConfig;
import com.iris.notification.dispatch.DispatchException;
import com.iris.notification.dispatch.UnconfirmedDispatchException;
import com.iris.notification.message.NotificationBuilder;
import com.iris.platform.notification.Notification;
import com.iris.platform.notification.NotificationMethod;
import com.iris.platform.notification.audit.AuditEventState;
import com.iris.platform.notification.audit.NotificationAuditor;

/**
 * An attempt that may have been delivered is checked, after a wait, before it is tried again.
 */
public class ScheduledRetryProcessorTest {
   private final List<AuditEventState> audited = new CopyOnWriteArrayList<>();
   private final BlockingQueue<Notification> dispatched = new LinkedBlockingQueue<>();
   private final ExecutorService executor = Executors.newCachedThreadPool();
   private ScheduledRetryProcessor processor;

   private final NotificationAuditor auditor = new NotificationAuditor() {
      @Override
      public void log(Notification notification, AuditEventState state) {
         audited.add(state);
      }

      @Override
      public void log(Notification notification, AuditEventState state, String message) {
         audited.add(state);
      }

      @Override
      public void log(Notification notification, AuditEventState state, Exception exception) {
         audited.add(state);
      }

      @Override
      public void log(String id, Instant rxTimestamp, AuditEventState state, String message) {
         audited.add(state);
      }
   };

   @Before
   public void setUp() {
      processor = new ScheduledRetryProcessor(new NotificationServiceConfig(), new BackoffRetryManager(), auditor, dispatched::add, executor);
   }

   @After
   public void tearDown() {
      executor.shutdownNow();
   }

   private static Notification call() {
      // no attempts yet, so the backoff is zero
      return new NotificationBuilder().withMethod(NotificationMethod.IVR).withTimeToLive(-1).build();
   }

   private static UnconfirmedDispatchException unconfirmed(BooleanSupplier check) {
      return new UnconfirmedDispatchException(new Exception("Read timed out"), Duration.ofMillis(50), check);
   }

   @Test
   public void anOrdinaryFailureIsRetried() throws Exception {
      Notification call = call();

      processor.retry(call, new DispatchException("Connection refused"));

      assertSame(call, dispatched.poll(5, TimeUnit.SECONDS));
      assertEquals(List.of(AuditEventState.RETRY), audited);
   }

   @Test
   public void anAttemptThatWasDeliveredIsNotRetried() throws Exception {
      CountDownLatch checked = new CountDownLatch(1);

      processor.retry(call(), unconfirmed(() -> {
         checked.countDown();
         return true;
      }));

      assertTrue("never checked", checked.await(5, TimeUnit.SECONDS));
      assertNull(dispatched.poll(500, TimeUnit.MILLISECONDS));
      assertEquals(List.of(), audited);
   }

   @Test
   public void anAttemptThatWasNotDeliveredIsRetried() throws Exception {
      Notification call = call();

      processor.retry(call, unconfirmed(() -> false));

      assertSame(call, dispatched.poll(5, TimeUnit.SECONDS));
      assertEquals(List.of(AuditEventState.RETRY), audited);
   }

   @Test
   public void aCheckThatThrowsIsRetried() throws Exception {
      Notification call = call();

      processor.retry(call, unconfirmed(() -> { throw new IllegalStateException("bug"); }));

      assertSame(call, dispatched.poll(5, TimeUnit.SECONDS));
   }

   // the check waits for the provider's records to catch up
   @Test
   public void theCheckWaitsForItsDelay() throws Exception {
      BlockingQueue<Long> checkedAt = new LinkedBlockingQueue<>();
      long start = System.nanoTime();

      processor.retry(call(), new UnconfirmedDispatchException(new Exception("Read timed out"), Duration.ofMillis(400), () -> {
         checkedAt.add(System.nanoTime());
         return true;
      }));

      Long at = checkedAt.poll(5, TimeUnit.SECONDS);
      long waitedMs = TimeUnit.NANOSECONDS.toMillis(at - start);
      assertTrue("checked after " + waitedMs + " ms", waitedMs >= 400);
   }
}
