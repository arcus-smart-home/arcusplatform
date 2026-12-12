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

import java.util.Set;

import com.google.common.collect.ImmutableSet;
import com.twilio.exception.ApiException;

/**
 * What a failed POST /Calls says about whether Twilio placed the call.
 *
 * <p>Creating a call is not idempotent: Twilio has no idempotency key for it, so sending the request
 * again after Twilio accepted it rings the person again. Only a failure that shows the call was not
 * created may be tried again straight away; an {@link #AMBIGUOUS} alarm call is tried again only once
 * Twilio's call log does not show it.
 */
public enum TwilioCallOutcome {

   /**
    * No call was created and trying again may work: the request never reached Twilio because no connection
    * was made (a proxy refusing the tunnel included, whatever its status), or Twilio refused it before acting
    * on it (a 4xx, a 429 rate limit or a 503).
    */
   NOT_PLACED,

   /** Twilio refused the call because of the recipient's number. No call was created, and none ever will be. */
   NUMBER_REJECTED,

   /**
    * Twilio said it can't reach or may not call the recipient's number. No call was created. That is one
    * person's number rather than the account, but it can clear, so an alarm call is tried again, like a
    * {@link #REJECTED} one; any other call ends as for a {@link #NUMBER_REJECTED} number.
    */
   NUMBER_UNREACHABLE,

   /**
    * Twilio refused the call because of the credentials, the state of the account or its permissions, such
    * as a 401, an inactive account or missing geographic permissions. No call was created. This usually
    * needs someone to fix the account, but during a Twilio incident the same answers can come back for a
    * while, so an alarm call is tried again. Geographic permissions depend on the country called, so one
    * person's number can cause those.
    */
   REJECTED,

   /**
    * Twilio refused a value this service sends with every call: the callback URL, the caller ID or the
    * application SID, or the request could not even be built. No call was created, and none to anyone
    * will be until the setting is fixed, so trying again is pointless.
    */
   MISCONFIGURED,

   /**
    * Twilio may have created the call, but nothing says whether it did: a read timeout or a dropped
    * connection after the connection was made, a 500, 502 or 504, or a success that could not be read.
    */
   AMBIGUOUS;

   // Twilio error codes for a 'To' number it will not call.
   static final Set<Integer> NUMBER_CODES = ImmutableSet.of(
         13223, // Dial: Invalid phone number format
         13224, // Dial: Twilio does not support calling this number or the number is invalid
         13225, // Dial: Forbidden phone number
         13226, // Dial: Invalid country code
         21211, // Invalid 'To' phone number
         21217, // Phone number does not appear to be valid
         21401  // Invalid phone number
   );

   // Twilio error codes for a 'To' number it can't reach or may not call for now. These can clear, so an alarm
   // call is tried again.
   static final Set<Integer> UNREACHABLE_NUMBER_CODES = ImmutableSet.of(
         21214, // 'To' phone number cannot be reached
         21216  // Account not allowed to call this phone number
   );

   // Twilio error codes for a call refused because of the credentials, the account or its permissions. These
   // can clear, so an alarm call is tried again.
   static final Set<Integer> REJECTED_CODES = ImmutableSet.of(
         10001, // Account is not active
         10002, // Trial account does not support this feature
         13227, // Dial: No international authorization
         20003, // Authentication error: bad account SID or auth token
         20005, // Account not active
         20008, // Test credentials cannot reach this resource
         20404, // Resource not found, such as a wrong account SID
         21203, // International calling not enabled
         21210, // 'From' phone number not verified
         21215, // Geo permissions do not allow calling this number
         21219  // 'To' phone number not verified (trial account)
   );

   // Twilio error codes for a setting this service sends unchanged with every call, so no retry can succeed.
   static final Set<Integer> MISCONFIGURED_CODES = ImmutableSet.of(
         21205, // Url is not a valid URL: twilio.callback.serverurl or twilio.fallbackUrl
         21212, // Invalid 'From' phone number: twilio.account.from
         21213, // 'From' phone number is required: twilio.account.from
         21218  // Invalid ApplicationSid: twilio.applicationSid
   );

   // Unauthorized, forbidden and not found: the credentials or the account SID are wrong, whatever the body says.
   static final Set<Integer> REJECTED_STATUSES = ImmutableSet.of(401, 403, 404);

   /**
    * Classifies an exception thrown while creating a call.
    *
    * @param error what was thrown
    * @param connected whether a connection to Twilio was made and the request was about to be written, as
    *        {@link SingleAttemptHttpClient#wasConnected()} reports it
    * @param status the HTTP status of the answer, or null if no answer arrived; without a connection, the
    *        status of a proxy's refusal to open the tunnel
    */
   public static TwilioCallOutcome of(Throwable error, boolean connected, Integer status) {
      if(!connected) {
         // Nothing was written to Twilio, whatever the exception: through the production proxy a TLS handshake
         // that times out in the tunnel, or a CONNECT answered too slowly, is a plain SocketTimeoutException,
         // just like a read timeout after sending. A status here is the proxy's own answer to a CONNECT it
         // refused, such as a 502, which Apache HttpClient hands back as the response; it is not Twilio's.
         return NOT_PLACED;
      }
      if(status != null) {
         if(status >= 200 && status < 300) {
            // Twilio created the call; reading its answer is what failed
            return AMBIGUOUS;
         }
         if(status >= 400 && status < 500) {
            // Twilio validates a call before creating it, and a 4xx means it did not create one. Codes not
            // known to be permanent are tried again: that cannot ring anyone twice.
            Integer code = error instanceof ApiException ? ((ApiException) error).getCode() : null;
            if(NUMBER_CODES.contains(code)) {
               return NUMBER_REJECTED;
            }
            if(MISCONFIGURED_CODES.contains(code)) {
               return MISCONFIGURED;
            }
            if(UNREACHABLE_NUMBER_CODES.contains(code)) {
               return NUMBER_UNREACHABLE;
            }
            if(REJECTED_CODES.contains(code) || REJECTED_STATUSES.contains(status)) {
               return REJECTED;
            }
            return NOT_PLACED;
         }
         if(status == 503) {
            // The server could not take the request at all (RFC 9110 15.6.4). Apache HttpClient's default
            // retry strategy re-sends even a POST on a 503 for the same reason.
            return NOT_PLACED;
         }
         // 500, 502, 504: the request reached Twilio and may have created the call before it failed.
         return AMBIGUOUS;
      }
      // No answer after the connection was made: the request may have reached Twilio. A read timeout, a reset
      // or a NoHttpResponseException.
      return AMBIGUOUS;
   }
}
