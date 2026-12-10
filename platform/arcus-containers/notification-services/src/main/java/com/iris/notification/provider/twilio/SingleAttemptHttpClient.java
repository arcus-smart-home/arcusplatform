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

import com.twilio.http.HttpClient;
import com.twilio.http.Request;
import com.twilio.http.Response;

/**
 * Sends one request to Twilio, once, and remembers how far it got. Use a new one for each call.
 *
 * <p>The SDK's {@link HttpClient#reliableRequest(Request)} sends a request again, up to three times in
 * all, whenever the answer is a 5xx. POST /Calls is not idempotent: a 500, 502 or 504 can come back after
 * Twilio created the call, and each re-send would ring the person again. Whether to try again is left to
 * the notification dispatcher, which only does so when the call was not placed.
 *
 * <p>The SDK reports every failure as an exception, whether it happened before the request was sent or
 * after Twilio answered. {@link #wasSent()} and {@link #getStatus()} tell those apart. The status is the
 * one on the response itself: the SDK takes it from the JSON body, which an error page from something in
 * front of Twilio, such as a load balancer's 503, does not have.
 */
final class SingleAttemptHttpClient extends HttpClient {
   private final HttpClient transport;
   private boolean sent = false;
   private Integer status = null;

   SingleAttemptHttpClient(HttpClient transport) {
      this.transport = transport;
   }

   @Override
   public Response makeRequest(Request request) {
      sent = true;
      Response response = transport.makeRequest(request);
      if(response != null) {
         status = response.getStatusCode();
      }
      return response;
   }

   @Override
   protected boolean shouldRetry(Response response, int[] retryCodes) {
      return false;
   }

   /** Whether the request was handed to the transport. If not, it never left this host. */
   boolean wasSent() {
      return sent;
   }

   /** The HTTP status Twilio answered with, or null if no answer arrived. */
   Integer getStatus() {
      return status;
   }
}
