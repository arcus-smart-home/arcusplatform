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
package com.iris.platform.pairing;

import java.util.concurrent.TimeUnit;

import org.eclipse.jdt.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * How long a hub may be asked to stay in pairing or unpairing mode. While it is
 * pairing, any device that joins is added to the place without asking anyone,
 * so a duration from a client or the product catalog goes through {@link #clamp}
 * before it is passed on: in hub-bridge for every request to a hub, and in the
 * pairing subsystem, which also uses it for the bridge:StartPairing it sends
 * during a search. A bridge:StartPairing sent straight to a bridge device
 * passes neither, so it isn't bounded.
 */
public final class PairingDuration {
   private static final Logger logger = LoggerFactory.getLogger(PairingDuration.class);

   public static final long MIN_MS = TimeUnit.SECONDS.toMillis(1);
   public static final long MAX_MS = TimeUnit.MINUTES.toMillis(15);
   /** For a request without a duration: the pairing subsystem's default. */
   public static final long DEFAULT_MS = TimeUnit.MINUTES.toMillis(5);

   private PairingDuration() {
   }

   /**
    * The requested duration in milliseconds, held between {@link #MIN_MS} and
    * {@link #MAX_MS}, or {@link #DEFAULT_MS} when there is none or it isn't a
    * number. A changed value is logged at INFO with the given source.
    */
   public static long clamp(@Nullable Object requestedMs, String source) {
      Long requested = toMillis(requestedMs);
      long clamped = requested == null ? DEFAULT_MS : Math.max(MIN_MS, Math.min(MAX_MS, requested));
      if(requested == null || clamped != requested) {
         logger.info("Clamped the pairing duration from {} from [{}] to [{}] ms", source, requestedMs, clamped);
      }
      return clamped;
   }

   @Nullable
   private static Long toMillis(@Nullable Object value) {
      if(value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte) {
         return ((Number) value).longValue();
      }
      if(value instanceof Number) {
         // a double past the range of a long converts to its end, which the clamp then brings back
         return fromDouble(((Number) value).doubleValue());
      }
      if(value instanceof String) {
         try {
            return fromDouble(Double.parseDouble(((String) value).trim()));
         }
         catch(NumberFormatException e) {
            return null;
         }
      }
      return null;
   }

   @Nullable
   private static Long fromDouble(double value) {
      return Double.isNaN(value) ? null : (long) value;
   }
}
