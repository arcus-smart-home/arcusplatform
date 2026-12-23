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

import java.security.KeyStore;
import java.security.Security;

import javax.net.ssl.ManagerFactoryParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.iris.bridge.server.config.BridgeServerConfig;
import com.iris.bridge.server.ssl.BridgeServerTrustManagerFactory;
import com.iris.bridge.server.ssl.KeyStoreLoader;
import com.iris.core.dao.HubBlacklistDAO;

import io.netty.handler.ssl.util.SimpleTrustManagerFactory;

@Singleton
public class HubTrustManagerFactoryImpl implements BridgeServerTrustManagerFactory {
   private final static Logger logger = LoggerFactory.getLogger(HubTrustManagerFactoryImpl.class);
   private final TrustManagerFactory trustManagerFactory;
   private final HubBlacklistDAO hubBlacklistDAO;
   private final HubAllowlist allowlist;
   private final boolean mutualAuthRequired;

   @Inject
   public HubTrustManagerFactoryImpl(BridgeServerConfig serverConfig, TrustConfig trustConfig, HubBlacklistDAO hubBlacklistDAO, HubAllowlist allowlist) throws Exception {
      checkAllowlistCanBeEnforced(serverConfig, trustConfig, allowlist);

      String fp = trustConfig.getTlsServerTruststoreFilepath();
      String ps = trustConfig.getTlsServerTruststorePassword();
      if (serverConfig.isTlsServer() && fp != null && ps != null) {

         KeyStore truststore = KeyStoreLoader.loadKeyStore(fp, ps);
         String algorithm = Security.getProperty("ssl.TrustManagerFactory.algorithm");
         if (algorithm == null) {
            algorithm = "SunX509";
         }
         trustManagerFactory = TrustManagerFactory.getInstance(algorithm);
         trustManagerFactory.init(truststore);
      }
      else {
         logger.info("skipping trust manager factory initializaion, not configured");
         trustManagerFactory = null;
      }

      this.hubBlacklistDAO = hubBlacklistDAO;
      this.allowlist = allowlist;
      this.mutualAuthRequired = serverConfig.isTlsNeedClientAuth();
   }

   /**
    * The allowlist is checked against the client certificate during the TLS handshake, so it can
    * only be enforced when this bridge terminates TLS itself and requires a certificate. Refuses
    * to start otherwise, rather than run with a list that is silently ignored.
    */
   static void checkAllowlistCanBeEnforced(BridgeServerConfig serverConfig, TrustConfig trustConfig, HubAllowlist allowlist) {
      if (!allowlist.isEnabled()) {
         return;
      }
      if (
            !serverConfig.isTlsServer() ||
            !serverConfig.isTlsNeedClientAuth() ||
            serverConfig.isAllowForwardedSsl() ||
            trustConfig.getTlsServerTruststoreFilepath() == null ||
            trustConfig.getTlsServerTruststorePassword() == null
      ) {
         throw new IllegalStateException(
               HubAllowlist.PROP_ALLOWED_HUBS + " is set, but it can only be enforced with tls.server=true, tls.need.client.auth=true, " +
               "allow.forwardedssl=false and a truststore (tls.server.truststore.filepath and tls.server.truststore.password)"
         );
      }
      logger.info("Accepting only the {} hubs in {}", allowlist.size(), HubAllowlist.PROP_ALLOWED_HUBS);
   }

   @Override
   public TrustManagerFactory getTrustManagerFactory() {
      X509TrustManager x509 = null;
      for (TrustManager trustManager : trustManagerFactory.getTrustManagers()) {
         if (trustManager instanceof X509TrustManager) {
            x509 = (X509TrustManager)trustManager;
            break;
         }
      }

      if (x509 == null) {
         throw new RuntimeException("No x509 trust managers were returned by the JDK.");
      }

      return new InternalTrustManagerFactory(x509, hubBlacklistDAO, allowlist, mutualAuthRequired);
   }

   private static final class InternalTrustManagerFactory extends SimpleTrustManagerFactory {
      private final X509TrustManager x509;
      private final HubBlacklistDAO hubBlacklistDAO;
      private final HubAllowlist allowlist;
      private final boolean mutualAuthRequired;

      public InternalTrustManagerFactory(X509TrustManager x509, HubBlacklistDAO hubBlacklistDAO, HubAllowlist allowlist, boolean mutualAuthRequired) {
         this.x509 = x509;
         this.hubBlacklistDAO = hubBlacklistDAO;
         this.allowlist = allowlist;
         this.mutualAuthRequired = mutualAuthRequired;
      }

      @Override
      protected TrustManager[] engineGetTrustManagers() {
         return new TrustManager[] { new BlackListTrustManager(x509, hubBlacklistDAO, allowlist, mutualAuthRequired) };
      }

      @Override
      protected void engineInit(KeyStore keyStore) throws Exception {
      }

      @Override
      protected void engineInit(ManagerFactoryParameters managerFactoryParameters) throws Exception {
      }
   }
}

