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

import java.util.regex.Pattern;

import io.netty.handler.codec.http.HttpRequest;

/**
 * Formats an HTTP request for a log without the secrets it can carry. Query strings hold one-time
 * tokens ({@code /web/run?token=}) and the IVR callbacks' person, place and notification parameters,
 * so only the parameter names are kept. Headers hold the session cookie and API keys, so a request is
 * never logged whole: log {@link #describe(HttpRequest)} instead of the request.
 */
public final class RequestLog {
   private static final String HIDDEN = "<redacted>";
   // a name that looks like a client could have put a value in it prints as <param>
   private static final Pattern PARAM_NAME = Pattern.compile("[A-Za-z0-9_.\\-\\[\\]%]{1,64}");

   private RequestLog() {
   }

   /** The method and {@link #uri(String)} of a request, for a log. */
   public static String describe(HttpRequest request) {
      if(request == null) {
         return "null";
      }
      return request.method() + " " + uri(request.uri());
   }

   /** The path of a request URI with each query parameter's value hidden: {@code /web/run?token=<redacted>}. */
   public static String uri(String uri) {
      if(uri == null) {
         return null;
      }
      int fragment = uri.indexOf('#');
      if(fragment >= 0) {
         uri = uri.substring(0, fragment);
      }
      int query = uri.indexOf('?');
      if(query < 0) {
         return uri;
      }

      StringBuilder sb = new StringBuilder(uri.length()).append(uri, 0, query);
      char separator = '?';
      for(String param : uri.substring(query + 1).split("&")) {
         if(param.isEmpty()) {
            continue;
         }
         int equals = param.indexOf('=');
         sb.append(separator);
         if(equals < 0) {
            // a bare parameter may be a value on its own
            sb.append(HIDDEN);
         }
         else {
            String name = param.substring(0, equals);
            sb.append(PARAM_NAME.matcher(name).matches() ? name : "<param>").append('=').append(HIDDEN);
         }
         separator = '&';
      }
      if(separator == '?') {
         sb.append('?');
      }
      return sb.toString();
   }
}
