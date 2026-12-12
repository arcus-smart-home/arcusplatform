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
import com.iris.messages.model.Model;
import com.iris.messages.model.hub.HubModel;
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

	/**
	 * Pairing may have ended while the hub was offline, when it couldn't be told to stop, so the pairing
	 * or unpairing it comes back in is stopped. A StartPairing or Search sent from here and still waiting
	 * for its answer may have asked for it, and then that answer decides. An unpairing window that isn't
	 * the subsystem's, such as a device removal's, is theirs and is left alone.
	 */
	@Override
	public String onHubReconnected(SubsystemContext<PairingSubsystemModel> context) {
		Optional<Model> hubRef = PairingUtils.getHubModel(context);
		if(!hubRef.isPresent()) {
			return name();
		}
		Model hub = hubRef.get();
		if(HubModel.isStateUNPAIRING(hub)) {
			if(!PairingUtils.isHubUnpairingOwned(context)) {
				// Not a window the subsystem's FactoryReset asked for: a device removal, say, which stopping
				// would make fail. The hub's own timer ends it, and hub-bridge holds that to
				// PairingDuration.MAX_MS.
				context.logger().debug("Hub came back online unpairing for something other than the pairing subsystem, leaving it alone");
				return name();
			}
			// The reset's window, which ended while the hub was offline. Nothing sent from here unpairs the
			// hub, and a START_PAIRING on its way would end it anyway.
			stopHubUnpairing(context, hub.getAddress());
			return name();
		}
		if(PairingUtils.getHubPairingInfo(context).isPresent()) {
			// The hub may be pairing for it. Its answer moves on to the steps or the search, and a refusal,
			// or no answer before it expires, comes to onHubPairingFailed, which stops the hub. A mode that
			// isn't known stays unknown until then.
			context.logger().debug("Hub came back online while a request to it is pending, waiting for its answer");
			return name();
		}
		if(HubModel.isStatePAIRING(hub)) {
			// The pairing that asked for it ended while the hub was offline, or a StartPairing or Search sent
			// from here lost its answer. As on entering Idle, a hub that reports pairing is stopped.
			stopHubPairing(context, hub.getAddress());
			return name();
		}
		// At NORMAL, and maybe in a mode it hasn't reported. No window the subsystem asked for outlasts
		// PairingDuration.MAX_MS, so long after pairing ended the hub has stopped, and no unpairing is the
		// subsystem's.
		Date ended = context.model().getPairingModeChanged();
		if(ended != null && System.currentTimeMillis() - ended.getTime() < PairingDuration.MAX_MS) {
			stopHubPairingIfNeeded(context, Optional.empty());
		}
		else {
			PairingUtils.clearHubModeUnknown(context);
			PairingUtils.clearHubUnpairingOwned(context);
		}
		return name();
	}

	/**
	 * A StartPairing or Search sent from here was refused, or not answered before it expired. The hub
	 * may have come back online while it waited, in a mode left to its answer, so whatever the hub
	 * reports, or both when its mode isn't known, is stopped. So is what the request asked for, as on
	 * entering Idle: one that got no answer may still reach the hub, and a STOP after a refusal does
	 * nothing.
	 */
	@Override
	public String onHubPairingFailed(SubsystemContext<PairingSubsystemModel> context, HubPairingInfo request, String error) {
		stopHubPairingIfNeeded(context, Optional.of(request));
		return name();
	}

}

