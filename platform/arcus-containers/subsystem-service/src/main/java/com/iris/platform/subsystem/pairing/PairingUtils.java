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

import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.eclipse.jdt.annotation.Nullable;

import com.google.common.base.Predicate;
import com.google.common.collect.Iterables;
import com.iris.bootstrap.ServiceLocator;
import com.iris.common.subsystem.SubsystemContext;
import com.iris.common.subsystem.SubsystemUtils;
import com.iris.messages.MessageBody;
import com.iris.messages.capability.HubCapability;
import com.iris.messages.capability.HubCapability.PairingRequestRequest;
import com.iris.messages.capability.PairingDeviceCapability;
import com.iris.messages.model.Model;
import com.iris.messages.model.hub.HubModel;
import com.iris.messages.model.subs.PairingSubsystemModel;
import com.iris.model.predicate.Predicates;
import com.iris.platform.pairing.PairingDuration;
import com.iris.platform.subsystem.pairing.ProductLoaderForPairing.ProductCacheInfo;
import com.iris.platform.subsystem.pairing.state.PairingStateName;
import com.iris.prodcat.ProductCatalogEntry;
import com.iris.type.LooselyTypedReference;
import com.iris.util.LazyReference;
import com.iris.util.TypeMarker;

public enum PairingUtils {
	INSTANCE;
	
	public static final Date DEFAULT_TIMEOUT = new Date(0);
	/** The timeout for the pending change asked of the hub, set and cleared with it. */
	public static final String VAR_PENDING_TIMEOUT = "pendingPairingStateExpires";
	
	private static final Predicate<Model> isPairingDevice = Predicates.isA(PairingDeviceCapability.NAMESPACE);
	private static final LazyReference<PairingConfig> PairingConfigRef = LazyReference.fromCallable(() -> ServiceLocator.getInstance(PairingConfig.class));
	
	private enum Variable {
		bridgeInfo,
		mock,
		zwaveRebuild,
		pendingPairingState,
		hubModeUnknown,
		hubPairingResent,
		hubPairingRequest,
		hubUnpairingOwned,
		hubReconnects,
		;
		
		public LooselyTypedReference get(SubsystemContext<?> context) {
			return context.getVariable(name());
		}
		
		public boolean isSet(SubsystemContext<?> context) {
			return !context.getVariable(name()).isNull();
		}
		
		public void set(SubsystemContext<?> context, Object value) {
			context.setVariable(name(), value);
		}

		public void set(SubsystemContext<?> context) {
			context.setVariable(name(), true);
		}

		public void clear(SubsystemContext<?> context) {
			context.setVariable(name(), null);
		}
	}
	
	public static Predicate<Model> isPairingDevice() {
		return isPairingDevice;
	}
	
	public static boolean isPairingDevice(Model m) {
		return isPairingDevice.apply(m);
	}

	// FIXME move to subsystem utils
	public static Optional<Model> getHubModel(SubsystemContext<?> context) {
		Model hub = Iterables.getFirst(context.models().getModelsByType(HubCapability.NAMESPACE), null);
		return Optional.ofNullable(hub);
	}

	public static PairingConfig config() {
		return PairingConfigRef.get();
	}
	
	public static long idleTimeoutMs() {
		return config().getIdleTimeoutMs();
	}
	
	// Every pairing timeout the subsystem sends to a hub or a bridge comes from one of these, held to
	// PairingDuration's bounds: while one is pairing, any device that joins is added without asking
	// anyone. The search timer starts from the same value.

	public static long pairingTimeoutMs() {
		return PairingDuration.clamp(config().getPairingTimeoutMs(), "pairing.search.timeoutMs");
	}
	
	public static long pairingTimeoutMs(SubsystemContext<PairingSubsystemModel> context) {
		ProductCacheInfo info = ProductCacheInfo.get(context);
		return pairingTimeoutMs(info == null ? null : info.getPairingTimeoutMs());
	}
	
	public static long pairingTimeoutMs(Optional<ProductCatalogEntry> product) {
		Integer value = product == null ? null : product.map(ProductCatalogEntry::getPairingTimeoutMs).orElse(null);
		return pairingTimeoutMs(value);
	}

	/** A product's pairingTimeoutMs, or the configured default when it has none. */
	public static long pairingTimeoutMs(@Nullable Integer productTimeoutMs) {
		if(productTimeoutMs == null) {
			return pairingTimeoutMs();
		}
		return PairingDuration.clamp(productTimeoutMs, "product pairingTimeoutMs");
	}
	
