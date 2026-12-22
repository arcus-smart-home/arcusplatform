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
package com.iris.agent.gateway;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.HashMap;
import java.util.Map;

import org.eclipse.jdt.annotation.Nullable;
import org.junit.Before;
import org.junit.Test;

import com.google.common.net.InetAddresses;

public class GatewayDnsTest {
   private static final String HOST = "hub.example.com";
   private static final String KEY = GatewayDns.CONFIG_PREFIX + HOST;

   private FakeLookup lookup;
   private FakeStore store;

   @Before
   public void setUp() {
      lookup = new FakeLookup();
      store = new FakeStore();
   }

   @Test
   public void savesTheAddressOfAGoodLookup() throws Exception {
      lookup.answer("203.0.113.10");

      assertEquals("203.0.113.10", dns().resolve(HOST).getHostAddress());
      assertEquals("203.0.113.10", store.values.get(KEY));
   }

   // The case behind this class: the agent restarts while DNS is down.
   @Test
   public void aRestartedAgentUsesTheSavedAddressWhenLookupFails() throws Exception {
      store.values.put(KEY, "203.0.113.10");
      lookup.fail();

      InetAddress addr = dns().resolve(HOST);

      assertEquals("203.0.113.10", addr.getHostAddress());
      assertEquals(HOST, addr.getHostName());
   }

   @Test
   public void aWorkingLookupWinsOverTheSavedAddress() throws Exception {
      store.values.put(KEY, "203.0.113.10");
      lookup.answer("203.0.113.20");

      assertEquals("203.0.113.20", dns().resolve(HOST).getHostAddress());
      assertEquals("203.0.113.20", store.values.get(KEY));
   }

   @Test
   public void failsWhenLookupFailsAndNothingIsSaved() {
      lookup.fail();

      try {
         dns().resolve(HOST);
         fail("expected the lookup failure");
      } catch (UnknownHostException ex) {
         // expected
      }
   }

   @Test
   public void aSavedValueThatIsNotAnAddressIsIgnored() {
      store.values.put(KEY, "other.example.com");
      lookup.fail();

      try {
         dns().resolve(HOST);
         fail("expected the lookup failure");
      } catch (UnknownHostException ex) {
         // expected
      }
   }

   @Test
   public void aLocalAnswerIsNeitherUsedNorSaved() throws Exception {
      store.values.put(KEY, "203.0.113.10");
      lookup.answer("192.168.1.1");

      assertEquals("203.0.113.10", dns().resolve(HOST).getHostAddress());
      assertEquals("203.0.113.10", store.values.get(KEY));
   }

   @Test
   public void anUnspecifiedAnswerIsNeitherUsedNorSaved() {
      lookup.answer("0.0.0.0");

      try {
         dns().resolve(HOST);
         fail("expected the lookup failure");
      } catch (UnknownHostException ex) {
         // expected
      }

      assertNull(store.values.get(KEY));
   }

   @Test
   public void doesNotRewriteWhileTheSavedAddressIsStillAnAnswer() throws Exception {
      GatewayDns dns = dns();

      lookup.answer("203.0.113.10", "203.0.113.20");
      dns.resolve(HOST);
      lookup.answer("203.0.113.20", "203.0.113.10");
      assertEquals("203.0.113.20", dns.resolve(HOST).getHostAddress());
      lookup.answer("203.0.113.10", "203.0.113.20");
      dns.resolve(HOST);

      assertEquals(1, store.writes);
      assertEquals("203.0.113.10", store.values.get(KEY));
   }

   @Test
   public void aStoreThatThrowsDoesNotFailTheLookup() throws Exception {
      store.broken = true;
      lookup.answer("203.0.113.10");

      assertEquals("203.0.113.10", dns().resolve(HOST).getHostAddress());
   }

   private GatewayDns dns() {
      return new GatewayDns(lookup, store, true);
   }

   private static final class FakeLookup implements GatewayDns.Lookup {
      private InetAddress @Nullable [] answers;

      void answer(String... addrs) {
         answers = new InetAddress[addrs.length];
         for (int i = 0; i < addrs.length; ++i) {
            answers[i] = InetAddresses.forString(addrs[i]);
         }
      }

      void fail() {
         answers = null;
      }

      @Override
      public InetAddress[] lookup(String host) throws UnknownHostException {
         InetAddress[] result = answers;
         if (result == null) {
            throw new UnknownHostException(host);
         }

         return result;
      }
   }

   private static final class FakeStore implements GatewayDns.Store {
      private final Map<String,String> values = new HashMap<>();
      private boolean broken;
      private int writes;

      @Override
      @Nullable
      public String get(String key) {
         if (broken) {
            throw new IllegalStateException("store is down");
         }

         return values.get(key);
      }

      @Override
      public void put(String key, String value) {
         if (broken) {
            throw new IllegalStateException("store is down");
         }

         writes++;
         values.put(key, value);
      }
   }
}
