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

import org.apache.commons.lang3.StringUtils;

import com.iris.common.subsystem.SubsystemContext;
import com.iris.common.subsystem.SubsystemUtils;
import com.iris.messages.PlatformMessage;
import com.iris.messages.capability.PairingSubsystemCapability.PairingIdleTimeoutEvent;
import com.iris.messages.model.subs.PairingSubsystemModel;
import com.iris.platform.subsystem.pairing.PairingUtils;
import com.iris.platform.subsystem.pairing.ProductLoaderForPairing.ProductCacheInfo;
import com.iris.prodcat.ProductCatalogEntry;

// FIXME should really split HubSearching and CloudSearching they are fairly different
public class SearchingState extends PairingState {
	private static final String VAR_IDLE_TIMEOUT = "idleTimeout";

	SearchingState() {
		super(PairingStateName.Searching);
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
		return super.onEnter(context);
	}

	@Override
	public void onExit(SubsystemContext<PairingSubsystemModel> context) {
		super.onExit(context);
		context.model().setSearchIdle(false);
		context.model().setSearchIdleTimeout(new Date(0));
		context.setVariable(VAR_IDLE_TIMEOUT, null);
	}

	@Override
	public String search(SubsystemContext<PairingSubsystemModel> context, PlatformMessage request, Optional<ProductCatalogEntry> product, Map<String, Object> form) {
		String next = super.search(context, request, product, form);
		if(name().equals(next)) {
			Integer timeout = product.map(ProductCatalogEntry::getPairingIdleTimeoutMs).orElse(null);
			resetIdleTimeout(context, timeout);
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

}
