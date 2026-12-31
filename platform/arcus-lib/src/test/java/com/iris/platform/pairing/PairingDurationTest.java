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

import static org.junit.Assert.assertEquals;

import java.math.BigDecimal;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

public class PairingDurationTest {

   @Test
   public void testLimits() {
      assertEquals(TimeUnit.SECONDS.toMillis(1), PairingDuration.MIN_MS);
      assertEquals(TimeUnit.MINUTES.toMillis(15), PairingDuration.MAX_MS);
      assertEquals(TimeUnit.MINUTES.toMillis(5), PairingDuration.DEFAULT_MS);
   }

   @Test
   public void testInRangeIsUnchanged() {
      assertEquals(300000L, PairingDuration.clamp(300000L, "test"));
      assertEquals(PairingDuration.MIN_MS, PairingDuration.clamp(PairingDuration.MIN_MS, "test"));
      assertEquals(PairingDuration.MAX_MS, PairingDuration.clamp(PairingDuration.MAX_MS, "test"));
      assertEquals(120000L, PairingDuration.clamp(120000, "test"));
   }

   @Test
   public void testOverLongIsHeldToTheMaximum() {
      assertEquals(PairingDuration.MAX_MS, PairingDuration.clamp(PairingDuration.MAX_MS + 1, "test"));
      assertEquals(PairingDuration.MAX_MS, PairingDuration.clamp(TimeUnit.DAYS.toMillis(365 * 10), "test"));
      assertEquals(PairingDuration.MAX_MS, PairingDuration.clamp(Long.MAX_VALUE, "test"));
      assertEquals(PairingDuration.MAX_MS, PairingDuration.clamp(Integer.MAX_VALUE, "test"));
      assertEquals(PairingDuration.MAX_MS, PairingDuration.clamp(1e30, "test"));
      assertEquals(PairingDuration.MAX_MS, PairingDuration.clamp(Double.POSITIVE_INFINITY, "test"));
      assertEquals(PairingDuration.MAX_MS, PairingDuration.clamp(new BigDecimal("1e40"), "test"));
   }

   @Test
   public void testNegativeAndZeroAreHeldToTheMinimum() {
      assertEquals(PairingDuration.MIN_MS, PairingDuration.clamp(-1L, "test"));
      assertEquals(PairingDuration.MIN_MS, PairingDuration.clamp(Long.MIN_VALUE, "test"));
      assertEquals(PairingDuration.MIN_MS, PairingDuration.clamp(0L, "test"));
      assertEquals(PairingDuration.MIN_MS, PairingDuration.clamp(-300000.0, "test"));
      assertEquals(PairingDuration.MIN_MS, PairingDuration.clamp(999L, "test"));
   }

   @Test
   public void testMissingGetsTheDefault() {
      assertEquals(PairingDuration.DEFAULT_MS, PairingDuration.clamp(null, "test"));
   }

   @Test
   public void testNotANumberGetsTheDefault() {
      assertEquals(PairingDuration.DEFAULT_MS, PairingDuration.clamp("forever", "test"));
      assertEquals(PairingDuration.DEFAULT_MS, PairingDuration.clamp(Double.NaN, "test"));
      assertEquals(PairingDuration.DEFAULT_MS, PairingDuration.clamp(Boolean.TRUE, "test"));
   }

   @Test
   public void testNumbersInOtherFormsAreRead() {
      assertEquals(300000L, PairingDuration.clamp(300000.0, "test"));
      assertEquals(300000L, PairingDuration.clamp("300000", "test"));
      assertEquals(PairingDuration.MAX_MS, PairingDuration.clamp("99999999999999", "test"));
      assertEquals(PairingDuration.MIN_MS, PairingDuration.clamp("-5", "test"));
   }
}
