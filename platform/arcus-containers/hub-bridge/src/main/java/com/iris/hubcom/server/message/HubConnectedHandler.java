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
package com.iris.hubcom.server.message;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.google.inject.name.Named;
import com.iris.bridge.bus.PlatformBusService;
import com.iris.bridge.server.session.Session;
import com.iris.capability.attribute.transform.BeanAttributesTransformer;
import com.iris.core.dao.HubDAO;
import com.iris.core.dao.PlatformOwnedHubAttributes;
import com.iris.hubcom.server.session.HubSession;
import com.iris.hubcom.server.session.HubSession.RevokeCause;
import com.iris.hubcom.server.session.HubSession.State;
import com.iris.hubcom.server.session.HubSession.UnauthorizedReason;
import com.iris.messages.MessageBody;
import com.iris.messages.MessageConstants;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.HubAdvancedCapability;
import com.iris.messages.capability.HubCapability;
import com.iris.messages.capability.HubNetworkCapability;
import com.iris.messages.errors.Errors;
import com.iris.messages.model.Hub;
import com.iris.messages.services.PlatformConstants;
import com.iris.platform.hub.registration.HubRegistrationRegistry;
import com.iris.platform.partition.Partitioner;
import com.iris.platform.partition.PlatformPartition;
import com.iris.population.HubPopulationResolver;
import com.iris.population.PlacePopulationCacheManager;
import com.iris.util.LogThrottle;

@Singleton
public class HubConnectedHandler extends DirectMessageHandler {

   public static final String INCORRECT_ACCOUNT_CODE = "error.hub.incorrectaccount";
   public static final String INCORRECT_ACCOUNT_MSG = "Reported incorrect account.";
   public static final String INCORRECT_PLACE_CODE = "error.hub.incorrectplace";
   public static final String INCORRECT_PLACE_MSG = "Reported incorrect place.";
   public static final String DEFAULT_HUB_NAME = "Smart Hub";
   // WebSocket close status for a policy violation
   static final int CLOSE_REFUSED = 1008;

   private static final Logger log = LoggerFactory.getLogger(HubConnectedHandler.class);

   private final HubDAO hubDao;
   private final BeanAttributesTransformer<Hub> hubTransformer;
   private final Partitioner partitioner;
   private final HubRegistrationRegistry hubRegistrationRegistry;
   private final HubPopulationResolver hubPopulationResolver;

   // a hub can repeat any of these as often as it reconnects, so each is logged at warn once an hour
   // per hub
   private final LogThrottle refusedHubWarnings = new LogThrottle(1, TimeUnit.HOURS);
   private final LogThrottle refusedPlaceWarnings = new LogThrottle(1, TimeUnit.HOURS);
   private final LogThrottle repeatedConnectWarnings = new LogThrottle(1, TimeUnit.HOURS);
   private final LogThrottle errorWarnings = new LogThrottle(1, TimeUnit.HOURS);
   private final LogThrottle firmwareWarnings = new LogThrottle(1, TimeUnit.HOURS);
   private final LogThrottle missingPlaceWarnings = new LogThrottle(1, TimeUnit.HOURS);

   // what came of a connect
   private enum Outcome {
      // the hub is authorized for its row's place
      AUTHORIZED,
      // it waits to be registered, or for its answer to a registration; an answer may authorize it
      WAITING,
      // it was refused; nothing may authorize it on this session
      REFUSED
   }

   @Inject(optional = true)
   @Named("hub.auto_deregister")
   private boolean autoDeregister = false;

   @Inject(optional = true)
   @Named("hub.allow.update.attributes")
   private boolean allowUpdateAttributes = true;

   @Inject
   public HubConnectedHandler(
         PlatformBusService bus,
         BeanAttributesTransformer<Hub> hubTransformer,
         HubDAO hubDao,
         Partitioner partitioner,
         HubRegistrationRegistry hubRegistrationRegistry,
         HubPopulationResolver hubPopulationResolver,
         PlacePopulationCacheManager populationCacheMgr
   ) {
      super(bus, populationCacheMgr);
      this.hubDao = hubDao;
      this.hubTransformer = hubTransformer;
      this.partitioner = partitioner;
      this.hubRegistrationRegistry = hubRegistrationRegistry;
      this.hubPopulationResolver = hubPopulationResolver;
   }

