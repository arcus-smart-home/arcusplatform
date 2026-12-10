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

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.PortUnreachableException;
import java.net.UnknownHostException;
import java.util.Set;

import javax.net.ssl.SSLHandshakeException;

import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.core5.http.ConnectionRequestTimeoutException;

import com.google.common.collect.ImmutableSet;
import com.twilio.exception.ApiException;

/**
 * What a failed POST /Calls says about whether Twilio placed the call.
 *
 * <p>Creating a call is not idempotent: Twilio has no idempotency key for it, so sending the request
 * again after Twilio accepted it rings the person again. Only a failure that shows the call was not
 * created may be tried again.
 */
public enum TwilioCallOutcome {

   /**
    * No call was created and trying again may work: the request never left this host, or Twilio refused
    * it before acting on it (a 4xx, a 429 rate limit or a 503).
    */
   NOT_PLACED,

   /** Twilio refused the call because of the recipient's number. No call was created, and none ever will be. */
   NUMBER_REJECTED,

   /**
    * Twilio may have created the call, but nothing says whether it did: a read timeout or a dropped
    * connection after the request was sent, a 500, 502 or 504, or a success that could not be read.
    */
   AMBIGUOUS;

   // Twilio error codes for a 'To' number it will not call.
   static final Set<Integer> NUMBER_CODES = ImmutableSet.of(
         13224, // Dial: Twilio does not support calling this number or the number is invalid
         21211  // Invalid 'To' phone number
   );

   /**
    * Classifies an exception thrown while creating a call.
    *
    * @param error what was thrown
    * @param sent whether the request was handed to the HTTP transport
    * @param status the HTTP status Twilio answered with, or null if no answer arrived
    */
   public static TwilioCallOutcome of(Throwable error, boolean sent, Integer status) {
      if(!sent) {
         // building the request failed, so it never left this host
         return NOT_PLACED;
      }
      if(status != null) {
         if(status >= 200 && status < 300) {
            // Twilio created the call; reading its answer is what failed
            return AMBIGUOUS;
         }
         if(status >= 400 && status < 500) {
            // Twilio validates a call before creating it, and a 4xx means it did not create one.
            Integer code = error instanceof ApiException ? ((ApiException) error).getCode() : null;
            return NUMBER_CODES.contains(code) ? NUMBER_REJECTED : NOT_PLACED;
         }
         if(status == 503) {
            // The server could not take the request at all (RFC 9110 15.6.4). Apache HttpClient's default
            // retry strategy re-sends even a POST on a 503 for the same reason.
            return NOT_PLACED;
         }
         // 500, 502, 504: the request reached Twilio and may have created the call before it failed.
         return AMBIGUOUS;
      }
      for(Throwable cause = error; cause != null; cause = cause.getCause()) {
         if(neverConnected(cause)) {
            return NOT_PLACED;
         }
      }
      return AMBIGUOUS;
   }

   // Failures that happen before a connection to Twilio exists, so no part of the request was sent.
   private static boolean neverConnected(Throwable cause) {
      return
            // ConnectTimeoutException extends SocketTimeoutException, which on its own means a read timed out
            cause instanceof ConnectTimeoutException ||
            // includes Apache's HttpHostConnectException
            cause instanceof ConnectException ||
            cause instanceof UnknownHostException ||
            cause instanceof NoRouteToHostException ||
            cause instanceof PortUnreachableException ||
            // the TLS handshake runs while connecting, before the request is written
            cause instanceof SSLHandshakeException ||
            // no pooled connection became free in time
            cause instanceof ConnectionRequestTimeoutException;
   }
}
