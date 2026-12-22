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
package com.iris.client.impl.netty;

import javax.net.ssl.SSLException;
import javax.net.ssl.TrustManagerFactory;

import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;

/** TLS for the client's websocket and HTTP connections to the platform. */
final class ClientTls {

   private ClientTls() {
   }

   /**
    * A client context that trusts {@code trustManagerFactory}'s roots and checks that the
    * server's certificate names the host being connected to. The trust manager only checks
    * that the chain ends at a trusted root, so without the name check a certificate those
    * roots issued for any other domain would pass as the platform's. Handlers must be made
    * with {@link SslContext#newHandler(io.netty.buffer.ByteBufAllocator, String, int)} so
    * the engine knows the host.
    */
   static SslContext newClientContext(TrustManagerFactory trustManagerFactory) throws SSLException {
      return SslContextBuilder.forClient()
         .sslProvider(SslProvider.JDK)
         .trustManager(trustManagerFactory)
         .endpointIdentificationAlgorithm("HTTPS")
         .build();
   }
}
