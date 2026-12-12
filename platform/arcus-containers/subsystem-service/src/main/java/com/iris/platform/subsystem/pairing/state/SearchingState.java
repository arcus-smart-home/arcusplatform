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
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import org.apache.commons.lang3.StringUtils;

import com.iris.common.subsystem.SubsystemContext;
import com.iris.common.subsystem.SubsystemContext.ResponseAction;
import com.iris.common.subsystem.SubsystemUtils;
import com.iris.messages.ErrorEvent;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.capability.PairingSubsystemCapability.PairingFailedEvent;
import com.iris.messages.capability.PairingSubsystemCapability.PairingIdleTimeoutEvent;
import com.iris.messages.errors.ErrorEventException;
import com.iris.messages.errors.Errors;
import com.iris.messages.model.Model;
import com.iris.messages.model.hub.HubModel;
import com.iris.messages.model.subs.PairingSubsystemModel;
import com.iris.messages.service.BridgeService;
import com.iris.platform.pairing.PairingDuration;
import com.iris.platform.subsystem.pairing.BridgePairingInfo;
import com.iris.platform.subsystem.pairing.HubPairingInfo;
import com.iris.platform.subsystem.pairing.PairingUtils;
import com.iris.platform.subsystem.pairing.ProductLoaderForPairing.ProductCacheInfo;
import com.iris.platform.subsystem.pairing.S2PinPairing;
import com.iris.prodcat.ProductCatalogEntry;

// FIXME should really split HubSearching and CloudSearching they are fairly different
public class SearchingState extends PairingState {
	private static final String VAR_IDLE_TIMEOUT = "idleTimeout";
	private static final String VAR_CLOUD_RETRY = "cloudTimeout";
	private static final String IPCD_ERROR_CODE = "IPCD_UNEXPECTED_ERROR";
	/** With no more of the search left than this, a hub that isn't pairing ends it rather than being asked again. */
	static final long MIN_RESUME_MS = TimeUnit.SECONDS.toMillis(15);

	SearchingState() {
		super(PairingStateName.Searching);
	}

	@Override
	public String onStarted(SubsystemContext<PairingSubsystemModel> context) {
		sendBridgePairingRequestIfNeeded(context);
		return super.onStarted(context);
	}

	@Override
	public String onEnter(SubsystemContext<PairingSubsystemModel> context) {	
		String curProductAddressStr = context.model().getSearchProductAddress();
		if(StringUtils.isNotBlank(curProductAddressStr)) {			
			ProductCacheInfo cacheInfo = resetSearchTimeout(context);
			resetIdleTimeout(context, cacheInfo!=null?cacheInfo.getPairingIdleTimeoutMs():null);
		}else{
			resetSearchTimeout(context);
			resetIdleTimeout(context, null);
		}
		sendBridgePairingRequestIfNeeded(context);
		return super.onEnter(context);
	}

	@Override
	public void onExit(SubsystemContext<PairingSubsystemModel> context) {
		super.onExit(context);
		context.model().setSearchIdle(false);
		context.model().setSearchIdleTimeout(new Date(0));
		context.setVariable(VAR_IDLE_TIMEOUT, null);
		context.setVariable(VAR_CLOUD_RETRY, null);
	}

	@Override
	public String search(SubsystemContext<PairingSubsystemModel> context, PlatformMessage request, Optional<ProductCatalogEntry> product, Map<String, Object> form) {
		String next = super.search(context, request, product, form);
		if(name().equals(next)) {
			Integer timeout = product.map(ProductCatalogEntry::getPairingIdleTimeoutMs).orElse(null);
			resetIdleTimeout(context, timeout);
			sendBridgePairingRequestIfNeeded(context);
		}
		return next;
	}

