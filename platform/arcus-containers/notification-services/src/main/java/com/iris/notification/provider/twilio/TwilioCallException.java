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

import java.time.Instant;

/**
 * Twilio did not return a call SID. {@link #getOutcome()} says whether a call may have been placed anyway.
 */
public class TwilioCallException extends Exception {
   private static final long serialVersionUID = 1L;

   private final TwilioCallOutcome outcome;
   private final Instant sentAt;

   public TwilioCallException(TwilioCallOutcome outcome, String message, Throwable cause) {
      this(outcome, message, cause, null);
   }

   public TwilioCallException(TwilioCallOutcome outcome, String message, Throwable cause, Instant sentAt) {
      super(message, cause);
      this.outcome = outcome;
      this.sentAt = sentAt;
   }

   public TwilioCallOutcome getOutcome() {
      return outcome;
   }

   /**
    * When the request was handed to the HTTP client, just before it could have reached Twilio, or null if
    * it never was. A call it created cannot be older than this.
    */
   public Instant getSentAt() {
      return sentAt;
   }
}
