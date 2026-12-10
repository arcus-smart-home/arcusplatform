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
package com.iris.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.TimeUnit;

import org.junit.Test;

import com.google.common.base.Strings;
import com.google.common.base.Ticker;

public class LogThrottleTest {
   private long now = 0;
   private final Ticker ticker = new Ticker() {
      @Override
      public long read() {
         return now;
      }
   };

   @Test
   public void allowsEachKeyOncePerPeriod() {
      LogThrottle throttle = new LogThrottle(1, TimeUnit.HOURS, 0, ticker);

      assertTrue(throttle.allow("ABC-1234"));
      assertFalse(throttle.allow("ABC-1234"));
      // another hub isn't held back by the first
      assertTrue(throttle.allow("VIC-9999"));

      now += TimeUnit.MINUTES.toNanos(59);
      assertFalse(throttle.allow("ABC-1234"));
      now += TimeUnit.MINUTES.toNanos(1);
      assertTrue(throttle.allow("ABC-1234"));
      assertFalse(throttle.allow("ABC-1234"));
   }

   @Test
   public void cleansLineBreaksAndControlCharacters() {
      assertEquals("place??2026-12-10 WARN forged", LogThrottle.clean("place\r\n2026-12-10 WARN forged"));
      assertEquals("a?b?c?d", LogThrottle.clean("a b c\u0085d"));
      assertEquals("tab?bell?", LogThrottle.clean("tab\tbell\u0007"));
      assertEquals("null", LogThrottle.clean(null));
      assertEquals("ABC-1234", LogThrottle.clean("ABC-1234"));
   }

   @Test
   public void cleansFormatCharactersThatReorderOrHideText() {
      // bidi embeddings, overrides and isolates, zero-width characters and the byte order mark
      assertEquals("a?b?c?d?e", LogThrottle.clean("a\u202Eb\u2066c\u2069d\u200Be"));
      assertEquals("??", LogThrottle.clean("\u202A\uFEFF"));
   }

   @Test
   public void doesNotCutACharacterInTwo() {
      // U+1F600 is a surrogate pair that would straddle the limit
      String text = Strings.repeat("x", LogThrottle.MAX_VALUE_LENGTH - 1) + "\uD83D\uDE00";
      assertEquals(Strings.repeat("x", LogThrottle.MAX_VALUE_LENGTH - 1) + "...", LogThrottle.clean(text));
      String fits = Strings.repeat("x", LogThrottle.MAX_VALUE_LENGTH - 2) + "\uD83D\uDE00";
      assertEquals(fits, LogThrottle.clean(fits));
   }

   @Test
   public void limitsWarningsAMinuteAcrossKeys() {
      // a peer that chooses the keys can't log one line per key it makes up
      LogThrottle throttle = new LogThrottle(1, TimeUnit.HOURS, 3, ticker);

      assertTrue(throttle.allow("a"));
      assertTrue(throttle.allow("b"));
      assertTrue(throttle.allow("c"));
      assertFalse(throttle.allow("d"));
      assertFalse(throttle.allow("e"));

      now += TimeUnit.MINUTES.toNanos(1);
      assertTrue(throttle.allow("f"));
      // still once an hour per key
      assertFalse(throttle.allow("a"));
   }

   @Test
   public void aKeyTheLimitHeldBackIsLetThroughLater() {
      // before, it was recorded as warned and held back for the whole period without being logged
      LogThrottle throttle = new LogThrottle(1, TimeUnit.HOURS, 1, ticker);
      assertTrue(throttle.allow("junk"));
      assertFalse(throttle.allow("real"));
      assertFalse(throttle.allow("real"));

      now += TimeUnit.MINUTES.toNanos(1);
      assertTrue(throttle.allow("real"));
      assertFalse(throttle.allow("real"));
   }

   @Test
   public void cleansFormatCharactersOutsideTheBasicPlane() {
      // tag characters (U+E0041 is a surrogate pair) can hide text, and a lone surrogate is no character
      assertEquals("a?b", LogThrottle.clean("a\uDB40\uDC41b"));
      assertEquals("a?b", LogThrottle.clean("a\uDC41b"));
      // other characters outside the basic plane are kept
      assertEquals("a\uD83D\uDE00b", LogThrottle.clean("a\uD83D\uDE00b"));
   }

   @Test
   public void truncatesLongValues() {
      String cleaned = LogThrottle.clean(Strings.repeat("x", 10_000));
      assertEquals(Strings.repeat("x", LogThrottle.MAX_VALUE_LENGTH) + "...", cleaned);
      String exact = Strings.repeat("y", LogThrottle.MAX_VALUE_LENGTH);
      assertEquals(exact, LogThrottle.clean(exact));
   }
}
