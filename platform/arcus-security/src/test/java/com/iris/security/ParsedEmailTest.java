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
package com.iris.security;

import static org.junit.Assert.assertEquals;

import java.util.Locale;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class ParsedEmailTest {
   private Locale original;

   @Before
   public void setUp() {
      original = Locale.getDefault();
   }

   @After
   public void tearDown() {
      Locale.setDefault(original);
   }

   @Test
   public void testLowercasesUserAndDomain() {
      ParsedEmail parsed = ParsedEmail.parse("Invitee@Example.COM");

      assertEquals("invitee", parsed.getUser());
      assertEquals("inv", parsed.getUser_0_3());
      assertEquals("example.com", parsed.getDomain());
   }

   @Test
   public void testLowercasesTheSameOnATurkishLocale() {
      // in Turkish "I" lowercases to a dotless i, which would be a different login key
      Locale.setDefault(new Locale("tr", "TR"));

      ParsedEmail parsed = ParsedEmail.parse("INVITEE@IRIS.EXAMPLE.COM");

      assertEquals("invitee", parsed.getUser());
      assertEquals("inv", parsed.getUser_0_3());
      assertEquals("iris.example.com", parsed.getDomain());
   }
}
