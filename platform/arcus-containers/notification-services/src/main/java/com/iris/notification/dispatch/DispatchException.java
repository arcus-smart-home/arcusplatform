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
package com.iris.notification.dispatch;

/**
 * A technical problem delivering a notification. The dispatcher tries it again later unless
 * {@link #isRetryable()} is false.
 */
public class DispatchException extends Exception {
	private static final long serialVersionUID = 1L;

	private final boolean retryable;
	private final boolean possiblyDelivered;

	public DispatchException () {
		super();
		this.retryable = true;
		this.possiblyDelivered = false;
	}

	public DispatchException (String message) {
		super(message);
		this.retryable = true;
		this.possiblyDelivered = false;
	}

	public DispatchException (Exception exception) {
		super(exception);
		this.retryable = true;
		this.possiblyDelivered = false;
	}

	private DispatchException (Exception exception, boolean retryable, boolean possiblyDelivered) {
		super(exception);
		this.retryable = retryable;
		this.possiblyDelivered = possiblyDelivered;
	}

	/**
	 * A failure that trying again will not fix, such as a provider rejecting its credentials.
	 */
	public static DispatchException permanent(Exception exception) {
		return new DispatchException(exception, false, false);
	}

	/**
	 * An attempt that may have been delivered even though it failed, such as a phone call Twilio may have
	 * placed before its answer was lost, and that must not be tried again the same way. It is not retryable,
	 * and it is not a failure to deliver: the priority strategy moves on to the next method, which cannot
	 * repeat it, and no strategy records it as a final failure.
	 */
	public static DispatchException possiblyDelivered(Exception exception) {
		return new DispatchException(exception, false, true);
	}

	public boolean isRetryable() {
		return retryable;
	}

	/** Whether the attempt may have been delivered anyway; see {@link #possiblyDelivered}. */
	public boolean isPossiblyDelivered() {
		return possiblyDelivered;
	}
}