   @Override
   public String supportsMessageType() {
      return MessageConstants.MSG_HUB_CONNECTED_EVENT;
   }

   @Override
   protected void doHandle(Session session, PlatformMessage msg) {
      try {
         onConnected(session, msg);
      }
      catch(Exception e) {
         // the source's service name and the exception's message can hold what the hub sent
         String hubId = ((HubSession) session).getHubId();
         errorWarnings.warn(log, hubId, "Error processing connection for hub [{}] from [{}], closing session: {}", hubId, LogThrottle.clean(msg.getSource()), LogThrottle.clean(e));
         log.debug("Error processing connection for hub [{}]", hubId, e);
         ((HubSession) session).revoke(RevokeCause.CONNECT_ERROR, 1002);
      }
   }

   protected void onConnected(Session session, PlatformMessage msg) {
      HubSession hubSession = (HubSession) session;
      // the hub the session's client certificate names; everything below reads and writes only its row
      String hubId = hubSession.getHubId();
      // The agent sends one connect per connection. Handlers run concurrently, so a second one would
      // race the first, and could leave the session authorized for a place its row no longer has.
      // It is refused before anything is read, and the session closed; the hub's next connection is
      // handled from the start.
      if(!hubSession.firstConnect()) {
         repeatedConnectWarnings.warn(log, hubId + " second", "Closing session for hub [{}]: it sent a second connect", hubId);
         hubSession.revoke(RevokeCause.SECOND_CONNECT, CLOSE_REFUSED);
         return;
      }
      if(!isFromSessionHub(hubId, msg)) {
         hubSession.revoke(RevokeCause.OTHER_HUB, CLOSE_REFUSED);
         return;
      }

      // A registration the platform sent can be pending, answered or have authorized the session,
      // before or while the connect is handled. A refusal wins over it: the session is closed. (When
      // the connect only leaves the hub waiting, an answer may authorize it.)
      // Marking the session refused also stops a registration the platform sends later (to a hub below
      // the minimum firmware, say) from being answered and authorizing it.
      if(connect(hubSession, hubId, msg) == Outcome.REFUSED && !hubSession.markRefused()) {
         repeatedConnectWarnings.warn(log, hubId + " refused", "Closing session for hub [{}]: its connect was refused while a registration was under way", hubId);
         hubSession.revoke(RevokeCause.REFUSED_CONNECT, CLOSE_REFUSED);
      }
   }

