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
package com.iris.messages;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;

public class RedactionTest {

   @Test
   public void testSecretNames() {
      for(String name : Arrays.asList(
            "password", "currentPassword", "newPassword", "secret", "clientSecret", "session", "sessionId",
            "token", "emailVerificationToken", "billingToken", "mobiledevice:notificationToken",
            "code", "inviteCode", "couponCode", "gateCode",
            "pin", "pins", "key", "linkkey", "nwkkey", "installcode", "apikey", "credentials",
            "securityAnswer1", "securityAnswer3", "securityAnswers", "person:securityAnswers", "password2", "pin2"
      )) {
         assertTrue(name, Redaction.isSecretName(name));
      }
   }

   @Test
   public void testNotSecretNames() {
      for(String name : Arrays.asList(
            "msgKey", "prefKey", "notificationKey", "alertkey", "keyId", "keypads", "keywords",
            "nextToken", "tokenId", "tokenNum", "numPetTokensSupported",
            "errorCode", "stateCode", "zipCode", "productCode", "modelcode", "degradedCode", "videoCodec", "easCodes",
            "numPins", "numPinsSupported", "placesWithPin", "person:placesWithPin", "lastPINUsage", "s2PinRequestId",
            "pingTime", "passkeyName", "deviceName", "placeId", "securityAnswerCount", "securityQuestion1", "", null
      )) {
         assertFalse(String.valueOf(name), Redaction.isSecretName(name));
      }
   }

   @Test
   public void testWords() {
      assertEquals(Arrays.asList("last", "pin", "usage"), Redaction.words("lastPINUsage"));
      assertEquals(Arrays.asList("s2", "pin", "request", "id"), Redaction.words("s2PinRequestId"));
      assertEquals(Arrays.asList("email", "verification", "token"), Redaction.words("emailVerificationToken"));
      assertEquals(Arrays.asList("place", "zip", "code"), Redaction.words("_place.zipCode"));
      assertEquals(Arrays.asList("pin"), Redaction.words("PIN"));
   }

   @Test
   public void testUnchangedAttributesAreReturnedAsIs() {
      Map<String, Object> attributes = ImmutableMap.<String, Object>of("name", "Porch", "levels", ImmutableList.of(1, 2));
      assertSame(attributes, Redaction.attributesForLog("dev:Example", attributes));
   }

   @Test
   public void testNestedSecretsAreHidden() {
      Map<String, Object> attributes = ImmutableMap.<String, Object>of(
            "people", ImmutableList.of(ImmutableMap.of("name", "Pat", "pin", "4321")),
            "settings", ImmutableMap.of("wifi", ImmutableMap.of("key", "hunter2")));

      String printed = String.valueOf(Redaction.attributesForLog("dev:Example", attributes));
      assertFalse(printed, printed.contains("4321"));
      assertFalse(printed, printed.contains("hunter2"));
      assertTrue(printed, printed.contains("Pat"));
      assertTrue(printed, printed.contains("pin=<redacted>"));
   }

   @Test
   public void testNullsAndBooleansPrint() {
      Map<String, Object> attributes = new HashMap<>();
      attributes.put("token", null);
      attributes.put("hasPin", true);
      attributes.put("pin", false);
      assertSame(attributes, Redaction.attributesForLog("dev:Example", attributes));
   }

   @Test
   public void testOrderIsKeptWhenALaterValueIsHidden() {
      Map<String, Object> attributes = new LinkedHashMap<>();
      attributes.put("a", 1);
      attributes.put("b", ImmutableMap.of("name", "Porch"));
      attributes.put("pin", "4321");
      attributes.put("c", ImmutableList.of(ImmutableMap.of("name", "x"), ImmutableMap.of("code", "9988"), ImmutableMap.of("name", "y")));

      Map<?, ?> printed = (Map<?, ?>) Redaction.attributesForLog("dev:Example", attributes);
      assertEquals(Arrays.asList("a", "b", "pin", "c"), ImmutableList.copyOf(printed.keySet()));
      assertSame(attributes.get("b"), printed.get("b"));
      assertEquals(Redaction.REDACTED, printed.get("pin"));
      List<?> c = (List<?>) printed.get("c");
      assertEquals(ImmutableMap.of("name", "x"), c.get(0));
      assertEquals(ImmutableMap.of("code", Redaction.REDACTED), c.get(1));
      assertEquals(ImmutableMap.of("name", "y"), c.get(2));
   }

   @Test
   public void testFingerprint() {
      String id = "3f2a6c1e-8b7d-4e5f-9a0b-1c2d3e4f5a6b";
      String fingerprint = Redaction.fingerprint(id);
      assertTrue(fingerprint, fingerprint.matches("[0-9a-f]{8}"));
      assertEquals(fingerprint, Redaction.fingerprint(id));
      assertNotEquals(fingerprint, Redaction.fingerprint(id.replace('3', '4')));
      assertFalse(id.contains(fingerprint));
      assertNull(Redaction.fingerprint(null));
   }

   @Test
   public void testMaskSecretValues() {
      Map<String, String> params = ImmutableMap.of("token", "abc123", "deviceName", "Porch", "inviteCode", "XYZ");
      assertEquals(
            ImmutableMap.of("token", Redaction.REDACTED, "deviceName", "Porch", "inviteCode", Redaction.REDACTED),
            Redaction.maskSecretValues(params));
   }
}
