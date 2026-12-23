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
package com.iris.hubcom.server.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import com.iris.util.HubID;

public class HubClientFactoryTest {
   private static final String MAC = "00:11:22:33:44:55";

   @Test
   public void hubIdForAV2HubCertificate() {
      assertEquals(HubID.fromMac(MAC), HubClientFactory.hubIdFor("CN=ih200-" + MAC + ",OU=Hubs,O=Example"));
   }

   @Test
   public void hubIdForAV3HubCertificate() {
      assertEquals(HubID.fromMac(MAC), HubClientFactory.hubIdFor("CN=ih300-" + MAC + ",OU=Hubs,O=Example"));
   }

   @Test
   public void noHubIdForOtherSubjects() {
      assertNull(HubClientFactory.hubIdFor(null));
      assertNull(HubClientFactory.hubIdFor("OU=Hubs,O=Example"));
      assertNull(HubClientFactory.hubIdFor("CN=example.com,O=Example"));
      // shorter than a hub's common name, which used to throw
      assertNull(HubClientFactory.hubIdFor("CN=ih200"));
      assertNull(HubClientFactory.hubIdFor("CN=ih200-zz:11:22:33:44:55"));
   }

   @Test
   public void loadsAClientForAHub() {
      HubClient client = (HubClient) new HubClientFactory().load("CN=ih200-" + MAC + ",OU=Hubs,O=Example");
      assertEquals(HubID.fromMac(MAC), client.getToken().getRepresentation());
      assertTrue(client.isAuthenticated());
      assertNull(new HubClientFactory().load("CN=ih200"));
   }
}
