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
package com.iris.notification.dispatch;

import java.time.Duration;
import java.util.function.BooleanSupplier;

/**
 * An attempt that may have been delivered even though it failed, such as a phone call Twilio may have
 * placed before its answer was lost. It is retryable, but the retry processor first waits
 * {@link #getCheckDelay()}, then asks {@link #wasDelivered()}, and only tries again if it was not.
 */
public class UnconfirmedDispatchException extends DispatchException {
   private static final long serialVersionUID = 1L;

   private final Duration checkDelay;
   private final transient BooleanSupplier deliveryCheck;

   /**
    * @param deliveryCheck answers whether the attempt was delivered after all; it answers false, rather than
    *        throwing, when it cannot tell, so that the notification is tried again
    */
   public UnconfirmedDispatchException(Exception cause, Duration checkDelay, BooleanSupplier deliveryCheck) {
      super(cause);
      this.checkDelay = checkDelay;
      this.deliveryCheck = deliveryCheck;
   }

   /** How long to wait before checking, so the provider's records can catch up. */
   public Duration getCheckDelay() {
      return checkDelay;
   }

   /** Whether the attempt was delivered after all, so it must not be tried again. */
   public boolean wasDelivered() {
      return deliveryCheck != null && deliveryCheck.getAsBoolean();
   }
}
