/*
 * Copyright 2026 Arcus Project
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
package com.iris.notification.provider.twilio;

import org.apache.hc.client5.http.classic.ExecChainHandler;

import com.twilio.http.HttpClient;
import com.twilio.http.Request;
import com.twilio.http.Response;

/**
 * Sends one request to Twilio, once, and remembers how far it got. Use a new one for each request.
 *
 * <p>The SDK's {@link HttpClient#reliableRequest(Request)} sends a request again, up to three times in
 * all, whenever the answer is a 5xx. POST /Calls is not idempotent: a 500, 502 or 504 can come back after
 * Twilio created the call, and each re-send would ring the person again. Whether to try again is left to
 * the notification dispatcher, which only does so when the call was not placed or, for an alarm call,
 * after checking Twilio's call log.
 *
 * <p>The SDK reports every failure as an exception, whether it happened before the request was sent or
 * after Twilio answered. {@link #wasConnected()} and {@link #getStatus()} tell those apart. The status is
 * the one on the response itself: the SDK takes it from the JSON body, which an error page from something
 * in front of Twilio, such as a load balancer's 503, does not have. A response can arrive without a
 * connection to Twilio: when a proxy refuses to open the tunnel, Apache HttpClient returns the proxy's answer
 * to the CONNECT as the response, and only the connection marker shows that nothing was sent.
 */
final class SingleAttemptHttpClient extends HttpClient {
   // the attempt running on this thread; the SDK and Apache HttpClient run a request on the calling thread
   private static final ThreadLocal<SingleAttemptHttpClient> CURRENT = new ThreadLocal<>();

   /**
    * An Apache HttpClient exec interceptor to be placed right after {@code ChainElement.CONNECT}. That
    * element leases a connection and, if it is new, connects it: the TCP connect, a CONNECT tunnel through
    * a proxy and the TLS handshake. Reaching this interceptor means all of that worked and the request is
    * about to be written, so any failure before it was a failure to reach Twilio at all.
    */
   static final ExecChainHandler MARK_CONNECTED = (request, scope, chain) -> {
      markConnected();
      return chain.proceed(request, scope);
   };

   private final HttpClient transport;
   private volatile boolean connected = false;
   private volatile Integer status = null;

   SingleAttemptHttpClient(HttpClient transport) {
      this.transport = transport;
   }

   /**
    * Records that the request running on this thread has a connection to Twilio, so it may be sent. For
    * {@link #MARK_CONNECTED}, and for tests whose transport stands in for Apache HttpClient.
    */
   static void markConnected() {
      SingleAttemptHttpClient attempt = CURRENT.get();
      if(attempt != null) {
         attempt.connected = true;
      }
   }

   @Override
   public Response makeRequest(Request request) {
      CURRENT.set(this);
      try {
         Response response = transport.makeRequest(request);
         if(response != null) {
            status = response.getStatusCode();
         }
         return response;
      }
      finally {
         CURRENT.remove();
      }
   }

   @Override
   protected boolean shouldRetry(Response response, int[] retryCodes) {
      return false;
   }

   /**
    * Whether a connection to Twilio was made and the request was about to be written. If not, the request
    * never reached Twilio: it could not be built, no pooled connection came free, or connecting, the proxy
    * tunnel or the TLS handshake failed. A status without a connection is a proxy refusing the tunnel.
    */
   boolean wasConnected() {
      return connected;
   }

   /**
    * The HTTP status of the answer, or null if no answer arrived. It is Twilio's (or a load balancer's in
    * front of it) when {@link #wasConnected()}, and otherwise the proxy's refusal to open the tunnel.
    */
   Integer getStatus() {
      return status;
   }
}