   private Outcome connect(HubSession session, String hubId, PlatformMessage msg) {
      MessageBody hubConnectedEvent = msg.getValue();

      String agentVersion = HubAdvancedCapability.getAgentver(hubConnectedEvent);
      session.setClientVersion(agentVersion);

      session.setFirmwareVersion(HubAdvancedCapability.getOsver(hubConnectedEvent));
      log.trace("Handling Hub Connected Event:  Hub Id = {}", hubId );

      Hub persistedHub = hubDao.findById(hubId);

      if(persistedHub == null && HubCapability.getAccount(hubConnectedEvent) != null && autoDeregister) {
         sendDeregister(session,  hubId, msg.getPlaceId());
         return Outcome.REFUSED;
      }

      Hub minimalHub = new Hub();
      minimalHub.setId(hubId);
      minimalHub.setPlace(persistedHub == null ? null : persistedHub.getPlace());
      minimalHub.setModel(persistedHub == null ? HubCapability.getModel(hubConnectedEvent) : persistedHub.getModel());
      final boolean isBelowMinimumFirmwareVersion = upgradeIfNeeded(session, minimalHub, hubConnectedEvent);
      if (!session.getClient().isAuthenticated()) {
         updateUnauthorizedReason(session, UnauthorizedReason.UNAUTHENTICATED);
         log.info("Not saving unauthenticated hub at ip [{}]", session.getChannel().remoteAddress());
         return Outcome.REFUSED;
      }
      
      if (isBelowMinimumFirmwareVersion) {
         updateUnauthorizedReason(session, UnauthorizedReason.BELOW_MIN_FW);
      }
      if (isBelowMinimumFirmwareVersion && persistedHub == null) {
         log.info("Not saving hub [{}] because it is below min version and has not yet been registered", hubId);
         return Outcome.REFUSED;
      }

      // this is from the factory firmware, but it isn't a legal enumeration value so it
      // will blow out the transformer, so we have to remove it
      if("INITIAL".equals(hubConnectedEvent.getAttributes().get(HubCapability.ATTR_STATE))) {
         hubConnectedEvent.getAttributes().remove(HubCapability.ATTR_STATE);
      }
      Hub incomingHub = hubTransformer.transform(hubConnectedEvent.getAttributes());
      // the same ID when the hub sent one (checked above), and the session's when it didn't
      incomingHub.setId(hubId);
      Outcome outcome;
      if(persistedHub == null) {
         // a hub below the minimum firmware without a row returned above, so this one is always given
         // the registration state the platform decides, never the one it reported
         if(incomingHub.getAccount() != null) {
            log.warn("Orphaned hub detected.  Hub [{}] connected with no record and account id [{}].", incomingHub.getId(), incomingHub.getAccount());
            updateUnauthorizedReason(session, UnauthorizedReason.ORPHANED);
            incomingHub.setAccount(null);
            incomingHub.setPlace(null);
            incomingHub.setRegistrationState(HubCapability.REGISTRATIONSTATE_ORPHANED);
            outcome = Outcome.REFUSED;
         } else {
            updateUnauthorizedReason(session, UnauthorizedReason.UNREGISTERED);
            incomingHub.setRegistrationState(HubCapability.REGISTRATIONSTATE_UNREGISTERED);
            outcome = Outcome.WAITING;
         }
         // deleted, and revoked, while this was under way: don't create a row for it
         if(session.isRevoked()) {
            return Outcome.REFUSED;
         }
         log.debug("Creating hub record", hubId );
         
         createHubRecord(incomingHub, hubConnectedEvent);

      } else {
         log.trace("Verifying hub", hubId );
         outcome = verifyHub(session, persistedHub, incomingHub, msg.getCorrelationId(), isBelowMinimumFirmwareVersion, hubConnectedEvent);
      }

      // at this point we have a hub record so we can associate it with the proper partition: its
      // row's place, never the one the hub reported (a new row has none)
      UUID placeId = persistedHub == null ? null : persistedHub.getPlace();
      PlatformPartition partition = null;
      if(placeId == null) {
         partition = partitioner.getPartitionForHubId(hubId);
      }
      else {
         partition = partitioner.getPartitionForPlaceId(placeId);
      }
      session.setPartition(partition);
      return outcome;
   }



   /**
    * The connect event names its hub in the source address and in its body (hub:id, and base:id maps
    * onto the same property). hub-bridge's message filter drops a message whose source address names
    * another hub, but not one whose body does, and this handler used to create the row, and authorize
    * the session, for the hub in the body. A connect event naming any hub but the session's is refused
    * before anything is read or written.
    */
   private boolean isFromSessionHub(String hubId, PlatformMessage msg) {
      if(!Objects.equals(hubId, msg.getSource().getHubId())) {
         refusedHubWarnings.warn(log, hubId + " source", "Refusing connected event for hub [{}] from [{}]", hubId, LogThrottle.clean(msg.getSource()));
         return false;
      }
      Map<String, Object> attributes = msg.getValue().getAttributes();
      for(String name : new String[] { HubCapability.ATTR_ID, Capability.ATTR_ID }) {
         Object claimedId = attributes.get(name);
         if(claimedId != null && !StringUtils.isBlank(claimedId.toString()) && !hubId.equals(claimedId.toString())) {
            refusedHubWarnings.warn(log, hubId + " id", "Refusing connected event from hub [{}] with [{}] = [{}]", hubId, name, LogThrottle.clean(claimedId));
            return false;
         }
      }
      return true;
   }

