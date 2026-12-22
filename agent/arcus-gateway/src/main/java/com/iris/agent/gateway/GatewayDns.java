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

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.eclipse.jdt.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.net.InetAddresses;
import com.iris.agent.config.ConfigService;

/**
 * Resolves the platform host, falling back to the last address that a lookup returned when a
 * lookup fails. That address is kept in memory and in the hub's configuration, so that a hub
 * which restarts while DNS is not working can still try the address it used before.
 */
class GatewayDns {
   private static final Logger log = LoggerFactory.getLogger(GatewayDns.class);

   static final String CONFIG_PREFIX = "iris.gateway.resolved.";

   private static final GatewayDns INSTANCE = new GatewayDns(
      InetAddress::getAllByName,
      new ConfigStore(),
      System.getenv("IRIS_AGENT_GATEWAY_ALLOW_LOCAL") == null
   );

   private final ConcurrentMap<String,InetAddress> resolved = new ConcurrentHashMap<>();
   private final Lookup lookup;
   private final Store store;
   private final boolean denySiteLocal;

   GatewayDns(Lookup lookup, Store store, boolean denySiteLocal) {
      this.lookup = lookup;
      this.store = store;
      this.denySiteLocal = denySiteLocal;
   }

   public static InetAddress resolv(String host) throws UnknownHostException {
      return INSTANCE.resolve(host);
   }

   InetAddress resolve(String host) throws UnknownHostException {
      try {
         InetAddress[] answers = lookup.lookup(host);
         if (answers == null || answers.length == 0) {
            throw new UnknownHostException(host);
         }

         // the first answer, as InetAddress.getByName would give
         InetAddress result = answers[0];

         // NOTE: We check for a non-routable here and consider
         //       that a failed hostname lookup. The DNS server of the
         //       4G dongle will do DNS hijacking in some cases to
         //       redirect traffic to itself.
         if (!isUsable(result)) {
            throw new UnknownHostException(host);
         }

         remember(host, result, answers);
         return result;
      } catch (Exception ex) {
         InetAddress previous = resolved.get(host);
         if (previous == null) {
            previous = saved(host);
         }

         if (previous != null) {
            return previous;
         }

         throw ex;
      }
   }

   private boolean isUsable(InetAddress addr) {
      if (addr.isAnyLocalAddress() || addr.isMulticastAddress()) {
         return false;
      }

      return !denySiteLocal || !(addr.isSiteLocalAddress() || addr.isLinkLocalAddress() || addr.isLoopbackAddress());
   }

   private void remember(String host, InetAddress result, InetAddress[] answers) {
      InetAddress previous = resolved.put(host, result);
      if (result.equals(previous)) {
         return;
      }

      // Only written when the saved address is no longer one of the answers, to spare the
      // hub's flash when a host with several addresses returns them in a changing order.
      try {
         String saved = store.get(CONFIG_PREFIX + host);
         for (InetAddress answer : answers) {
            if (answer.getHostAddress().equals(saved)) {
               return;
            }
         }

         store.put(CONFIG_PREFIX + host, result.getHostAddress());
      } catch (Exception ex) {
         log.warn("could not save resolved gateway address: {}", ex.toString());
      }
   }

   @Nullable
   private InetAddress saved(String host) {
      try {
         String text = store.get(CONFIG_PREFIX + host);
         if (text == null || !InetAddresses.isInetAddress(text)) {
            return null;
         }

         // Built from the literal so that no lookup happens; keeps the host name for TLS.
         InetAddress addr = InetAddress.getByAddress(host, InetAddresses.forString(text).getAddress());
         if (!isUsable(addr)) {
            return null;
         }

         if (resolved.putIfAbsent(host, addr) == null) {
            log.info("gateway host lookup failed, using the address saved from an earlier lookup");
         }

         return addr;
      } catch (Exception ex) {
         log.warn("could not read saved gateway address: {}", ex.toString());
         return null;
      }
   }

   interface Lookup {
      InetAddress[] lookup(String host) throws UnknownHostException;
   }

   interface Store {
      @Nullable String get(String key);
      void put(String key, String value);
   }

   private static final class ConfigStore implements Store {
      @Override
      @Nullable
      public String get(String key) {
         return ConfigService.get(key);
      }

      @Override
      public void put(String key, String value) {
         ConfigService.put(key, value);
      }
   }
}

