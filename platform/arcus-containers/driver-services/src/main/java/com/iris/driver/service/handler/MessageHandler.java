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
/**
 *
 */
package com.iris.driver.service.handler;

import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Future;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.codahale.metrics.Counter;
import com.google.inject.Inject;
import com.iris.capability.key.NamespacedKey;
import com.iris.device.attributes.AttributeMap;
import com.iris.driver.service.executor.DriverExecutor;
import com.iris.driver.service.executor.DriverExecutorRegistry;
import com.iris.messages.MessageBody;
import com.iris.messages.MessageConstants;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.address.DeviceDriverAddress;
import com.iris.messages.address.PlatformServiceAddress;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.PlaceMonitorSubsystemCapability;
import com.iris.messages.errors.Errors;
import com.iris.metrics.IrisMetricSet;
import com.iris.metrics.IrisMetrics;
import com.iris.security.authz.AuthzUtil;

/**
 *
 */
public class MessageHandler implements DriverServiceRequestHandler {
   private final static Logger LOGGER = LoggerFactory.getLogger(MessageHandler.class);
   private static final IrisMetricSet METRICS = IrisMetrics.metrics("drivers");
   private static final Counter REFUSED_FIRMWARE_UPDATE = METRICS.counter("refused.firmwareupdate");
   private static final Counter REFUSED_INSTANCE = METRICS.counter("refused.instance");

   private final DriverExecutorRegistry consumers;

   @Inject
   public MessageHandler(DriverExecutorRegistry consumers) {
      this.consumers = consumers;
   }

   @Override
   public String getMessageType() {
      return MessageConstants.MSG_ANY_MESSAGE_TYPE;
   }

   /* (non-Javadoc)
    * @see com.iris.core.platform.PlatformRequestMessageHandler#isAsync()
    */
   @Override
   public boolean isAsync() {
      return true;
   }

   @Override
   public MessageBody handleMessage(PlatformMessage message) throws Exception {
      DeviceDriverAddress address = (DeviceDriverAddress) message.getDestination();
      LOGGER.trace("DeviceCommandHandler received message [{}] to [{}]", message, address);
      boolean firmwareUpdate = AuthzUtil.isDeviceFirmwareUpdate(message.getMessageType());
      if(firmwareUpdate && !isPlaceMonitor(message.getSource())) {
         return refuseFirmwareUpdate(message, address);
      }
      DriverExecutor executor  = consumers.loadConsumer(address);
      UUID placeId = executor.context().getPlaceId();
      Errors.assertPlaceMatches(message, placeId);
      if(firmwareUpdate && !Objects.equals(placeId, message.getSource().getId())) {
         return refuseFirmwareUpdate(message, address);
      }
      if(isUnknownInstance(message.getMessageType(), executor)) {
         return refuseInstance(message, address);
      }
      Future<Void> handled = executor.fire(message);
      LOGGER.trace("DeviceCommandHandler {} {}", handled.isDone() ? "executed" : "queued", message);
      return null;
   }

   /*
    * The device installs whatever the URL in a firmware update serves, and for a ZigBee device the
    * hub fetches it. The place monitor subsystem of the device's place sends them, with a URL from
    * the firmware catalog, and nothing else should. RoleAuthorizer refuses them from clients; this
    * also stops anything that relays a request for a client, such as a scheduled command, which
    * arrives as the scheduler.
    */
   private static boolean isPlaceMonitor(Address source) {
      return source instanceof PlatformServiceAddress && PlaceMonitorSubsystemCapability.NAMESPACE.equals(source.getGroup());
   }

   // answered as not found, like a device at another place, and returned rather than thrown so the
   // request, URL and all, isn't logged again
   private static MessageBody refuseFirmwareUpdate(PlatformMessage message, Address device) {
      REFUSED_FIRMWARE_UPDATE.inc();
      LOGGER.warn("Refusing [{}] for [{}] from [{}] actor [{}]: only the device's place monitor sends firmware updates",
            clean(message.getMessageType()), device, message.getSource(), message.getActor());
      return Errors.notFound(device);
   }

   /*
    * A driver handles an instanced type, such as base:SetAttributes:x, with its handler for that
    * instance if it has one and otherwise with the named type's, so an instance the device doesn't
    * have would get the named type's behaviour while skipping every check that compares exact
    * types. Drivers declare instances of switches, buttons, irrigation zones and pet tokens, none of
    * which have methods, so no command sent today is instanced.
    */
   private static boolean isUnknownInstance(String type, DriverExecutor executor) {
      NamespacedKey key;
      try {
         key = NamespacedKey.parse(type);
      }
      catch(IllegalArgumentException e) {
         return false;
      }
      if(!key.isInstanced()) {
         return false;
      }
      AttributeMap declared = executor.driver().getBaseAttributes();
      Object instances = declared == null ? null : declared.toMap().get(Capability.ATTR_INSTANCES);
      Object capabilities = instances instanceof Map ? ((Map<?, ?>) instances).get(key.getInstance()) : null;
      return !(capabilities instanceof Collection && ((Collection<?>) capabilities).contains(key.getNamespace()));
   }

   private static MessageBody refuseInstance(PlatformMessage message, Address device) {
      REFUSED_INSTANCE.inc();
      LOGGER.warn("Refusing [{}] for [{}] from [{}] actor [{}]: the device has no such capability instance",
            clean(message.getMessageType()), device, message.getSource(), message.getActor());
      return Errors.unsupportedMessageType(message.getMessageType());
   }

   // the type can come from a client, so strip CR/LF to keep it from forging log lines
   private static String clean(String value) {
      return StringUtils.replaceChars(value, "\r\n", "__");
   }

}

