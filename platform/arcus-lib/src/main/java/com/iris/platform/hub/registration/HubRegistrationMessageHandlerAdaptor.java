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
package com.iris.platform.hub.registration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.iris.messages.ErrorEvent;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.capability.HubAdvancedCapability;
import com.iris.messages.capability.HubAdvancedCapability.FirmwareUpdateResponse;
import com.iris.messages.model.HubRegistrationErrors;

@Singleton
public class HubRegistrationMessageHandlerAdaptor  {
   private static final Logger logger = LoggerFactory.getLogger(HubRegistrationMessageHandlerAdaptor.class);   
   private final HubRegistrationRegistry hubRegistrationRegistry;
   
   @Inject
   public HubRegistrationMessageHandlerAdaptor(
         HubRegistrationRegistry hubRegistrationRegistry
   ) {
	   this.hubRegistrationRegistry = hubRegistrationRegistry;
   }
      
   /**
    * Records a failed firmware upgrade. True if the message was the hub failing the upgrade the
    * registry offered it.
    */
   public boolean handleErrorEvent(String hubId, PlatformMessage message) {
	   if(message.getValue() instanceof ErrorEvent) {
		   ErrorEvent value = (ErrorEvent) message.getValue();
         // every request the hub fails comes back as an Error, so only one answering the
         // registry's FirmwareUpdateRequest is a failed upgrade
         if(!HubRegistrationRegistry.isFirmwareUpgradeReply(message)) {
            logger.debug("Hub [{}] error [{}] to [{}] doesn't answer the registry's firmware upgrade request, not recording it", hubId, value.getCode(), message.getDestination());
            return false;
         }
		   hubRegistrationRegistry.firmwareUpgradeFailed(hubId, value.getCode(), value.getMessage());
		   return true;
	   }
	   return false;
   }

   /**
    * Records a refused firmware upgrade. True if the message was the hub refusing the upgrade the
    * registry offered it.
    */
   public boolean handleFirmwareUpdateResponse(String hubId, PlatformMessage message) {
	   String status = HubAdvancedCapability.FirmwareUpdateResponse.getStatus(message.getValue());	   
	   if(!FirmwareUpdateResponse.STATUS_OK.equals(status)) {
         // a refusal of an update someone else requested isn't the registry's upgrade failing
         if(!HubRegistrationRegistry.isFirmwareUpgradeReply(message)) {
            logger.debug("Hub [{}] firmware update refusal to [{}] doesn't answer the registry's request, not recording it", hubId, message.getDestination());
            return false;
         }
		   hubRegistrationRegistry.firmwareUpgradeFailed(hubId, HubRegistrationErrors.REFUSED.getCode(), HubRegistrationErrors.REFUSED.getMessage());
		   return true;
	   }
	   return false;
   }

   public void handleFirmwareUpgradeProcessEvent(String hubId, PlatformMessage message) {
      // filtered like the failures, or an update a client requested would leave hub_registration
      // DOWNLOADING with no error when it fails
      if(!HubRegistrationRegistry.isFirmwareUpgradeProgress(message)) {
         logger.debug("Hub [{}] firmware progress to [{}] isn't about the registry's request, not recording it", hubId, message.getDestination());
         return;
      }
	   MessageBody request = message.getValue();
	   String upgradeStatus = HubAdvancedCapability.FirmwareUpgradeProcessEvent.getStatus(request);
	   Double percentDone = HubAdvancedCapability.FirmwareUpgradeProcessEvent.getPercentDone(request);
	   hubRegistrationRegistry.updateFirmwareUpgradeProcess(hubId, upgradeStatus, percentDone); 	   
   }

}

