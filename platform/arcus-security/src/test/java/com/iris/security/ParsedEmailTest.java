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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

/**
 * Login usernames go through here, and people type their password into that field, so a
 * username that isn't an email address must not end up in the exception's message.
 */
public class ParsedEmailTest {
   private static final String TYPED = "Hunter2-typed-in-username";

   @Test
   public void testParse() {
      ParsedEmail parsed = ParsedEmail.parse("Someone@Example.com");
      assertEquals("example.com", parsed.getDomain());
      assertEquals("someone", parsed.getUser());
      assertEquals("som", parsed.getUser_0_3());
      assertTrue(parsed.isValid());
   }

   @Test
   public void testInvalidAddressIsNotQuoted() {
      for(String typed : new String[] { TYPED, "@" + TYPED, "" }) {
         assertFalse(typed, ParsedEmail.canParse(typed));
         try {
            ParsedEmail.parse(typed);
            fail("expected IllegalArgumentException for " + typed);
         }
         catch(IllegalArgumentException e) {
            assertEquals("Invalid email address", e.getMessage());
         }
      }
   }

   @Test
   public void testCanParse() {
      assertTrue(ParsedEmail.canParse("someone@example.com"));
      // parse accepts these too; they just can't match a login
      assertTrue(ParsedEmail.canParse("a@"));
      assertTrue(ParsedEmail.canParse("pass@word"));
      assertFalse(ParsedEmail.canParse(null));
   }
}