	@Override
	public String onTimeout(SubsystemContext<PairingSubsystemModel> context) {
		if(context.getVariable(VAR_IDLE_TIMEOUT).isNull()) {
			context.setVariable(VAR_IDLE_TIMEOUT, true);
			if(!context.model().getSearchDeviceFound()) {
				context.model().setSearchIdle(true);
				context.broadcast(PairingIdleTimeoutEvent.instance());
			}
			if(!context.getVariable(VAR_CLOUD_RETRY).isNull()) {
				sendBridgePairingRequestIfNeeded(context);
			}
			SubsystemUtils.setTimeout(context.model().getSearchTimeout(), context, name());
			return name();
		}
		else if(!context.getVariable(VAR_CLOUD_RETRY).isNull()) {
			sendBridgePairingRequestIfNeeded(context);
			SubsystemUtils.setTimeout(context.model().getSearchTimeout(), context, name());
			return name();
		}
		else {
			// search completely timed out
			return PairingStateName.Idle.name();
		}
	}

	@Override
	public boolean keepSearchingUntil(SubsystemContext<PairingSubsystemModel> context, Date until) {
		boolean moved = super.keepSearchingUntil(context, until);
		if(moved) {
			// The state has one timer, which a pending idle check would otherwise
			// have held. Something has been found, so that check has nothing to say.
			context.setVariable(VAR_IDLE_TIMEOUT, true);
		}
		return moved;
	}

	@Override
	public String onHubPairingIdle(SubsystemContext<PairingSubsystemModel> context) {
		// The hub's window can close before the search's: a hub that is already pairing keeps its window's
		// timer when it is asked again, as it is when the search starts from the steps screens. So it is
		// asked once more for what is left. Leaving that window early means it was stopped or can't stay
		// in pairing mode, and asking yet again would fight that, so the search ends.
		return hubNotPairing(context, !PairingUtils.isHubPairingResent(context));
	}

	@Override
	public String onHubReconnected(SubsystemContext<PairingSubsystemModel> context) {
		if(isHubPairing(context)) {
			// It reported its mode when it connected, so the platform's view of it is right again: the end
			// of its window shows up as a change to NORMAL, which onHubPairingIdle follows, and a search that
			// ends first goes to Idle, which stops a hub that reports pairing. Stopping and restarting it
			// here would only cut off a device that is joining.
			return name();
		}
		if(isHubInOthersUnpairing(context)) {
			// Unpairing that isn't the subsystem's, a device removal say, which stopping would make fail. It is
			// left to end as it is when it starts during the search: the end shows up as a change to NORMAL,
			// which onHubPairingIdle follows, and a search that ends first goes to Idle, which leaves it alone too.
			return name();
		}
		// at NORMAL in a mode it may not have reported, or in the subsystem's own unpairing, which a search
		// has no use for
		return hubNotPairing(context, true);
	}

	@Override
	public String onS2PinEnded(SubsystemContext<PairingSubsystemModel> context) {
		if(!isHubOutOfPairing(context)) {
			return name();
		}
		// A NORMAL or the subsystem's own UNPAIRING left to the end of the wait. A NORMAL is handled as it
		// would have been straight away. An UNPAIRING after a reconnect would have been asked for the rest
		// of the search then; here a search that has already asked the hub again ends instead, which stops
		// it too. Someone else's unpairing is left to end, as it is after a reconnect.
		return hubNotPairing(context, PairingUtils.isHubModeUnknown(context) || !PairingUtils.isHubPairingResent(context));
	}

	@Override
	public String onHubPairingFailed(SubsystemContext<PairingSubsystemModel> context, HubPairingInfo request, String error) {
		// The hub isn't asked again for this search: it refused or didn't answer the latest request, and the
		// client was told it failed. Marked, so that neither the hub leaving its window later nor the end of
		// an S2 PIN wait that holds off the NORMAL below asks it again.
		PairingUtils.setHubPairingResent(context);
		if(isHubInOthersUnpairing(context)) {
			// Someone else's unpairing is left alone, and its end, a change to NORMAL, ends the search. A pairing
			// request that got no answer may still reach the hub after that, when nothing would stop it, so it
			// is stopped now. An unpairing hub drops the STOP.
			if(!asksForUnpairing(request)) {
				stopHubPairing(context, PairingUtils.getHubModel(context).get().getAddress());
			}
			return name();
		}
		if(!isHubOutOfPairing(context)) {
			return name();
		}
		// A NORMAL or the subsystem's own UNPAIRING that came while the request was pending was left to its
		// answer, and there won't be one. An unpairing hub is stopped by Idle, and so is what the request
		// asked for.
		String next = hubNotPairing(context, false);
		if(!name().equals(next)) {
			stopFailedRequest(context, request);
		}
		return next;
	}