   private boolean upgradeIfNeeded(Session session, Hub hub, MessageBody request) {
      String hardwareVersion = HubAdvancedCapability.getHardwarever(request);
      String firmwareVersion = HubAdvancedCapability.getOsver(request);
      String agentVersion = HubAdvancedCapability.getAgentver(request);

      String connType = HubNetworkCapability.getType(request);
      // the versions and connection type are what the hub reported
      log.info("{} connected: model={}, conn={}, remoteIp={}, hwVer={}, osVer={}, agentVer={}",
            hub.getId(), LogThrottle.clean(hub.getModel()), LogThrottle.clean(connType), session.getChannel().remoteAddress(),
            LogThrottle.clean(hardwareVersion), LogThrottle.clean(firmwareVersion), LogThrottle.clean(agentVersion));

      if (firmwareVersion == null || firmwareVersion.equalsIgnoreCase("unknown")) {
         firmwareWarnings.warn(log, hub.getId(), "Hub [{}] firmware version is unknown", hub.getId());
         return false;
      }

      //require upgrade
      hubRegistrationRegistry.online(hub.getId());
      
      MessageBody msgBody = hubRegistrationRegistry.upgradeIfNeeded(hub, firmwareVersion, hubPopulationResolver.getPopulationNameForHub(hub));
      if (msgBody == null) {
    	  return false;
      }
      PlatformMessage msg = HubRegistrationRegistry.firmwareUpgradeRequest(msgBody, hub).create();
      sendToHub(session, msg);
   
      return true;
   }

   private void createHubRecord(Hub hub, MessageBody evt) {
      // make sure account and place are null just in case the hub is returning stale data
      hub.setAccount(null);
      hub.setPlace(null);
      hub.setName(DEFAULT_HUB_NAME);
      hubDao.save(hub);

      if (allowUpdateAttributes) {
         hubDao.updateAttributes(hub.getId(), PlatformOwnedHubAttributes.strip(hub.getId(), null, evt.getAttributes()));
      }
      

  }

