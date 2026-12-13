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
import com.iris.messages.PlatformMessage;
import com.iris.messages.errors.Errors;
import com.iris.messages.model.Hub;
import com.iris.platform.services.AbstractGetAttributesPlatformMessageHandler;

// TODO:  jettison when the hub can handle get attributes on its own
@Singleton
public class HubGetAttributesHandler extends AbstractGetAttributesPlatformMessageHandler<Hub> {

   @Inject
   public HubGetAttributesHandler(BeanAttributesTransformer<Hub> hubTransformer) {
      super(hubTransformer);
   }

   /**
    * Hub ids are short and guessable, and a hub's attributes include its place. hub-bridge forwards
    * a hub's requests to any destination with the hub's place on them, so the place check applies
    * whatever the source (assertSenderAtPlace): a place header has to be the hub's place, and a
    * client or a hub has to send one. UnauthorizedRequestException is answered as not found, so a
    * refused read gets the same answer as a hub id that doesn't exist.
    */
   @Override
   protected void assertAccessible(Hub context, PlatformMessage msg) {
      super.assertAccessible(context, msg);
      Errors.assertSenderAtPlace(msg, context.getPlace() == null ? null : context.getPlace().toString());
   }
}