	/**
	 * The hub isn't pairing as far as the platform knows: it has left pairing mode, it has come back
	 * online at NORMAL in a mode it may not have reported, or it is in the subsystem's own unpairing. With
	 * enough of the search left and mayResume, it is asked to pair for the rest, otherwise the search
	 * ends, and Idle stops a hub that is unpairing or whose mode isn't known.
	 */
	private String hubNotPairing(SubsystemContext<PairingSubsystemModel> context, boolean mayResume) {
		if(!context.model().isPairingModeHUB() || PairingUtils.isMockPairing(context)) {
			// a cloud or OAuth search doesn't use the hub, and a mock search never asked it to pair
			return name();
		}
		if(PairingUtils.getHubPairingInfo(context).isPresent()) {
			// The answer to the request on its way to the hub decides. The hub passes through NORMAL
			// when it is moved between pairing and unpairing, and the window a new request replaces
			// can close after the request was sent.
			context.logger().debug("Hub is not pairing while a request to it is pending, waiting for its answer");
			return name();
		}
		if(S2PinPairing.holdSearchUntil(context).getTime() > System.currentTimeMillis()) {
			// The hub's window doesn't end a key exchange waiting for a PIN, see docs/zwave-s2-pin-pairing.md,
			// and it isn't restarted under one. onS2PinEnded looks again.
			context.logger().debug("Hub is not pairing while a device waits for an S2 PIN, searching until that ends");
			return name();
		}
		Date searchTimeout = context.model().getSearchTimeout();
		long remainingMs = searchTimeout == null ? 0 : searchTimeout.getTime() - System.currentTimeMillis();
		if(mayResume && remainingMs > MIN_RESUME_MS) {
			resumeHubPairing(context, remainingMs);
			return name();
		}
		context.logger().debug("Hub is not pairing, ending the search with [{}] ms left", remainingMs);
		return PairingStateName.Idle.name();
	}

	/**
	 * Asks the hub to pair for the rest of the search, so that its window ends with the search. A hub
	 * whose mode isn't known is told to stop first, since one still pairing would keep its window's timer,
	 * and so is one that is unpairing, as startHubPairing does.
	 */
	private void resumeHubPairing(SubsystemContext<PairingSubsystemModel> context, long remainingMs) {
		Optional<Model> hub = PairingUtils.getHubModel(context);
		if(!hub.isPresent()) {
			return;
		}
		boolean modeUnknownWhenSent = PairingUtils.isHubModeUnknown(context);
		long reconnectsWhenSent = PairingUtils.hubReconnects(context);
		boolean unpairing = HubModel.isStateUNPAIRING(hub.get());
		if(unpairing) {
			stopHubUnpairing(context, hub.get().getAddress());
		}
		else if(modeUnknownWhenSent) {
			stopHubPairing(context, hub.get().getAddress());
		}
		long timeoutMs = PairingDuration.clamp(remainingMs, "the rest of the search");
		context.logger().info("Asking hub [{}] to pair for the [{}] ms left of the search, stopping it first [{}]", hub.get().getAddress(), timeoutMs, unpairing || modeUnknownWhenSent);
		MessageBody request = PairingUtils.hubPairingRequest(context, timeoutMs);
		long version = PairingUtils.setSearchingPending(context);
		PairingUtils.setHubPairingResent(context);
		sendHubRequest(context, request, new ResponseAction<PairingSubsystemModel>() {
			@Override
			public void onResponse(SubsystemContext<PairingSubsystemModel> context, PlatformMessage response) {
				if(response.isError()) {
					onError(context, new ErrorEventException(response.getValue()));
					return;
				}
				PairingStateMachine.get(context).onHubPairing(version);
				PairingUtils.clearPendingPairingStateIf(context, version);
				if(PairingUtils.hubReconnects(context) != reconnectsWhenSent) {
					// It came back online while this was on its way, which was left to this answer. As in
					// startHubPairing, the answer may be from before the connection dropped, and a hub that
					// restarted since isn't pairing. Counted rather than taken from the hub's mode, which
					// may already have been unknown when this was sent.
					PairingStateMachine.get(context).onHubReconnected();
				}
			}

			@Override
			public void onTimeout(SubsystemContext<PairingSubsystemModel> context) {
				failed(context, version, "Timeout contacting hub");
			}

			@Override
			public void onError(SubsystemContext<PairingSubsystemModel> context, Throwable cause) {
				context.logger().debug("Hub refused to pair for the rest of the search", cause);
				failed(context, version, Errors.fromException(cause).getMessage());
			}
		});
	}