   private Outcome verifyHub(Session session, Hub persistedHub, Hub incomingHub, String correlationId, boolean isBelowMinimumFirmwareVersion, MessageBody evt) {
      // nothing the hub sends changes the row's ID, account, place or registration state
      Map<String, Object> reported = PlatformOwnedHubAttributes.strip(persistedHub.getId(), persistedHub, evt.getAttributes());

      // update the version information on the persisted hub always to make sure the db is consistent
      // with the value reported by the hub and send ValueChange's to ensure the other systems are in sync as well
      // several of these fields really shouldn't change ever, but just in case...

      Map<String, Object> changes = new HashMap<>();
      persistedHub.setCaps(updateIfChanged(persistedHub.getCaps(), incomingHub.getCaps(), Capability.ATTR_CAPS, changes));
      persistedHub.setAgentver(updateIfChanged(persistedHub.getAgentver(), incomingHub.getAgentver(), HubAdvancedCapability.ATTR_AGENTVER, changes));
      persistedHub.setBootloaderVer(updateIfChanged(persistedHub.getBootloaderVer(), incomingHub.getBootloaderVer(), HubAdvancedCapability.ATTR_BOOTLOADERVER, changes));
      persistedHub.setHardwarever(updateIfChanged(persistedHub.getHardwarever(), incomingHub.getHardwarever(), HubAdvancedCapability.ATTR_HARDWAREVER, changes));
      persistedHub.setMfgInfo(updateIfChanged(persistedHub.getMfgInfo(), incomingHub.getMfgInfo(), HubAdvancedCapability.ATTR_MFGINFO, changes));
      persistedHub.setModel(updateIfChanged(persistedHub.getModel(), incomingHub.getModel(), HubCapability.ATTR_MODEL, changes));
      persistedHub.setOsver(updateIfChanged(persistedHub.getOsver(), incomingHub.getOsver(), HubAdvancedCapability.ATTR_OSVER, changes));
      persistedHub.setSerialNum(updateIfChanged(persistedHub.getSerialNum(), incomingHub.getSerialNum(), HubAdvancedCapability.ATTR_SERIALNUM, changes));
      persistedHub.setState(updateIfChanged(persistedHub.getState(), incomingHub.getState(), HubCapability.ATTR_STATE, changes));
      persistedHub.setName(updateIfChanged(persistedHub.getName(), incomingHub.getName(), HubCapability.ATTR_NAME, changes));
      // skip firmware group

      // TODO record hub last connected and last authorized timestamps

      // the only registration state the connect sets, and only on a row without an account
      boolean markUnregistered = false;
      if(!isBelowMinimumFirmwareVersion && persistedHub.getAccount() == null) {
         updateUnauthorizedReason(session, UnauthorizedReason.UNREGISTERED);
         markUnregistered = !HubCapability.REGISTRATIONSTATE_UNREGISTERED.equals(persistedHub.getRegistrationState());
         persistedHub.setRegistrationState(HubCapability.REGISTRATIONSTATE_UNREGISTERED);
      }

      if (StringUtils.isBlank(persistedHub.getName())) {
         persistedHub.setName(DEFAULT_HUB_NAME);
         changes.put(HubCapability.ATTR_NAME, DEFAULT_HUB_NAME);
      }

      // Deleted, and revoked, since its row was read: nothing is saved for it.
      if(((HubSession) session).isRevoked()) {
         return Outcome.REFUSED;
      }
      // The connect never changes the account or place, so it saves neither, nor the index tables. The
      // whole-row save wrote back the account, place and registration state as read: a delete landing
      // after the check above, or before its revoke reached this bridge, put the hub back at its place,
      // registered, and a registration landing since the read was undone. A delete now leaves only a
      // row with no account or place, as a report saved after it does (HubDAO.saveReported), and a
      // registration keeps its account and place.
      hubDao.saveReported(persistedHub);
      // Only when the row read had another state, so a hub reconnecting while it waits to be registered
      // can't race its registration. A registration landing between the read and this write keeps its
      // account and place, and the hub is authorized as usual, but its row reads UNREGISTERED until a
      // later RegisterHubV2 for it; nothing gates on that for a row with an account. Not conditional on
      // the account still being empty: that would need a Paxos round at the platform's serial
      // consistency.
      if(markUnregistered) {
         hubDao.updateRegistrationState(persistedHub.getId(), HubCapability.REGISTRATIONSTATE_UNREGISTERED);
      }
      if (allowUpdateAttributes) {
         hubDao.updateAttributes(persistedHub.getId(), reported);
      }

      // if the persisted hub doesn't have an account yet, then bail because we are waiting for
      // the client to send the register message. If it is it below the minimum firmware, then bail
      // as well.
      if(isBelowMinimumFirmwareVersion) {
         return Outcome.REFUSED;
      }
      if(persistedHub.getAccount() == null) {
         return Outcome.WAITING;
      }
      // registration sets the account and place together, so this row is broken; there is no place to
      // authorize the hub for, or to send it in a registration (before, it was authorized for "null")
      if(persistedHub.getPlace() == null) {
         missingPlaceWarnings.warn(log, persistedHub.getId(), "Not authorizing hub [{}]: its row has an account but no place", persistedHub.getId());
         updateUnauthorizedReason(session, UnauthorizedReason.UNREGISTERED);
         return Outcome.REFUSED;
      }

      // TODO:  checks for registration or lost data, for now as long as the account's line up send the hey hey
      // for now if the incomingHub doesn't have an account id, but the record does, we'll just send the
      // hub the account and place information from the existing hub so that restarting the agent, which
      // doesn't have
      if(incomingHub.getAccount() == null && persistedHub.getAccount() != null) {
         // don't need to worry about the changes because this will result in a base:Added when it succeeds
         sendHubRegistered(session, incomingHub.getId(), persistedHub.getAccount(), persistedHub.getPlace());
         return Outcome.WAITING;
      }
      else if(!Objects.equals(persistedHub.getAccount(), incomingHub.getAccount())) {
         refuse(session, incomingHub, correlationId, UnauthorizedReason.INVALID_ACCOUNT, INCORRECT_ACCOUNT_CODE, INCORRECT_ACCOUNT_MSG);
         return Outcome.REFUSED;
      }
      // An authorized session acts for its place: hub-bridge stamps that place on everything the hub
      // sends and delivers that place's messages to it. So it is the row's place, never the reported
      // one. A hub reporting another place in the same account, e.g. after restoring a backup from
      // that place's hub, holds that place's devices, PIN hashes and alarm settings, so it is refused
      // like a hub reporting another account. Re-sending its registration wouldn't correct it: the
      // agent rejects a registration, without answering, once it has an account.
      else if(incomingHub.getPlace() != null && !Objects.equals(persistedHub.getPlace(), incomingHub.getPlace())) {
         refusedPlaceWarnings.warn(log, persistedHub.getId(), "Not authorizing hub [{}]: it reported place [{}] but is registered at [{}]", persistedHub.getId(), incomingHub.getPlace(), persistedHub.getPlace());
         refuse(session, incomingHub, correlationId, UnauthorizedReason.INVALID_PLACE, INCORRECT_PLACE_CODE, INCORRECT_PLACE_MSG);
         return Outcome.REFUSED;
      }
      else {
         return notifyAuthorized(session, persistedHub, correlationId, changes, reported) ? Outcome.AUTHORIZED : Outcome.REFUSED;
      }
   }

