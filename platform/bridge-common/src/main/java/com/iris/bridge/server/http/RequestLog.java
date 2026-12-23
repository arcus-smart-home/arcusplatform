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

import java.util.Set;
import java.util.regex.Pattern;

import com.google.common.collect.ImmutableSet;
import com.iris.bridge.server.netty.BridgeHeaders;

import io.netty.handler.codec.http.HttpRequest;

/**
 * Formats an HTTP request for a log without the secrets it can carry. Query strings hold one-time
 * tokens ({@code /web/run?token=}), OAuth codes and the IVR callbacks' notification parameters, so
 * only the parameter names are kept, apart from the values of a few parameters known to hold nothing
 * secret ({@link #SAFE_PARAMS}). Headers hold the session cookie and API keys, so a request is never
 * logged whole: log {@link #describe(HttpRequest)} instead of the request.
 */
public final class RequestLog {
   private static final String HIDDEN = "<redacted>";
   // a name that looks like a client could have put a value in it prints as <param>
   private static final Pattern PARAM_NAME = Pattern.compile("[A-Za-z0-9_.\\-\\[\\]%]{1,64}");
   // a value of a safe parameter prints only when it is short and plain
   private static final Pattern SAFE_VALUE = Pattern.compile("[A-Za-z0-9_.\\-:%+]{0,64}");

   /**
    * Parameters whose values print: the client version, the session action, the app bounce's OS
    * and version, the IVR script, step, retry count, notification time and Twilio call status, the
    * OAuth client id, response type and scope, and an OAuth error. Names are matched exactly.
    */
   static final Set<String> SAFE_PARAMS = ImmutableSet.of(
         BridgeHeaders.PARAM_CLIENT_VERSION, "action",
         "os", "version",
         "script", "step", "retryCount", "notificationTimestamp", "CallStatus", "AnsweredBy",
         "client_id", "response_type", "scope", "error"
   );

   private RequestLog() {
   }

   /** The method and {@link #uri(String)} of a request, for a log. */
   public static String describe(HttpRequest request) {
      if(request == null) {
         return "null";
      }
      return request.method() + " " + uri(request.uri());
   }

   /**
    * The path of a request URI with each query parameter's value hidden ({@code /web/run?token=<redacted>}),
    * unless the parameter is one of {@link #SAFE_PARAMS} ({@code /client?v=2.14}).
    */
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
            String value = param.substring(equals + 1);
            if(!PARAM_NAME.matcher(name).matches()) {
               sb.append("<param>=").append(HIDDEN);
            }
            else if(SAFE_PARAMS.contains(name) && SAFE_VALUE.matcher(value).matches()) {
               sb.append(name).append('=').append(value);
            }
            else {
               sb.append(name).append('=').append(HIDDEN);
            }
         }
         separator = '&';
      }
      if(separator == '?') {
         sb.append('?');
      }
      return sb.toString();
   }
}