	public static long requestTimeoutMs() {
		return config().getRequestTimeoutMs();
	}
	
	public static Optional<BridgePairingInfo> getBridgePairingInfo(SubsystemContext<PairingSubsystemModel> context) {
		BridgePairingInfo info = Variable.bridgeInfo.get(context).as(BridgePairingInfo.class);
		return Optional.ofNullable(info);
	}
	
	public static void setBridgePairingInfo(SubsystemContext<PairingSubsystemModel> context, BridgePairingInfo info) {
		Variable.bridgeInfo.set(context, info);
	}
	
	public static void clearBridgePairingInfo(SubsystemContext<PairingSubsystemModel> context) {
		Variable.bridgeInfo.clear(context);
	}
	
	public static boolean isMockPairing(SubsystemContext<PairingSubsystemModel> context) {
		return Variable.mock.isSet(context);
	}
	
	public static void setMockPairing(SubsystemContext<PairingSubsystemModel> context) {
		Variable.mock.set(context);
	}

	public static void clearMockPairing(SubsystemContext<PairingSubsystemModel> context) {
		Variable.mock.clear(context);
	}
	
	public static boolean isZWaveRebuildRequired(SubsystemContext<PairingSubsystemModel> context) {
		return Variable.zwaveRebuild.isSet(context);
	}
	
	public static void setZWaveRebuildRequired(SubsystemContext<PairingSubsystemModel> context) {
		Variable.zwaveRebuild.set(context);
	}

	public static void clearZWaveRebuildRequired(SubsystemContext<PairingSubsystemModel> context) {
		Variable.zwaveRebuild.clear(context);
	}
	
	/**
	 * The pairing or unpairing change asked of the hub and not answered yet. One the hub never
	 * answered is dropped once it expires: its timeout lives only in memory, so a restart loses
	 * it, and it would otherwise be taken for the answer to something the hub does later.
	 */
	public static Optional<HubPairingInfo> getHubPairingInfo(SubsystemContext<PairingSubsystemModel> context) {
		LooselyTypedReference ref = Variable.pendingPairingState.get(context);
		if(ref.isNull()) {
			return Optional.empty();
		}
		HubPairingInfo info = ref.as(HubPairingInfo.class);
		if(info.isExpired(System.currentTimeMillis())) {
			context.logger().debug("Ignoring expired pending hub pairing change [{}]", info);
			return Optional.empty();
		}
		return Optional.of(info);
	}

	// use a version long to make sure failures don't cancel out a subsequent version of the pending state
	// start with a timestamp so that cancelling in a spot we weren't expecting doesn't reset us back to
	// 0 and result in a still pending operation cancelling its replacement
	
	public static long setPairingStepsPending(SubsystemContext<PairingSubsystemModel> context, String productAddress) {
		return setPendingState(context, PairingStateName.PairingSteps, productAddress);
	}

	public static long setSearchingPending(SubsystemContext<PairingSubsystemModel> context) {
		return setPendingState(context, PairingStateName.Searching, context.model().getSearchProductAddress());
	}
	
	public static long setSearchingPending(SubsystemContext<PairingSubsystemModel> context, String productAddress) {
		return setPendingState(context, PairingStateName.Searching, productAddress);
	}
	
	public static long setFactoryResetPending(SubsystemContext<PairingSubsystemModel> context) {
		return setPendingState(context, PairingStateName.FactoryResetSteps, context.model().getSearchProductAddress());
	}
	
	/**
	 * Clears the pending change if it is still the one with this version, and returns it if it was. A
	 * request's failure counts only then: an older request's would undo what a newer one asked for, and
	 * one already cleared has been answered, has expired or was let go of when pairing ended.
	 */
	public static Optional<HubPairingInfo> clearPendingPairingStateIf(SubsystemContext<PairingSubsystemModel> context, long version) {
		LooselyTypedReference ref = Variable.pendingPairingState.get(context);
		if(ref.isNull()) {
			return Optional.empty(); // already cleared
		}
		HubPairingInfo info = ref.as(HubPairingInfo.class);
		if(info.getVersion() != version) {
			return Optional.empty(); // its been replaced
		}
		clearPendingPairingState(context);
		return Optional.of(info);
	}

	public static void clearPendingPairingState(SubsystemContext<PairingSubsystemModel> context) {
		Variable.pendingPairingState.clear(context);
		SubsystemUtils.clearTimeout(context, VAR_PENDING_TIMEOUT);
	}

