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
package com.iris.platform.services.hub.handlers;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.iris.capability.attribute.transform.BeanAttributesTransformer;
import com.iris.messages.MessageConstants;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.errors.UnauthorizedRequestException;
import com.iris.messages.model.Hub;
import com.iris.platform.services.AbstractGetAttributesPlatformMessageHandler;

import java.util.Objects;

import org.apache.commons.lang3.StringUtils;

// TODO:  jettison when the hub can handle get attributes on its own
@Singleton
public class HubGetAttributesHandler extends AbstractGetAttributesPlatformMessageHandler<Hub> {

   @Inject
   public HubGetAttributesHandler(BeanAttributesTransformer<Hub> hubTransformer) {
      super(hubTransformer);
   }

   /**
    * Hub ids are short and guessable, and a hub's attributes include its place. A request that
    * carries a place header has to come from the hub's own place whatever its source: hub-bridge
    * stamps a hub's messages with the hub's place and forwards them to any destination, so
    * without this one hub could read another. Services read hubs without a place header;
    * clients always carry one. UnauthorizedRequestException is answered as not found, so a
    * refused read gets the same answer as a hub id that doesn't exist.
    */
   @Override
   protected void assertAccessible(Hub context, PlatformMessage msg) {
      super.assertAccessible(context, msg);
      String placeHeader = msg.getPlaceId();
      if(StringUtils.isEmpty(placeHeader)) {
         if(!MessageConstants.CLIENT.equals(msg.getSource().getNamespace())) {
            return;
         }
      }
      else if(context.getPlace() != null && Objects.equals(context.getPlace().toString(), placeHeader)) {
         return;
      }
      throw new UnauthorizedRequestException(msg.getDestination(), "Actor " + msg.getActor() + " not authorized to access hub " + msg.getDestination());
   }
}