	private static boolean isHubPairing(SubsystemContext<PairingSubsystemModel> context) {
		return PairingUtils.getHubModel(context).map(HubModel::isStatePAIRING).orElse(false);
	}

	/**
	 * At NORMAL or in the subsystem's own unpairing, so not pairing, and not offline either. Someone
	 * else's unpairing is left to end, which shows up as a change to NORMAL.
	 */
	private static boolean isHubOutOfPairing(SubsystemContext<PairingSubsystemModel> context) {
		return
				PairingUtils.getHubModel(context).map((hub) -> HubModel.isStateNORMAL(hub) || HubModel.isStateUNPAIRING(hub)).orElse(false) &&
				!isHubInOthersUnpairing(context);
	}

	@Override
	public String onCloudPairingSucceeded(SubsystemContext<PairingSubsystemModel> context) {
		return PairingStateName.Idle.name();
	}

	@Override
	public String onCloudPairingFailed(SubsystemContext<PairingSubsystemModel> context, String errorCode, String error) {
		MessageBody failedEvent = PairingFailedEvent.builder()
				.withCode(errorCode)
				.withDescription(error)
				.build();
		context.broadcast(failedEvent);
		return PairingStateName.Idle.name();
	}

	protected void resetIdleTimeout(SubsystemContext<PairingSubsystemModel> context, Integer productPairingIdleTimeoutMs) {
		context.setVariable(VAR_IDLE_TIMEOUT, null);
		context.model().setSearchIdle(false);
		if(StringUtils.isNotBlank(PairingSubsystemModel.getSearchProductAddress(context.model()))) {
			long timeoutValue = PairingUtils.idleTimeoutMs();
			if(productPairingIdleTimeoutMs != null) {
				timeoutValue = productPairingIdleTimeoutMs.longValue();
			}
			Date idleTimeout = setTimeout(context, timeoutValue);		
			context.model().setSearchIdleTimeout(idleTimeout);
		}else{
			//Assuming this is advanced search mode since there is no product address.  Clear out the SearchIdleTimeout
			context.model().setSearchIdleTimeout(PairingUtils.DEFAULT_TIMEOUT);
		}
		
	}

	private void scheduleRetry(SubsystemContext<PairingSubsystemModel> context) {
		if(context.getVariable(VAR_IDLE_TIMEOUT).isNull()) {
			// the retry will be handled by the idle timeout
			context.setVariable(VAR_CLOUD_RETRY, true);
			return;
		}
		
		Date searchTimeout = context.model().getSearchTimeout();
		Date retryPairing = new Date(System.currentTimeMillis() + PairingUtils.requestTimeoutMs());
		if(searchTimeout.before(retryPairing)) {
			SubsystemUtils.setTimeout(searchTimeout, context, name());
		}
		else {
			context.setVariable(VAR_CLOUD_RETRY, true);
			SubsystemUtils.setTimeout(retryPairing, context, name());
		}
	}
	