	/**
	 * Called when the pending change asked of the hub expires, and returns it if there was one. The
	 * timer is set and cleared with it, so one that is still here never had an answer. Its request's
	 * own timeout may never arrive: a restart loses it, and at the moment a timeout for a request sent
	 * to a hub doesn't reach the subsystem at all.
	 */
	public static Optional<HubPairingInfo> clearExpiredPendingPairingState(SubsystemContext<PairingSubsystemModel> context) {
		if(!Variable.pendingPairingState.isSet(context)) {
			return Optional.empty();
		}
		HubPairingInfo info = Variable.pendingPairingState.get(context).as(HubPairingInfo.class);
		context.logger().debug("The hub did not answer the pending change [{}] in time", info);
		clearPendingPairingState(context);
		return Optional.of(info);
	}

	/**
	 * Whether the hub's pairing mode isn't known. A hub reports its mode when it connects, so a change
	 * from DOWN to NORMAL is usually a hub that really is at NORMAL. But HubRegistry also marks a hub
	 * NORMAL without asking it, when a heartbeat shows a hub online that it had timed out, and that hub
	 * may be in a pairing mode it doesn't report again. So this is set on every change from DOWN to
	 * NORMAL, and cleared when the hub reports a pairing or unpairing mode or is told to stop both.
	 */
	public static boolean isHubModeUnknown(SubsystemContext<PairingSubsystemModel> context) {
		return Variable.hubModeUnknown.isSet(context);
	}

	public static void setHubModeUnknown(SubsystemContext<PairingSubsystemModel> context) {
		Variable.hubModeUnknown.set(context);
	}

	public static void clearHubModeUnknown(SubsystemContext<PairingSubsystemModel> context) {
		Variable.hubModeUnknown.clear(context);
	}

	/**
	 * How many times the hub has come back online, a change of hub:state from DOWN, while a request to it
	 * was pending. A request's answer compares it with the count when the request was sent, to tell whether
	 * the hub came back while the request was on its way, when the answer may be from before its
	 * connection dropped. A reconnect with nothing pending is handled when it comes, so it isn't counted,
	 * which would save the subsystem for nothing.
	 */
	public static long hubReconnects(SubsystemContext<PairingSubsystemModel> context) {
		Long count = Variable.hubReconnects.get(context).as(Long.class);
		return count == null ? 0 : count;
	}

	public static void countHubReconnect(SubsystemContext<PairingSubsystemModel> context) {
		if(Variable.pendingPairingState.isSet(context)) {
			Variable.hubReconnects.set(context, hubReconnects(context) + 1);
		}
	}

	/**
	 * Whether the hub's unpairing window is the subsystem's own, one its FactoryReset asked for. The
	 * pairing subsystem isn't the only thing that unpairs the hub: removing a device (dev:Remove) sends it
	 * hub:UnpairingRequest START_UNPAIRING, and so can a client such as Oculus. The subsystem stops or acts
	 * on an unpairing hub only in its own window, and leaves any other to the hub's own timer, which
	 * hub-bridge holds to PairingDuration.MAX_MS. Kept with the other variables so that it survives a
	 * restart: the deploy that drops hubs may restart this service too.
	 */
	public static boolean isHubUnpairingOwned(SubsystemContext<PairingSubsystemModel> context) {
		return Variable.hubUnpairingOwned.isSet(context);
	}

	/**
	 * Called when a FactoryReset's START_UNPAIRING is sent to a hub that isn't unpairing, and when the hub
	 * accepts a FactoryReset while unpairing.
	 */
	public static void setHubUnpairingOwned(SubsystemContext<PairingSubsystemModel> context) {
		Variable.hubUnpairingOwned.set(context);
	}

	/** Called when the hub leaves unpairing or reports pairing, and when the subsystem stops it unpairing. */
	public static void clearHubUnpairingOwned(SubsystemContext<PairingSubsystemModel> context) {
		Variable.hubUnpairingOwned.clear(context);
	}

	/**
	 * Called when the latest request to the hub was refused or not answered. A FactoryReset's window stays
	 * the subsystem's only if the hub may have entered unpairing for it: it reports UNPAIRING, or is
	 * offline. The request sets the flag only when sent to a hub that isn't unpairing, so a hub that
	 * reports UNPAIRING either entered it since, its answer lost, or was already in a window whose owner
	 * hasn't changed. A hub at NORMAL or PAIRING never entered it, or has left it.
	 */
	public static void onHubRequestFailed(SubsystemContext<PairingSubsystemModel> context, HubPairingInfo request) {
		if(request.getPending() != PairingStateName.FactoryResetSteps) {
			return;
		}
		boolean mayHaveEntered = getHubModel(context).map((hub) -> HubModel.isStateUNPAIRING(hub) || HubModel.isStateDOWN(hub)).orElse(false);
		if(!mayHaveEntered) {
			Variable.hubUnpairingOwned.clear(context);
		}
	}

