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
package com.iris.agent.gateway;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.Security;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Collection;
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
import org.eclipse.jdt.annotation.Nullable;
import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.junit.runners.Parameterized.Parameters;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalServerChannel;
import io.netty.handler.ssl.OpenSsl;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.ssl.SslProvider;
import io.netty.util.concurrent.Future;

/**
 * The gateway has to refuse a platform certificate that was issued for another host, with
 * both TLS providers it can run on. Each test does a real handshake against a server whose
 * certificate names only {@value #PLATFORM_HOST}, trusted the way the hub trusts its roots.
 */
@RunWith(Parameterized.class)
public class GatewayHostnameCheckTest {
   private static final String PLATFORM_HOST = "platform.example";
   private static final long DAY_MS = TimeUnit.DAYS.toMillis(1);

   @Parameters(name = "{0}")
   public static Collection<Object[]> providers() {
      return Arrays.asList(new Object[][] {
         { SslProvider.JDK },
         { SslProvider.OPENSSL },
      });
   }

   private static X509Certificate certificate;
   private static EventLoopGroup group;
   private static Channel server;

   private final SslProvider provider;

   public GatewayHostnameCheckTest(SslProvider provider) {
      this.provider = provider;
   }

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
      certificate = new JcaX509CertificateConverter().getCertificate(
         builder.build(new JcaContentSignerBuilder("SHA256withECDSA").build(keys.getPrivate())));

      SslContext serverContext = SslContextBuilder.forServer(keys.getPrivate(), certificate)
         .sslProvider(SslProvider.JDK)
         .build();

      group = new DefaultEventLoopGroup(2);
      server = new ServerBootstrap()
         .group(group)
         .channel(LocalServerChannel.class)
         .childHandler(new ChannelInitializer<Channel>() {
            @Override
            protected void initChannel(@Nullable Channel ch) {
               if (ch == null) {
                  throw new NullPointerException("ch");
               }
               ch.pipeline().addLast(serverContext.newHandler(ch.alloc()));
            }
         })
         .bind(new LocalAddress("gateway-hostname-check"))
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

   @Before
   public void requireProvider() {
      if (provider != SslProvider.OPENSSL) {
         return;
      }

      // The test classpath carries the OpenSSL library for x86_64 only. There it has to load,
      // so that the OpenSSL tests can't be skipped without anyone noticing.
      String arch = System.getProperty("os.arch");
      if ("amd64".equals(arch) || "x86_64".equals(arch)) {
         assertTrue("OpenSSL is not available: " + OpenSsl.unavailabilityCause(), OpenSsl.isAvailable());
      } else {
         Assume.assumeTrue("no OpenSSL library for " + arch, OpenSsl.isAvailable());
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

   @Test
   public void describesAMissingFailure() {
      assertEquals("unknown", GatewayConnection.describeHandshakeFailure(null));
   }

   /** Refused in TLS, and the gateway's one-line log message names the host that didn't match. */
   private static void assertRefused(String host, @Nullable Throwable cause) {
      assertNotNull("the handshake succeeded", cause);
      boolean tls = false;
      for (Throwable t = cause; t != null; t = t.getCause()) {
         tls |= t instanceof SSLException;
      }
      if (!tls) {
         throw new AssertionError("the handshake failed, but not in TLS", cause);
      }

      String description = GatewayConnection.describeHandshakeFailure(cause);
      assertTrue("the log message does not name " + host + ": " + description, description.contains(host));
   }

   /** The handshake's failure, or null if it succeeded. */
   @Nullable
   private Throwable handshake(String host) throws Exception {
      SslContext context = clientContext();
      Channel channel = new Bootstrap()
         .group(group)
         .channel(LocalChannel.class)
         .handler(new ChannelInitializer<Channel>() {
            @Override
            protected void initChannel(@Nullable Channel ch) {
               if (ch == null) {
                  throw new NullPointerException("ch");
               }
               ch.pipeline().addLast(new SslHandler(GatewayConnection.newClientEngine(context, ch.alloc(), host, 443)));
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

   /** Trusts the test certificate the way GatewayNetty's two providers trust the hub's roots. */
   private SslContext clientContext() throws Exception {
      if (provider == SslProvider.OPENSSL) {
         return GatewayNetty.openssl().get().trustManager(certificate).build();
      }

      KeyStore roots = KeyStore.getInstance("JKS");
      roots.load(null, null);
      roots.setCertificateEntry("platform", certificate);

      String algorithm = Security.getProperty("ssl.TrustManagerFactory.algorithm");
      TrustManagerFactory factory = TrustManagerFactory.getInstance(algorithm == null ? "SunX509" : algorithm);
      factory.init(roots);
      return GatewayNetty.jdk().get().trustManager(factory).build();
   }
}
