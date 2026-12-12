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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;

import com.google.common.collect.ImmutableMap;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.google.inject.name.Named;
import com.iris.annotation.Version;
import com.iris.common.subsystem.BaseSubsystem;
import com.iris.common.subsystem.SubsystemContext;
import com.iris.common.subsystem.SubsystemUtils;
import com.iris.common.subsystem.annotation.Subsystem;
import com.iris.core.dao.HubDAO;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.address.ProtocolDeviceId;
import com.iris.messages.capability.HubCapability;
import com.iris.messages.capability.HubZwaveCapability.S2PinFinishedEvent;
import com.iris.messages.capability.HubZwaveCapability.S2PinRequiredEvent;
import com.iris.messages.capability.PairingSubsystemCapability;
import com.iris.messages.capability.PairingSubsystemCapability.CancelS2PinRequest;
import com.iris.messages.capability.PairingSubsystemCapability.DismissAllRequest;
import com.iris.messages.capability.PairingSubsystemCapability.FactoryResetRequest;
import com.iris.messages.capability.PairingSubsystemCapability.GetKitInformationRequest;
import com.iris.messages.capability.PairingSubsystemCapability.GetKitInformationResponse;
import com.iris.messages.capability.PairingSubsystemCapability.GetS2PinRequestRequest;
import com.iris.messages.capability.PairingSubsystemCapability.ListHelpStepsRequest;
import com.iris.messages.capability.PairingSubsystemCapability.ListPairingDevicesRequest;
import com.iris.messages.capability.PairingSubsystemCapability.SearchRequest;
import com.iris.messages.capability.PairingSubsystemCapability.StartPairingRequest;
import com.iris.messages.capability.PairingSubsystemCapability.StopSearchingRequest;
import com.iris.messages.capability.PairingSubsystemCapability.SubmitS2PinRequest;
import com.iris.messages.errors.ErrorEventException;
import com.iris.messages.errors.Errors;
import com.iris.messages.event.ModelChangedEvent;
import com.iris.messages.event.ScheduledEvent;
import com.iris.messages.listener.annotation.OnMessage;
import com.iris.messages.listener.annotation.OnScheduledEvent;
import com.iris.messages.listener.annotation.OnValueChanged;
import com.iris.messages.listener.annotation.Request;
import com.iris.messages.model.Hub;
import com.iris.messages.model.Model;
import com.iris.messages.model.hub.HubModel;
import com.iris.messages.model.subs.PairingSubsystemModel;
import com.iris.messages.type.KitDeviceId;
import com.iris.platform.manufacture.kitting.dao.ManufactureKittingDao;
import com.iris.platform.manufacture.kitting.kit.Kit;
import com.iris.platform.manufacture.kitting.kit.KitDevice;
import com.iris.platform.subsystem.pairing.attribute.Initializer;
import com.iris.platform.subsystem.pairing.handler.DismissAllHandler;
import com.iris.platform.subsystem.pairing.handler.ListHelpStepsHandler;
import com.iris.platform.subsystem.pairing.handler.ListPairingDevicesHandler;
import com.iris.platform.subsystem.pairing.handler.StopSearchingHandler;
import com.iris.platform.subsystem.pairing.state.PairingStateMachine;
import com.iris.prodcat.ProductCatalogEntry;
import com.iris.util.KitUtil;

@Singleton
@Subsystem(PairingSubsystemModel.class)
@Version(1)
public class PairingSubsystem extends BaseSubsystem<PairingSubsystemModel> {
	@Inject private PairingConfig config; // transitive dependency for many bits of the pairing system
	
	@Inject private ProductLoaderForPairing loader;

	@Inject private Initializer initializer;
	@Inject private ListPairingDevicesHandler listPairingDevicesHandler;
	@Inject private ListHelpStepsHandler listHelpStepsHandler;
	@Inject private StopSearchingHandler stopSearching;
	@Inject private DismissAllHandler dismissHandler;
	
	@Inject private ManufactureKittingDao kitDao;
	@Inject private HubDAO hubDao;

	@Override
	protected void onAdded(SubsystemContext<PairingSubsystemModel> context) {
		super.onAdded(context);
		initializer.onAdded(context);
	}

	@Override
	protected void onStarted(SubsystemContext<PairingSubsystemModel> context) {
		super.onStarted(context);
		initializer.onStarted(context);
		PairingStateMachine.get(context).onStarted();
		SubsystemUtils.restoreTimeout(context, PairingUtils.VAR_PENDING_TIMEOUT);
		S2PinPairing.onStarted(context);
	}

