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

import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import javax.net.ssl.X509TrustManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.codahale.metrics.Counter;
import com.iris.core.dao.HubBlacklistDAO;
import com.iris.hubcom.server.session.HubClientFactory;
import com.iris.metrics.IrisMetricSet;
import com.iris.metrics.IrisMetrics;

public class BlackListTrustManager implements X509TrustManager {
   private final static Logger logger = LoggerFactory.getLogger(BlackListTrustManager.class);

   private static final IrisMetricSet METRICS = IrisMetrics.metrics("bridge.hub.ssl");
   // a blacklisted (revoked) hub cert showing up again is a security event
   private static final Counter CERT_BLACKLISTED = METRICS.counter("cert.blacklisted");
   private static final Counter CERT_REJECTED = METRICS.counter("cert.rejected");
   // counted only when the missing cert causes a rejection, i.e. mutual auth is required
   private static final Counter CERT_MISSING = METRICS.counter("cert.missing");
   // a hub with a genuine certificate that isn't in hub.bridge.allowed.hubs
   private static final Counter CERT_NOT_ALLOWED = METRICS.counter("cert.notallowed");

   // a hub that isn't allowed reconnects over and over, so warn about one at most this often
   private static final long NOT_ALLOWED_WARN_INTERVAL_MS = TimeUnit.MINUTES.toMillis(1);

   private final boolean mutualAuthRequired;
   private final X509TrustManager jdkTrustManager;
   private final HubBlacklistDAO hubBlacklistDAO;
   private final HubAllowlist allowlist;
   private final AtomicLong nextNotAllowedWarning = new AtomicLong();

   BlackListTrustManager(X509TrustManager jdkTrustManager, HubBlacklistDAO hubBlacklistDAO, HubAllowlist allowlist, boolean mutualAuthRequired) {
      this.jdkTrustManager = jdkTrustManager;
      this.hubBlacklistDAO = hubBlacklistDAO;
      this.allowlist = allowlist;
      this.mutualAuthRequired = mutualAuthRequired;
   }

   @Override
   public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
      if (chain == null || chain.length == 0) {
         if(mutualAuthRequired) {
            CERT_MISSING.inc();
            logger.debug("Rejecting request with no client certificates");
            throw new CertificateException("No certificate chain exists");
         } else {
            logger.debug("Accepting request with no client certificate -- mutual auth not required");
            return;
         }
      }

      if (hubBlacklistDAO.findBlacklistedHubByCertSn(chain[0].getSerialNumber().toString()) != null) {
         CERT_BLACKLISTED.inc();
         logger.warn("Rejecting blacklisted certificate [{}: {}]", chain[0].getSerialNumber(), chain[0].getSubjectDN());
         throw new CertificateException("Certficate has been revoked.");
      }

      try {
         jdkTrustManager.checkClientTrusted(chain, authType);
      } catch (CertificateException ex) {
         CERT_REJECTED.inc();
         if (chain.length > 0 && chain[0] != null) {
            logger.error("Client certificate rejected [{}]", chain[0].getSubjectDN());
         }
         throw ex;
      }

      // checked after the truststore, so only a hub with a genuine certificate gets this far
      if (allowlist.isEnabled()) {
         String hubId = HubClientFactory.hubIdFor(chain[0].getSubjectX500Principal().getName());
         if (!allowlist.isAllowed(hubId)) {
            CERT_NOT_ALLOWED.inc();
            warnNotAllowed(hubId, chain[0]);
            throw new CertificateException("Hub is not allowed to connect to this platform");
         }
      }
   }

   private void warnNotAllowed(String hubId, X509Certificate cert) {
      long now = System.currentTimeMillis();
      long next = nextNotAllowedWarning.get();
      if (now >= next && nextNotAllowedWarning.compareAndSet(next, now + NOT_ALLOWED_WARN_INTERVAL_MS)) {
         logger.warn("Refusing hub [{}] (certificate [{}]): it isn't in {}; refusals in the next minute log at debug", hubId, cert.getSubjectX500Principal().getName(), HubAllowlist.PROP_ALLOWED_HUBS);
      }
      else {
         logger.debug("Refusing hub [{}] (certificate [{}]): it isn't in {}", hubId, cert.getSubjectX500Principal().getName(), HubAllowlist.PROP_ALLOWED_HUBS);
      }
   }

   @Override
   public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
      jdkTrustManager.checkServerTrusted(chain, authType);
   }

   @Override
   public X509Certificate[] getAcceptedIssuers() {
      return jdkTrustManager.getAcceptedIssuers();
   }

}