	private void retry(SubsystemContext<PairingSubsystemModel> context) {
		if(PairingStateMachine.get(context).current() == SearchingState.this) {
			// retry
			sendBridgePairingRequestIfNeeded(context);
		}
	}

	private void sendBridgePairingRequestIfNeeded(SubsystemContext<PairingSubsystemModel> context) {
		// clear any pending retry
		context.setVariable(VAR_CLOUD_RETRY, null);
		Optional<BridgePairingInfo> infoRef = PairingUtils.getBridgePairingInfo(context);
		if(!infoRef.isPresent()) {
			return;
		}
		
		BridgePairingInfo info = infoRef.get();
		MessageBody request;
		switch(info.getMessage()) {
		case BridgeService.RegisterDeviceRequest.NAME:
			request = 
				BridgeService.RegisterDeviceRequest.builder()
					.withAttrs(info.getAttributes())
					.build();
			break;
		default:
			context.logger().error("Unable to form pairing request for message type [{}]", info.getMessage());
			return;
		}
		context.sendAndExpectResponse(
				info.getAddress(), 
				request, 
				PairingUtils.requestTimeoutMs(), 
				TimeUnit.MILLISECONDS, 
				new ResponseAction<PairingSubsystemModel>() {

					@Override
					public void onResponse(SubsystemContext<PairingSubsystemModel> context, PlatformMessage response) {
						if (response != null && response.isError()) {
							handleErrorResponse(context, response);
							return;
						}

						context.logger().debug("RegisterDeviceRequest is successful");
						PairingStateMachine.get(context).onCloudPairingSucceeded();
					}

					@Override
					public void onError(SubsystemContext<PairingSubsystemModel> context, Throwable cause) {
						String error = null;
						String errorCode = null;
						if(cause instanceof ErrorEventException) {
							error = ((ErrorEventException)cause).getDescription();
							errorCode = ((ErrorEventException)cause).getCode();
							if (handleErrorCode(context, ((ErrorEventException) cause).getCode(), cause)) {
								return;
							}
						}
						else {
							errorCode = IPCD_ERROR_CODE;
							error = "Unexpected IPCD pairing error - "+cause.getMessage();
							context.logger().warn("Unexpected IPCD pairing error", cause);
						}
						PairingStateMachine.get(context).onCloudPairingFailed(errorCode, error);
					}

					@Override
					public void onTimeout(SubsystemContext<PairingSubsystemModel> context) {
						retry(context);
					}

					void handleErrorResponse(SubsystemContext<PairingSubsystemModel> context, PlatformMessage response) {
						MessageBody messageBody = response.getValue();
						context.logger().debug("Response is error. Body: [{}]", messageBody);
						String error = null;
						String errorCode = null;
						if (messageBody instanceof ErrorEvent) {
							ErrorEvent errorEvent = (ErrorEvent) response.getValue();
							error = errorEvent.getMessage();
							errorCode = errorEvent.getCode();
							if (handleErrorCode(context, errorEvent.getCode(), errorEvent.getMessage())) {
								return;
							}
						} else {
							errorCode = IPCD_ERROR_CODE;
							error = "Unexpected message body type on IPCD pairing error.";
							context.logger().warn(error);
						}

						PairingStateMachine.get(context).onCloudPairingFailed(errorCode, error);
					}

					boolean handleErrorCode(SubsystemContext<PairingSubsystemModel> context, String errorCode, Object errorMessage) {
						switch (errorCode) {
							case Errors.CODE_NOT_FOUND:								
								context.logger().debug("Device not connected, retry. [{}]", errorMessage);
								scheduleRetry(context);
								return true;
							case Errors.CODE_INVALID_REQUEST:
								context.logger().warn("IPCD device claimed by someone else. [{}]", errorMessage);
								break;
							default:
								context.logger().warn("Unexpected IPCD pairing error. [{}]", errorMessage);
						}
						return false;
					}

				}
		);
	}

}