	@OnScheduledEvent
	public void onEvent(SubsystemContext<PairingSubsystemModel> context, ScheduledEvent event) {
		if(SubsystemUtils.isMatchingTimeout(event, context, S2PinPairing.VAR_TIMEOUT)) {
			S2PinPairing.onTimeout(context);
		}
		if(SubsystemUtils.isMatchingTimeout(event, context, PairingUtils.VAR_PENDING_TIMEOUT)) {
			PairingStateMachine.get(context).onHubRequestExpired();
		}
		PairingStateMachine.get( context ).onTimeout( event );
	}
	
	@OnValueChanged(attributes=HubCapability.ATTR_STATE)
	public void onEvent(SubsystemContext<PairingSubsystemModel> context, Model hub, ModelChangedEvent change) {
		String state = HubModel.getState(hub, HubCapability.STATE_NORMAL);
		Object previous = change.getOldValue();
		switch(state) {
		case HubCapability.STATE_PAIRING:
		case HubCapability.STATE_UNPAIRING:
			// The state machine doesn't follow this transition, the search request handles it directly so
			// that we don't flap the pairing mode attribute for legacy apps. It does mean the hub's mode is
			// known again, and leaving it will show up here as a change to NORMAL.
			PairingUtils.clearHubModeUnknown(context);
			if(HubCapability.STATE_PAIRING.equals(state)) {
				// a hub that is pairing isn't unpairing, so any unpairing window of the subsystem's is over
				PairingUtils.clearHubUnpairingOwned(context);
			}
			if(HubCapability.STATE_DOWN.equals(previous)) {
				// A hub reports its mode when it connects, so this is a hub that came back online still
				// pairing or unpairing. Whatever asked for that may have ended while it was offline.
				PairingUtils.countHubReconnect(context);
				PairingStateMachine.get(context).onHubReconnected();
			}
			break;
		case HubCapability.STATE_NORMAL:
			if(HubCapability.STATE_DOWN.equals(previous)) {
				// Usually a hub that came back online at NORMAL, since it reports its mode when it connects.
				// But HubRegistry also marks a hub NORMAL without asking it, when a heartbeat shows a hub
				// online that it had timed out, and that hub may still be in a pairing mode it doesn't
				// report again. So its mode is taken as unknown.
				PairingUtils.setHubModeUnknown(context);
				PairingUtils.countHubReconnect(context);
				PairingStateMachine.get(context).onHubReconnected();
			}
			else if(HubCapability.STATE_PAIRING.equals(previous) || HubCapability.STATE_UNPAIRING.equals(previous)) {
				// the hub has left pairing or unpairing mode, on its own timer or because it was told to
				if(HubCapability.STATE_UNPAIRING.equals(previous)) {
					// Its unpairing window is over, whoever opened it. Not from PAIRING: a FactoryReset stops a
					// pairing hub first, so the hub passes through NORMAL on its way into the reset's window.
					PairingUtils.clearHubUnpairingOwned(context);
				}
				PairingStateMachine.get(context).onHubPairingIdle();
			}
			break;
		case HubCapability.STATE_DOWN:
			// FIXME should this be propagated to the current state somehow?  seems important but not sure what it would do
			break;
		default:
			context.logger().warn("Hub reported unsupported state [{}]", state);
		}
	}

	@Request(ListPairingDevicesRequest.NAME)
	public MessageBody listPairingDevicesRequest(SubsystemContext<PairingSubsystemModel> context) {
		return listPairingDevicesHandler.listPairingDevices(context.models());
	}

	@Request(StartPairingRequest.NAME)
	public MessageBody startPairing(
			SubsystemContext<PairingSubsystemModel> context,
			PlatformMessage request,
			@Named(StartPairingRequest.ATTR_PRODUCTADDRESS) String productAddress,
			@Named(StartPairingRequest.ATTR_MOCK)           Boolean mock
	) {
		ProductCatalogEntry product = loader.get(context, productAddress).orElseThrow(() -> new ErrorEventException(Errors.CODE_MISSING_PARAM, StartPairingRequest.ATTR_PRODUCTADDRESS));
		if(Boolean.TRUE.equals(mock)) {
			PairingUtils.setMockPairing(context);
		}
		return PairingStateMachine.get( context ).startPairing(request, product);
	}