   // doesn't authorize the hub, so the agent reconnects after a while
   private void refuse(Session session, Hub incomingHub, String correlationId, UnauthorizedReason reason, String code, String message) {
      updateUnauthorizedReason(session, reason);
      sendToHub(session, PlatformMessage.buildMessage(
            Errors.fromCode(code, message),
            Address.platformService(PlatformConstants.SERVICE_HUB),
            Address.fromString(incomingHub.getAddress()))
            .withCorrelationId(correlationId)
            .withPlaceId(incomingHub.getPlace())
            .create());
   }

   private <V> V updateIfChanged(V persistedValue, V incomingValue, String attribute, Map<String, Object> changes) {
      if(incomingValue == null) {
         return persistedValue;
      }
      if(Objects.equals(persistedValue, incomingValue)) {
         return persistedValue;
      }
      changes.put(attribute, incomingValue);
      return incomingValue;
   }

   private void sendHubRegistered(Session session, String hubId, UUID accountId, UUID placeId) {
      Map<String,Object> attrs = new HashMap<>();
         attrs.put(HubCapability.ATTR_ACCOUNT, String.valueOf(accountId));
         attrs.put(HubCapability.ATTR_PLACE, String.valueOf(placeId));

      // not when the hub has answered a registration the platform sent, or is authorized by it
      if(!((HubSession) session).startRegistration()) {
         return;
      }
      updateUnauthorizedReason(session, UnauthorizedReason.REGISTERING);
      sendToHub(session, PlatformMessage.buildMessage(
            MessageBody.buildMessage(MessageConstants.MSG_HUB_REGISTERED_REQUEST, attrs),
            Address.platformService(PlatformConstants.SERVICE_HUB),
            Address.hubService(hubId, "hub"))
            .withPlaceId(placeId)
            .create());
   }

   // hub is the hub's row, so the session, and the events sent for it, get the row's place; reported
   // is what the hub reported less the attributes only the platform sets
   private boolean notifyAuthorized(Session session, Hub hub, String correlationId, Map<String, Object> changes, Map<String, Object> reported) {
      Address hubAddress = Address.fromString(hub.getAddress());
      authorized(session, hub, correlationId);
      // revoked meanwhile (authorized does nothing then): nothing is reported for it
      if(((HubSession) session).isRevoked()) {
         return false;
      }
      // even with the attribute report, send the old value change in case the UI's are dependent on it.
      if(!changes.isEmpty()) {
         sendToPlatform(
            PlatformMessage
               .buildBroadcast(
                  MessageBody.buildMessage(Capability.EVENT_VALUE_CHANGE, changes),
                  hubAddress
               )
               .withPlaceId(hub.getPlace())
               .withPopulation(getPlacePopulationCacheManager().getPopulationByPlaceId(hub.getPlace()))
               .create()
         );
      }
      sendToPlatform(
         PlatformMessage
            .buildBroadcast(
               MessageBody.buildMessage(Capability.EVENT_REPORT, reported),
               hubAddress
            )
            .withPlaceId(hub.getPlace())
            .withPopulation(getPlacePopulationCacheManager().getPopulationByPlaceId(hub.getPlace()))
            .create()
      );
      return true;
   }

   private void sendDeregister(Session session, String hubId, String placeId) {
      PlatformMessage deregister = PlatformMessage.buildMessage(HubAdvancedCapability.DeregisterEvent.instance(),
            Address.platformService(PlatformConstants.SERVICE_HUB),
            Address.hubAddress(hubId))
            .withPlaceId(placeId)
            .create();
      sendToHub(session, deregister);
   }
   

}

