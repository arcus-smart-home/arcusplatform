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
package com.iris.notification.provider.twilio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Map;

import org.junit.Test;

import com.google.common.collect.ImmutableMap;
import com.google.inject.Guice;
import com.google.inject.Injector;
import com.google.inject.name.Names;

public class TwilioHttpConfigTest {

   private static Injector injector(Map<String, String> settings) {
      return Guice.createInjector(binder -> {
         binder.bindConstant().annotatedWith(Names.named("twilio.account.sid")).to("ACtest");
         binder.bindConstant().annotatedWith(Names.named("twilio.account.auth")).to("authtest");
         binder.bindConstant().annotatedWith(Names.named("twilio.account.from")).to("+15555550100");
         binder.bindConstant().annotatedWith(Names.named("twilio.callback.serverurl")).to("https://callback.invalid");
         settings.forEach((name, value) -> binder.bindConstant().annotatedWith(Names.named(name)).to(value));
      });
   }

   @Test
   public void defaultsAreFiveSecondsToConnectAndFifteenToRead() {
      TwilioHttpConfig config = injector(ImmutableMap.of()).getInstance(TwilioHttpConfig.class);
      assertEquals(5000, config.getConnectTimeoutMs());
      assertEquals(15000, config.getReadTimeoutMs());
      assertEquals(15000, config.getVerifyDelayMs());
   }

   @Test
   public void settingsOverrideTheDefaults() {
      TwilioHttpConfig config = injector(ImmutableMap.of("twilio.connectTimeoutMs", "2000", "twilio.readTimeoutMs", "10000", "twilio.verifyDelayMs", "600000")).getInstance(TwilioHttpConfig.class);
      assertEquals(2000, config.getConnectTimeoutMs());
      assertEquals(10000, config.getReadTimeoutMs());
      assertEquals(600000, config.getVerifyDelayMs());
      assertNotNull(injector(ImmutableMap.of("twilio.connectTimeoutMs", "2000")).getInstance(TwilioSender.class));
      assertNotNull(injector(ImmutableMap.of("twilio.verifyDelayMs", "0")).getInstance(TwilioSender.class));
   }

   @Test
   public void aNegativeVerifyDelayStopsStartup() {
      try {
         injector(ImmutableMap.of("twilio.verifyDelayMs", "-1")).getInstance(TwilioSender.class);
         fail("expected twilio.verifyDelayMs=-1 to be refused");
      }
      catch(RuntimeException e) {
         assertTrue(String.valueOf(e), String.valueOf(e).contains("twilio.verifyDelayMs"));
      }
   }

   // 0 would mean no timeout at all
   @Test
   public void aTimeoutThatIsNotPositiveStopsStartup() {
      for(String setting : new String[] { "twilio.connectTimeoutMs", "twilio.readTimeoutMs" }) {
         try {
            injector(ImmutableMap.of(setting, "0")).getInstance(TwilioSender.class);
            fail("expected " + setting + "=0 to be refused");
         }
         catch(RuntimeException e) {
            assertTrue(String.valueOf(e), String.valueOf(e).contains(setting));
         }
      }
   }
}
