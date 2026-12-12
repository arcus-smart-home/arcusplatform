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

import com.google.common.base.Preconditions;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.google.inject.name.Named;

/**
 * Timeouts for requests to Twilio, and the wait before an unclear alarm call is looked for in Twilio's call
 * log. The SDK's default timeouts are 30.5 seconds to connect and 30 to read, each attempt, which held an
 * alarm call for a minute before it could even be retried.
 */
@Singleton
public class TwilioHttpConfig {

   /**
    * Reaching api.twilio.com normally takes a few tens of milliseconds. Five seconds still covers two lost
    * SYNs (TCP resends at one and three seconds). A failed connect is safe to retry, so giving up sooner
    * brings the retry sooner. Also used as the wait for a free pooled connection.
    */
   public static final int DEFAULT_CONNECT_TIMEOUT_MS = 5000;

   /**
    * POST /Calls only queues the call; ringing happens afterwards, and Twilio usually answers within a
    * second. A read timeout is ambiguous: an alarm call is placed again only if Twilio's call log does not
    * show it, and any other call is treated as placed. Fifteen seconds leaves a slow Twilio room to answer
    * while bounding how long a dispatcher thread waits.
    */
   public static final int DEFAULT_READ_TIMEOUT_MS = 15000;

   /**
    * How long to wait after an alarm call Twilio did not confirm before looking for it in Twilio's call log.
    * Twilio normally dials within a second or two, and the lookup only finds a call once it has started.
    */
   public static final long DEFAULT_VERIFY_DELAY_MS = 15000;

   @Inject(optional = true) @Named("twilio.connectTimeoutMs")
   private int connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS;

   @Inject(optional = true) @Named("twilio.readTimeoutMs")
   private int readTimeoutMs = DEFAULT_READ_TIMEOUT_MS;

   @Inject(optional = true) @Named("twilio.verifyDelayMs")
   private long verifyDelayMs = DEFAULT_VERIFY_DELAY_MS;

   public int getConnectTimeoutMs() {
      Preconditions.checkState(connectTimeoutMs > 0, "twilio.connectTimeoutMs must be greater than 0, got %s", connectTimeoutMs);
      return connectTimeoutMs;
   }

   public int getReadTimeoutMs() {
      Preconditions.checkState(readTimeoutMs > 0, "twilio.readTimeoutMs must be greater than 0, got %s", readTimeoutMs);
      return readTimeoutMs;
   }

   public long getVerifyDelayMs() {
      Preconditions.checkState(verifyDelayMs >= 0, "twilio.verifyDelayMs must not be negative, got %s", verifyDelayMs);
      return verifyDelayMs;
   }
}
