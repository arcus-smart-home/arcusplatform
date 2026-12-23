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
package com.iris.hubcom.server.ssl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.name.Names;

public class HubAllowlistTest {

   @Test
   public void unsetAllowsEveryHub() {
      HubAllowlist allowlist = new HubAllowlist();
      assertFalse(allowlist.isEnabled());
      assertTrue(allowlist.isAllowed("ABC-1234"));
      assertTrue(allowlist.isAllowed(null));
   }

   @Test
   public void emptyAllowsEveryHub() {
      HubAllowlist allowlist = new HubAllowlist(" , ");
      assertFalse(allowlist.isEnabled());
      assertTrue(allowlist.isAllowed("ABC-1234"));
   }

   @Test
   public void allowsOnlyTheHubsListed() {
      HubAllowlist allowlist = new HubAllowlist(" ABC-1234, xyz-0042 ,ABC-1234");
      assertTrue(allowlist.isEnabled());
      assertEquals(2, allowlist.size());
      assertTrue(allowlist.isAllowed("ABC-1234"));
      // entries are matched as upper case, the form hub IDs take
      assertTrue(allowlist.isAllowed("XYZ-0042"));
      assertFalse(allowlist.isAllowed("ABC-1235"));
      assertFalse(allowlist.isAllowed(null));
   }

   @Test
   public void refusesAnEntryThatIsNotAHubId() {
      for (String bad : new String[] { "ABC1234", "AB-1234", "ABC-123", "ABC-12345", "ABC-1234 XYZ-0042" }) {
         try {
            new HubAllowlist("XYZ-0042," + bad);
            fail("accepted [" + bad + "]");
         }
         catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(bad));
         }
      }
   }

   @Test
   public void readsTheProperty() {
      HubAllowlist allowlist = Guice.createInjector(new AbstractModule() {
         @Override
         protected void configure() {
            bindConstant().annotatedWith(Names.named(HubAllowlist.PROP_ALLOWED_HUBS)).to("ABC-1234");
         }
      }).getInstance(HubAllowlist.class);
      assertTrue(allowlist.isEnabled());
      assertTrue(allowlist.isAllowed("ABC-1234"));
      assertFalse(allowlist.isAllowed("XYZ-0042"));
   }

   @Test
   public void withoutThePropertyAllowsEveryHub() {
      HubAllowlist allowlist = Guice.createInjector().getInstance(HubAllowlist.class);
      assertFalse(allowlist.isEnabled());
   }
}
