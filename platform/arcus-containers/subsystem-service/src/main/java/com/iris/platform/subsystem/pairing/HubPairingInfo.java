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
package com.iris.platform.subsystem.pairing;

import com.iris.platform.subsystem.pairing.state.PairingStateName;

public class HubPairingInfo {
	
	private final PairingStateName pending;
	private final String productAddress;
	private final long version;
	// epoch millis, 0 for one saved before this was added
	private final long expires;
	
	public HubPairingInfo(
			PairingStateName pending,
			String productAddress,
			long version,
			long expires
	) {
		this.pending = pending;
		this.productAddress = productAddress;
		this.version = version;
		this.expires = expires;
	}

	public PairingStateName getPending() {
		return pending;
	}

	public String getProductAddress() {
		return productAddress;
	}

	public long getVersion() {
		return version;
	}

	public long getExpires() {
		return expires;
	}

	/** Whether the hub has had its chance to answer. One saved without an expiry has. */
	public boolean isExpired(long now) {
		return now >= expires;
	}

	@Override
	public String toString() {
		return "HubPairingInfo [pending=" + pending + ", productAddress=" + productAddress + ", version=" + version + ", expires=" + expires + "]";
	}
	
}

