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
