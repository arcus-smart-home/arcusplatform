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
import static org.junit.Assert.fail;

import java.math.BigInteger;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

import javax.net.ssl.X509TrustManager;
import javax.security.auth.x500.X500Principal;

import org.easymock.EasyMock;
import org.junit.Before;
import org.junit.Test;

import com.codahale.metrics.Counter;
import com.iris.core.dao.HubBlacklistDAO;
import com.iris.metrics.IrisMetrics;
import com.iris.util.HubID;

public class BlackListTrustManagerAllowlistTest {
   private static final String MAC = "00:11:22:33:44:55";
   private static final String HUB_ID = HubID.fromMac(MAC);
   private static final String NOT_ALLOWED = "bridge.hub.ssl.cert.notallowed";

   private X509TrustManager jdkTrustManager;
   private HubBlacklistDAO blacklist;

   @Before
   public void setUp() {
      jdkTrustManager = EasyMock.createNiceMock(X509TrustManager.class);
      blacklist = EasyMock.createNiceMock(HubBlacklistDAO.class);
      EasyMock.replay(blacklist);
   }

   @Test
   public void noListAcceptsAnyTrustedHub() throws Exception {
      EasyMock.replay(jdkTrustManager);
      trustManager(new HubAllowlist()).checkClientTrusted(chain("CN=ih200-" + MAC + ",OU=Hubs,O=Example"), "RSA");
   }

   @Test
   public void acceptsAListedHub() throws Exception {
      EasyMock.replay(jdkTrustManager);
      long before = counterValue(NOT_ALLOWED);
      trustManager(new HubAllowlist("XYZ-0042," + HUB_ID)).checkClientTrusted(chain("CN=ih200-" + MAC + ",OU=Hubs,O=Example"), "RSA");
      assertEquals(before, counterValue(NOT_ALLOWED));
   }

   @Test
   public void acceptsAListedV3Hub() throws Exception {
      EasyMock.replay(jdkTrustManager);
      trustManager(new HubAllowlist(HUB_ID)).checkClientTrusted(chain("CN=ih300-" + MAC + ",OU=Hubs,O=Example"), "RSA");
   }

   @Test
   public void refusesAHubThatIsNotListed() throws Exception {
      EasyMock.replay(jdkTrustManager);
      long before = counterValue(NOT_ALLOWED);
      assertRefused(trustManager(new HubAllowlist("XYZ-0042")), chain("CN=ih200-" + MAC + ",OU=Hubs,O=Example"));
      assertEquals(before + 1, counterValue(NOT_ALLOWED));
   }

   @Test
   public void refusesATrustedCertificateThatNamesNoHub() throws Exception {
      EasyMock.replay(jdkTrustManager);
      long before = counterValue(NOT_ALLOWED);
      assertRefused(trustManager(new HubAllowlist(HUB_ID)), chain("CN=not-a-hub,O=Example"));
      assertRefused(trustManager(new HubAllowlist(HUB_ID)), chain("OU=Hubs,O=Example"));
      assertEquals(before + 2, counterValue(NOT_ALLOWED));
   }

   @Test
   public void theTruststoreStillDecidesFirst() throws Exception {
      // a listed hub with a certificate the truststore refuses is still refused, and isn't
      // counted as a hub missing from the list
      jdkTrustManager.checkClientTrusted(EasyMock.anyObject(), EasyMock.anyString());
      EasyMock.expectLastCall().andThrow(new CertificateException("untrusted"));
      EasyMock.replay(jdkTrustManager);
      long before = counterValue(NOT_ALLOWED);
      try {
         trustManager(new HubAllowlist(HUB_ID)).checkClientTrusted(chain("CN=ih200-" + MAC + ",OU=Hubs,O=Example"), "RSA");
         fail("accepted a certificate the truststore refused");
      }
      catch (CertificateException expected) {
         assertEquals("untrusted", expected.getMessage());
      }
      assertEquals(before, counterValue(NOT_ALLOWED));
   }

   private BlackListTrustManager trustManager(HubAllowlist allowlist) {
      return new BlackListTrustManager(jdkTrustManager, blacklist, allowlist, true);
   }

   private static void assertRefused(BlackListTrustManager trustManager, X509Certificate[] chain) {
      try {
         trustManager.checkClientTrusted(chain, "RSA");
         fail("accepted " + chain[0].getSubjectX500Principal());
      }
      catch (CertificateException expected) {
         // refused
      }
   }

   private static X509Certificate[] chain(String subject) {
      X509Certificate cert = EasyMock.createNiceMock(X509Certificate.class);
      EasyMock.expect(cert.getSubjectX500Principal()).andReturn(new X500Principal(subject)).anyTimes();
      EasyMock.expect(cert.getSerialNumber()).andReturn(BigInteger.ONE).anyTimes();
      EasyMock.replay(cert);
      return new X509Certificate[] { cert };
   }

   private static long counterValue(String name) {
      Counter counter = IrisMetrics.registry().getCounters().get(name);
      return counter == null ? 0 : counter.getCount();
   }
}
