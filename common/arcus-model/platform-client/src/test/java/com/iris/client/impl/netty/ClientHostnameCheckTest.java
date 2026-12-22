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

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Date;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLException;
import javax.net.ssl.TrustManagerFactory;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalServerChannel;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.ssl.SslProvider;
import io.netty.util.concurrent.Future;

/**
 * The client has to refuse a platform certificate that was issued for another host. Each test
 * does a real handshake against a server whose certificate names only {@value #PLATFORM_HOST},
 * with the certificate trusted the way the client trusts its roots.
 */
public class ClientHostnameCheckTest {
   private static final String PLATFORM_HOST = "platform.example";
   private static final long DAY_MS = TimeUnit.DAYS.toMillis(1);

   private static SslContext clientContext;
   private static EventLoopGroup group;
   private static Channel server;

   @BeforeClass
   public static void startServer() throws Exception {
      KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
      generator.initialize(256);
      KeyPair keys = generator.generateKeyPair();

      X500Name name = new X500Name("CN=" + PLATFORM_HOST);
      long now = System.currentTimeMillis();
      JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
         name, BigInteger.ONE, new Date(now - DAY_MS), new Date(now + DAY_MS), name, keys.getPublic());
      builder.addExtension(Extension.subjectAlternativeName, false,
         new GeneralNames(new GeneralName(GeneralName.dNSName, PLATFORM_HOST)));
      X509Certificate certificate = new JcaX509CertificateConverter().getCertificate(
         builder.build(new JcaContentSignerBuilder("SHA256withECDSA").build(keys.getPrivate())));

      KeyStore roots = KeyStore.getInstance(KeyStore.getDefaultType());
      roots.load(null, null);
      roots.setCertificateEntry("platform", certificate);
      TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      trust.init(roots);
      clientContext = ClientTls.newClientContext(trust);

      SslContext serverContext = SslContextBuilder.forServer(keys.getPrivate(), certificate)
         .sslProvider(SslProvider.JDK)
         .build();

      group = new DefaultEventLoopGroup(2);
      server = new ServerBootstrap()
         .group(group)
         .channel(LocalServerChannel.class)
         .childHandler(new ChannelInitializer<Channel>() {
            @Override
            protected void initChannel(Channel ch) {
               ch.pipeline().addLast(serverContext.newHandler(ch.alloc()));
            }
         })
         .bind(new LocalAddress("client-hostname-check"))
         .sync()
         .channel();
   }

   @AfterClass
   public static void stopServer() throws Exception {
      if (server != null) {
         server.close().sync();
      }
      if (group != null) {
         group.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
      }
   }

   @Test
   public void connectsWhenTheCertificateNamesTheHost() throws Exception {
      assertNull(handshake(PLATFORM_HOST));
   }

   @Test
   public void refusesACertificateIssuedForAnotherHost() throws Exception {
      assertRefused("other.example", handshake("other.example"));
   }

   @Test
   public void refusesAnAddressTheCertificateDoesNotName() throws Exception {
      assertRefused("127.0.0.1", handshake("127.0.0.1"));
   }

   /** Refused in TLS, by the check that compares the certificate with the host. */
   private static void assertRefused(String host, Throwable cause) {
      assertNotNull("the handshake succeeded", cause);
      boolean tls = false;
      boolean namesHost = false;
      for (Throwable t = cause; t != null; t = t.getCause()) {
         tls |= t instanceof SSLException;
         namesHost |= String.valueOf(t.getMessage()).contains(host);
      }
      if (!tls || !namesHost) {
         throw new AssertionError("the handshake failed, but not on the host name check", cause);
      }
   }

   /** Handshakes the way Client and HttpRequester do; returns the failure, or null on success. */
   private static Throwable handshake(String host) throws Exception {
      Channel channel = new Bootstrap()
         .group(group)
         .channel(LocalChannel.class)
         .handler(new ChannelInitializer<Channel>() {
            @Override
            protected void initChannel(Channel ch) {
               ch.pipeline().addLast(clientContext.newHandler(ch.alloc(), host, 443));
            }
         })
         .connect(server.localAddress())
         .sync()
         .channel();

      try {
         Future<Channel> handshake = channel.pipeline().get(SslHandler.class).handshakeFuture();
         assertTrue("the handshake did not finish", handshake.await(10, TimeUnit.SECONDS));
         return handshake.cause();
      } finally {
         channel.close().sync();
      }
   }
}