	/**
	 * Whether the search has asked the hub to pair again for its remaining time, so that the hub's
	 * window ends with it, or a request to the hub failed during the search, so that it isn't asked
	 * again. A client's StartPairing or Search clears it: a hub that is already pairing keeps its
	 * window's timer for them, so the window may again end before the search.
	 */
	public static boolean isHubPairingResent(SubsystemContext<PairingSubsystemModel> context) {
		return Variable.hubPairingResent.isSet(context);
	}

	public static void setHubPairingResent(SubsystemContext<PairingSubsystemModel> context) {
		Variable.hubPairingResent.set(context);
	}

	public static void clearHubPairingResent(SubsystemContext<PairingSubsystemModel> context) {
		Variable.hubPairingResent.clear(context);
	}

	/** Saves the START_PAIRING sent to the hub for a client, so that one sent again asks for the same. */
	public static void setHubPairingRequest(SubsystemContext<PairingSubsystemModel> context, MessageBody request) {
		Variable.hubPairingRequest.set(context, request.getAttributes());
	}

	/** The saved START_PAIRING with the given timeout, or a plain one if none was saved. */
	public static MessageBody hubPairingRequest(SubsystemContext<PairingSubsystemModel> context, long timeoutMs) {
		Map<String, Object> saved = Variable.hubPairingRequest.get(context).as(TypeMarker.mapOf(Object.class));
		Map<String, Object> attributes = saved == null ? new HashMap<>() : new HashMap<>(saved);
		attributes.put(PairingRequestRequest.ATTR_ACTIONTYPE, PairingRequestRequest.ACTIONTYPE_START_PAIRING);
		attributes.put(PairingRequestRequest.ATTR_TIMEOUT, timeoutMs);
		attributes.putIfAbsent(PairingRequestRequest.ATTR_PRODUCTPAIRINGMODE, "");
		attributes.putIfAbsent(PairingRequestRequest.ATTR_S2PINENTRY, false);
		return MessageBody.buildMessage(PairingRequestRequest.NAME, attributes);
	}

	/** Forgets what the hub was asked for, when pairing ends. */
	public static void clearHubPairingRequest(SubsystemContext<PairingSubsystemModel> context) {
		Variable.hubPairingResent.clear(context);
		Variable.hubPairingRequest.clear(context);
	}
	
	/**
	 * Only set SearchProductAddress on the PairingSubsystemModel if the newSearchProductAddress value is 
	 * different from the existing one.  If it is different, will also create a new ProductCacheInfo to be 
	 * saved in PairingSubsystemModel context.
	 * @param context
	 * @param newSearchProductAddress
	 */
	public static void setSearchProductAddressIfNecessary(SubsystemContext<PairingSubsystemModel> context, String newSearchProductAddress) {
		String existingProductAddr = context.model().getSearchProductAddress("");
		if(!existingProductAddr.equals(newSearchProductAddress)) {
			context.model().setSearchProductAddress(newSearchProductAddress);
			if(StringUtils.isNotBlank(newSearchProductAddress) ) {
				ProductLoaderForPairing loader = ServiceLocator.getInstance(ProductLoaderForPairing.class);
				Optional<ProductCatalogEntry> product = loader.get(context, newSearchProductAddress);
				ProductCacheInfo.saveOrClear(context, product);
			}
		}
	}
	
	private static long setPendingState(SubsystemContext<PairingSubsystemModel> context, PairingStateName state, String productAddress) {
		LooselyTypedReference current = Variable.pendingPairingState.get(context);
		long now = System.currentTimeMillis();
		long version = now;
		if(!current.isNull()) {
			version = current.as(HubPairingInfo.class).getVersion() + 1;
		}
		// past the request's own timeout, so an answer that is queued behind other events still counts
		long expires = now + 2 * requestTimeoutMs();
		Variable.pendingPairingState.set(context, new HubPairingInfo(state, productAddress, version, expires));
		// so that a change the hub never answers is let go of even when its request's timeout doesn't arrive
		SubsystemUtils.setTimeout(new Date(expires), context, VAR_PENDING_TIMEOUT);
		return version;
	}

	

}