	@Request(SearchRequest.NAME)
	public MessageBody search(
			SubsystemContext<PairingSubsystemModel> context,
			PlatformMessage request,
			@Named(SearchRequest.ATTR_PRODUCTADDRESS) String productAddress,
			@Named(SearchRequest.ATTR_FORM)           Map<String, Object> form
	) {
		if(StringUtils.isEmpty(productAddress)) {
			productAddress = context.model().getSearchProductAddress();
		}
		Optional<ProductCatalogEntry> product;
		if(StringUtils.isEmpty(productAddress)) {
			product = Optional.empty();
		}
		else {
			product = loader.get(context, productAddress);
			Errors.assertValidRequest(product.isPresent(), "Invalid productAddress");
		}
		form = Optional.ofNullable( form ).orElse( ImmutableMap.of() );
		return PairingStateMachine.get( context ).search( request, product, form );
	}
	
	@Request(FactoryResetRequest.NAME)
	public MessageBody factoryReset(SubsystemContext<PairingSubsystemModel> context, PlatformMessage request) {
		if(StringUtils.isEmpty(context.model().getSearchProductAddress(""))) {
			throw new PairingSubsystemCapability.RequestStateInvalidException("Can't factory reset while there is no product selected to pair");
		}
		ProductCatalogEntry product = loader.getCurrent(context).orElseThrow(() -> new IllegalStateException("Unable to load selected product"));
		return PairingStateMachine.get( context ).factoryReset( request, product );
	}
	
	@Request(ListHelpStepsRequest.NAME)
	public MessageBody listHelpSteps(SubsystemContext<PairingSubsystemModel> context) {
		return listHelpStepsHandler.listHelpSteps(context);
	}
	
	@Request(StopSearchingRequest.NAME)
	public MessageBody stopSearching(SubsystemContext<PairingSubsystemModel> context) {
		return stopSearching.stopSearching(context);
	}
	
	@Request(DismissAllRequest.NAME)
	public MessageBody dismissAll(SubsystemContext<PairingSubsystemModel> context) {
		return dismissHandler.dismissAll(context);
	}
	
	@OnMessage(types = S2PinRequiredEvent.NAME)
	public void onS2PinRequired(SubsystemContext<PairingSubsystemModel> context, PlatformMessage message) {
		S2PinPairing.onRequired(context, message);
	}

	@OnMessage(types = S2PinFinishedEvent.NAME)
	public void onS2PinFinished(SubsystemContext<PairingSubsystemModel> context, PlatformMessage message) {
		S2PinPairing.onFinished(context, message);
	}

	@Request(GetS2PinRequestRequest.NAME)
	public MessageBody getS2PinRequest(SubsystemContext<PairingSubsystemModel> context, PlatformMessage request) {
		return S2PinPairing.getRequest(context, request);
	}

	@Request(SubmitS2PinRequest.NAME)
	public MessageBody submitS2Pin(SubsystemContext<PairingSubsystemModel> context, PlatformMessage request) {
		return S2PinPairing.submit(context, request);
	}

	@Request(CancelS2PinRequest.NAME)
	public MessageBody cancelS2Pin(SubsystemContext<PairingSubsystemModel> context, PlatformMessage request) {
		return S2PinPairing.cancel(context, request);
	}

	@Request(GetKitInformationRequest.NAME)
	public MessageBody getKitInformation(
			SubsystemContext<PairingSubsystemModel> context,
			PlatformMessage request) {
		
		Hub hub = hubDao.findHubForPlace(context.getPlaceId());
		if(hub == null) {
			throw new PairingSubsystemCapability.HubMissingException("Hub is not part of a kit");
		}
		String hubId = hub.getId();
		List<Map<String,Object>> devices = new ArrayList<>();		
		Kit kit = kitDao.getKit(hubId);
		if (kit != null) {
			for (KitDevice device : kit.getSortedDevices()) {
				String type = KitUtil.getProductId(device.getType());
				String protocolId = Address.hubProtocolAddress(hubId, "ZIGB", ProtocolDeviceId.fromRepresentation(KitUtil.zigbeeIdToProtocolId(device.getEuid()))).toString();
				KitDeviceId kitId = new KitDeviceId();
				kitId.setProductId(type);
				kitId.setProtocolAddress(protocolId);
				devices.add(kitId.toMap());
			}
		}
		
		return 
				GetKitInformationResponse
				.builder()
				.withKitInfo(devices)
				.build();
	}
	

}

