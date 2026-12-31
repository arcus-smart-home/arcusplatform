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
package com.iris.core.notification;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;

import org.junit.Test;

import com.google.common.collect.ImmutableSet;
import com.iris.messages.Redaction;

/**
 * The notification audit keeps the parameters whose names aren't secret, so every parameter
 * {@link Notifications} declares is listed here as secret or not. A new parameter fails this test
 * until it is added to one list, and one that carries a token or code must have a name that
 * {@link Redaction#isSecretName(String)} recognises.
 */
public class NotificationParamSecretsTest {
   // reset token, email verification token, invitation codes
   private static final Set<String> SECRET_PARAMS = ImmutableSet.of("token", "emailVerificationToken", "code", "inviteCode");

   // names, device and place details, free text the sender typed, the old address after a change,
   // and a new API key's label and creation time
   private static final Set<String> NOT_SECRET_PARAMS = ImmutableSet.of(
         "actorFirstName", "actorLastName",
         "apiKeyCreated", "apiKeyLabel",
         "batteryType", "deviceName", "deviceType",
         "invitationText", "personalizedGreeting",
         "inviteeFirstName", "inviteeLastName",
         "inviterFirstName", "inviterLastName",
         "invitorFirstName", "invitorLastName",
         "oldemail", "oldmobilenumber",
         "passkeyName",
         "personCancelledFirstName", "personCancelledLastName",
         "personFirstName", "personLastName",
         "placeName", "platform",
         "removedFirstName", "removedLastName",
         "secondaryContactFirstName", "secondaryContactLastName"
   );

   @Test
   public void testEveryParamIsListed() throws Exception {
      // only an unlisted parameter fails: a name can be listed before the change that declares it is merged
      Set<String> unlisted = declaredParams();
      unlisted.removeAll(SECRET_PARAMS);
      unlisted.removeAll(NOT_SECRET_PARAMS);
      assertEquals("add each new parameter to SECRET_PARAMS or NOT_SECRET_PARAMS", Collections.emptySet(), unlisted);
   }

   @Test
   public void testSecretParamsAreRecognisedByName() {
      for(String param : SECRET_PARAMS) {
         assertTrue(param, Redaction.isSecretName(param));
      }
      for(String param : NOT_SECRET_PARAMS) {
         assertFalse(param, Redaction.isSecretName(param));
      }
   }

   private static Set<String> declaredParams() throws IllegalAccessException {
      Set<String> params = new TreeSet<>();
      for(Class<?> type : Notifications.class.getDeclaredClasses()) {
         for(Field field : type.getDeclaredFields()) {
            if(Modifier.isStatic(field.getModifiers()) && field.getName().startsWith("PARAM_") && field.getType() == String.class) {
               params.add((String) field.get(null));
            }
         }
      }
      return params;
   }
}
