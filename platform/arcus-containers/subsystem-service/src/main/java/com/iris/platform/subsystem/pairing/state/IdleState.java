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
package com.iris.platform.subsystem.pairing.state;

import java.util.Date;
import java.util.Optional;

import com.iris.common.subsystem.SubsystemContext;
import com.iris.messages.capability.PairingSubsystemCapability;
import com.iris.messages.model.subs.PairingSubsystemModel;
import com.iris.platform.pairing.PairingDuration;
import com.iris.platform.subsystem.pairing.HubPairingInfo;
import com.iris.platform.subsystem.pairing.PairingUtils;
import com.iris.platform.subsystem.pairing.ProductLoaderForPairing.ProductCacheInfo;
import com.iris.platform.subsystem.pairing.S2PinPairing;

public class IdleState extends PairingState {

	IdleState() {
		super(PairingStateName.Idle);
	}

	@Override
	public String onEnter(SubsystemContext<PairingSubsystemModel> context) {
		context.model().setPairingMode(PairingSubsystemCapability.PAIRINGMODE_IDLE);
		context.model().setSearchProductAddress("");
		ProductCacheInfo.clear(context);
		context.model().setSearchDeviceFound(false);
		context.model().setSearchIdle(false);
		context.model().setSearchIdleTimeout(PairingUtils.DEFAULT_TIMEOUT);
		context.model().setSearchTimeout(PairingUtils.DEFAULT_TIMEOUT);
		PairingUtils.clearBridgePairingInfo(context);
		PairingUtils.clearMockPairing(context);
		// a change still on its way to the hub, which it will make, so it has to be stopped too
		Optional<HubPairingInfo> pending = PairingUtils.getHubPairingInfo(context);
		PairingUtils.clearPendingPairingState(context);
		PairingUtils.clearHubPairingRequest(context);
		// we don't clear the z-wave rebuild flag here because we re-enter this state from a StopPairingRequest
		// which happens before DismissAll
		S2PinPairing.abandon(context);
		stopHubPairingIfNeeded(context, pending);
		return super.onEnter(context);
	}

	@Override
	public String onHubReconnected(SubsystemContext<PairingSubsystemModel> context) {
		// Pairing may have ended while the hub was offline, when it couldn't be told to stop. No window
		// the subsystem asked for outlasts PairingDuration.MAX_MS, so after that the hub has stopped.
		Date ended = context.model().getPairingModeChanged();
		if(ended != null && System.currentTimeMillis() - ended.getTime() < PairingDuration.MAX_MS) {
			stopHubPairingIfNeeded(context, Optional.empty());
		}
		else {
			PairingUtils.clearHubModeUnknown(context);
		}
		return name();
	}

}

