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
package com.iris.bridge.server.http;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;

public class RequestLogTest {

   @Test
   public void testPathWithoutQueryIsUnchanged() {
      assertEquals("/person/ChangePassword", RequestLog.uri("/person/ChangePassword"));
      assertEquals("/", RequestLog.uri("/"));
      assertNull(RequestLog.uri(null));
   }

   @Test
   public void testQueryValuesAreHidden() {
      assertEquals("/web/run?token=<redacted>", RequestLog.uri("/web/run?token=0a1b2c3d4e"));
      assertEquals("/ivr/request?notificationId=<redacted>&personId=<redacted>&placeId=<redacted>",
            RequestLog.uri("/ivr/request?notificationId=n1&personId=p2&placeId=p3"));
      assertEquals("/oauth/authorize?state=<redacted>&code=<redacted>", RequestLog.uri("/oauth/authorize?state=&code=xyz#frag"));
   }

   @Test
   public void testSafeParameterValuesAreShown() {
      assertEquals("/client?v=2.14.0", RequestLog.uri("/client?v=2.14.0"));
      assertEquals("/bounce?os=ios&version=17.1&token=<redacted>", RequestLog.uri("/bounce?os=ios&version=17.1&token=0a1b2c3d4e"));
      assertEquals("/ivr/script?script=alarm.smoke.triggered&step=submitAck&Digits=<redacted>&personId=<redacted>&_deviceName=<redacted>",
            RequestLog.uri("/ivr/script?script=alarm.smoke.triggered&step=submitAck&Digits=1234&personId=p2&_deviceName=Porch"));
      assertEquals("/oauth/authorize?client_id=app&response_type=code&scope=read+write&state=<redacted>&redirect_uri=<redacted>",
            RequestLog.uri("/oauth/authorize?client_id=app&response_type=code&scope=read+write&state=s1&redirect_uri=https%3A%2F%2Fexample.com"));
   }

   @Test
   public void testSafeParametersWithOddValuesAreHidden() {
      // names match exactly, and only short, plain values print
      assertEquals("/x?V=<redacted>", RequestLog.uri("/x?V=1"));
      assertEquals("/x?action=<redacted>", RequestLog.uri("/x?action=<b>"));
      StringBuilder longValue = new StringBuilder();
      for(int i = 0; i < 65; i++) {
         longValue.append('a');
      }
      assertEquals("/x?v=<redacted>", RequestLog.uri("/x?v=" + longValue));
      assertEquals("/x?v=", RequestLog.uri("/x?v="));
   }

   @Test
   public void testParametersThatCouldBeValuesAreHidden() {
      // a bare parameter, or a name no client would choose, may itself be a secret
      assertEquals("/x?<redacted>", RequestLog.uri("/x?0a1b2c3d4e"));
      assertEquals("/x?<param>=<redacted>&a=<redacted>", RequestLog.uri("/x?pass word=1&a=2"));
      assertEquals("/x?", RequestLog.uri("/x?"));
      assertEquals("/x?a=<redacted>", RequestLog.uri("/x?&&a=1"));
   }

   @Test
   public void testDescribeLeavesOutHeaders() {
      DefaultFullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/web/run?token=0a1b2c3d4e");
      req.headers().set(HttpHeaderNames.COOKIE, "irisAuthToken=session-5e6f7a8b");
      try {
         String described = RequestLog.describe(req);
         assertEquals("GET /web/run?token=<redacted>", described);
         assertFalse(described, described.contains("session-5e6f7a8b"));
      }
      finally {
         req.release();
      }
   }
}
