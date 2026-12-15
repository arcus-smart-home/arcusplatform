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

import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import javax.annotation.PreDestroy;

import org.apache.commons.lang3.StringUtils;
import org.eclipse.jdt.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.codahale.metrics.Counter;
import com.google.common.collect.ImmutableMap;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.iris.core.dao.HubRegistrationDAO;
import com.iris.firmware.FirmwareResult;
import com.iris.firmware.FirmwareURLBuilder;
import com.iris.firmware.FirmwareUpdateResolver;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.HubAdvancedCapability;
import com.iris.messages.model.Hub;
import com.iris.messages.model.HubRegistration;
import com.iris.messages.model.HubRegistration.RegistrationState;
import com.iris.messages.model.HubRegistrationErrors;
import com.iris.messages.services.PlatformConstants;
import com.iris.metrics.IrisMetrics;
import com.iris.util.ThreadPoolBuilder;
import com.iris.bootstrap.annotations.WarmUp;

@Singleton
public class HubRegistrationRegistry  {
	private static final Logger logger = LoggerFactory.getLogger(HubRegistrationRegistry.class);

   // The hub answers every request it fails with an Error addressed to the request's source and
   // carrying its correlation id, whatever the request was (an arm refused because a sensor is
   // open, a SetAttributes it rejects). Tagging the FirmwareUpdateRequest this registry sends lets
   // a reply to it be told apart from all of those, which reach hub-bridge as the same message type.
   private static final Address FIRMWARE_UPGRADE_SOURCE = Address.platformService(PlatformConstants.SERVICE_HUB);
   private static final String FIRMWARE_UPGRADE_CORRELATION_PREFIX = "hubfwupgrade-";

	private final HubRegistrationDAO hubRegistrationDao;
	private final ScheduledExecutorService executor;
	private final ConcurrentMap<String, HubRegistration> hubsInRegistration;
	private final long timeoutIntervalMs;
	private final long upgradeTimeoutMs;
	private final FirmwareUpdateResolver resolver;
	private final FirmwareURLBuilder<Hub> urlBuilder;
	private final Hub hubTemplate;

   // Counts every recorded firmware upgrade failure (resolver said UPGRADE_NEEDED but the hub
   // couldn't apply it, or the hub itself reported a download/install error). A hub stuck
   // retrying the same failing upgrade keeps incrementing this on every connect, so a sustained
   // non-zero rate here - as opposed to a single blip - is what "stuck updating" looks like from
   // outside.
   private final Counter firmwareUpgradeFailures = IrisMetrics.metrics("hub.registration").counter("firmware.upgrade.failures");

   // every FirmwareUpdateRequest sent to a hub; compare against the failure
   // counters to see whether offered upgrades are completing
   private final Counter firmwareUpgradesOffered = IrisMetrics.metrics("hub.registration").counter("firmware.upgrade.offered");

   // per-code failure counters, keyed off the bounded HubRegistrationErrors enum; hubs
   // report free-form error codes, and feeding those into metric names would let a
   // misbehaving hub grow the metric registry without bound, so unrecognized codes all
   // land in "other"
   private static final Map<String, Counter> FIRMWARE_UPGRADE_FAILURES_BY_CODE = failureCountersByCode();
   private static final Counter FIRMWARE_UPGRADE_FAILURES_OTHER =
         IrisMetrics.metrics("hub.registration").counter("firmware.upgrade.failures.other");

   private static Map<String, Counter> failureCountersByCode() {
      ImmutableMap.Builder<String, Counter> counters = ImmutableMap.builder();
      for (HubRegistrationErrors error : HubRegistrationErrors.values()) {
         counters.put(error.getCode(), IrisMetrics.metrics("hub.registration")
               .counter("firmware.upgrade.failures." + error.getCode().toLowerCase()));
      }
      return counters.build();
   }

	@Inject
	public HubRegistrationRegistry(HubRegistrationDAO hubRegistrationDao, HubRegistrationConfig config,
			FirmwareUpdateResolver resolver, FirmwareURLBuilder<Hub> urlBuilder) {
		this.hubRegistrationDao = hubRegistrationDao;
		this.resolver = resolver;
		this.urlBuilder = urlBuilder;
		this.executor = ThreadPoolBuilder.newSingleThreadedScheduler("hub-registraion-watchdog");
		this.timeoutIntervalMs = TimeUnit.SECONDS.toMillis(config.getTimeoutIntervalSec());
		this.upgradeTimeoutMs = TimeUnit.MINUTES.toMillis(config.getUpgradeTimeoutMin());
		this.hubsInRegistration = new ConcurrentHashMap<>();
		this.hubTemplate = new Hub();
		hubTemplate.setModel("IH200");
	}

	@WarmUp
	public void start() {
		// 1. Load hub_registration into cache
		initHubRegistrationCache();

		// 2. Setup executor
		executor.scheduleWithFixedDelay(() -> timeout(), timeoutIntervalMs, timeoutIntervalMs, TimeUnit.MILLISECONDS);
	}

	@PreDestroy
	public void stop() {
		executor.shutdownNow();
	}

	public void online(String hubId) {
		HubRegistration curHubReg = hubsInRegistration.computeIfAbsent(hubId,
				(ha) -> this.loadOrCreateNewHubRegistration(hubId));
		curHubReg.setLastConnected(new Date());
		if (RegistrationState.OFFLINE.equals(curHubReg.getState())) {
			curHubReg.setState(RegistrationState.ONLINE);
		}
		curHubReg = hubRegistrationDao.save(curHubReg);
		logger.debug("hubId [{}] is online, hub_registration created at [{}], state is [{}]", curHubReg.getId(),
				curHubReg.getCreated(), curHubReg.getState());
	}

	public void offline(String hubId) {
		HubRegistration curHubReg = hubsInRegistration.get(hubId);
		if (curHubReg != null) {
			if(RegistrationState.DOWNLOADING.equals(curHubReg.getState())) {
				curHubReg.setState(RegistrationState.APPLYING);
			}else{
				curHubReg.setState(RegistrationState.OFFLINE);
			}
			curHubReg = hubRegistrationDao.save(curHubReg);
			logger.debug("hubId [{}] is offline, hub_registration created at [{}], state is [{}]", curHubReg.getId(),
					curHubReg.getCreated(), curHubReg.getState());
		}
	}
	
	public FirmwareResult getTargetFirmware(String model, String currentFirmwareVersion, String population) {
	   if (StringUtils.isNotEmpty(population)) {
	      return resolver.getTargetForVersion(model, currentFirmwareVersion, population);
	   } else {
	      return resolver.getTargetForVersion(model, currentFirmwareVersion);
	   }
	}
	
	@Nullable
	public MessageBody upgrade(Hub hub, String currentFirmwareVersion, String targetFirmware, String priority, boolean showLed) {

      Instant now = Instant.now();
      HubRegistration curHubReg = findHubRegistration(hub.getId());

      if (curHubReg != null && RegistrationState.APPLYING.equals(curHubReg.getState()) && targetFirmware != null) {
         // state is APPLYING, but firmwareVersion still did not reach
         // targetFirmware version.  Will log a warning, but do not update the error in hub_registration
         logger.warn(
               "Hub [{}] is at firmware version [{}], but registration state is APPLYING which should not happen.  Will try sending upgrade request again.",
               hub.getId(), currentFirmwareVersion);
      }
      

      // Send Upgrade request to Hub
      if (curHubReg != null) {
         curHubReg.setFirmwareVersion(currentFirmwareVersion);
         curHubReg.setTargetVersion(targetFirmware);
         curHubReg.setUpgradeRequestTime(new Date(now.toEpochMilli()));
         curHubReg.setState(RegistrationState.DOWNLOADING);   //We are setting it here to ensure the state change even if we don't get any "hubadv:FirmwareUpgradeProcess" event.
         curHubReg.setDownloadProgress(0);
         hubRegistrationDao.save(curHubReg);
      }
      String firmwareURL = urlBuilder.buildURL(hub, targetFirmware);

      logger.info("Sending firmware update request to hub [{}]: {} -> target [{}], url [{}]",
            hub.getId(), currentFirmwareVersion, targetFirmware, firmwareURL);
      firmwareUpgradesOffered.inc();

      MessageBody upgrade = HubAdvancedCapability.FirmwareUpdateRequest.builder()
    		.withUrl(firmwareURL)
            .withPriority(priority)
            .withType(HubAdvancedCapability.FirmwareUpdateRequest.TYPE_FIRMWARE)
            .withShowLed(showLed)
            .build();
      return upgrade;
	}

   /**
    * Wraps an upgrade from {@link #upgradeIfNeeded} in the message to send the hub, tagged so
    * that {@link #isFirmwareUpgradeReply} recognizes the hub's answer to it.
    */
   public static PlatformMessage.Builder firmwareUpgradeRequest(MessageBody upgrade, Hub hub) {
      return PlatformMessage.buildMessage(upgrade, FIRMWARE_UPGRADE_SOURCE, Address.fromString(hub.getAddress()))
            .withCorrelationId(FIRMWARE_UPGRADE_CORRELATION_PREFIX + UUID.randomUUID())
            .withPlaceId(hub.getPlace());
   }

   /**
    * True if a message from a hub answers a request built by {@link #firmwareUpgradeRequest}.
    * A reply to a firmware update someone else requested goes back to that requester instead.
    */
   public static boolean isFirmwareUpgradeReply(PlatformMessage message) {
      String correlationId = message.getCorrelationId();
      return correlationId != null
            && correlationId.startsWith(FIRMWARE_UPGRADE_CORRELATION_PREFIX)
            && FIRMWARE_UPGRADE_SOURCE.equals(message.getDestination());
   }

   /**
    * True if a progress event from a hub is about a request built by {@link #firmwareUpgradeRequest}.
    * The agent sends progress to the request's source without its correlation id, so the address
    * is all there is to go on; progress of an update a client requested goes to that client.
    */
   public static boolean isFirmwareUpgradeProgress(PlatformMessage message) {
      return FIRMWARE_UPGRADE_SOURCE.equals(message.getDestination());
   }

	@Nullable
	public MessageBody upgradeIfNeeded(Hub hub, String currentFirmwareVersion) {
	   return upgradeIfNeeded(hub, currentFirmwareVersion, null);
	}

	@Nullable
	public MessageBody upgradeIfNeeded(Hub hub, String currentFirmwareVersion, String population) {
		FirmwareResult targetFirmwareResult = getTargetFirmware(hub.getModel(), currentFirmwareVersion, population);

		HubRegistration curHubReg = findHubRegistration(hub.getId());
		
		if (targetFirmwareResult.getResult() != FirmwareResult.Result.UPGRADE_NEEDED) {
			if (targetFirmwareResult.getResult() == FirmwareResult.Result.UPGRADE_NOT_POSSIBLE) {
				logger.info("Hub [{}] is at firmware version [{}] which can't be upgraded", hub.getId(), currentFirmwareVersion);
				firmwareUpgradeFailed(curHubReg, HubRegistrationErrors.VERSION_CAN_NOT_UPGRADE.getCode(),
						HubRegistrationErrors.VERSION_CAN_NOT_UPGRADE.getMessage(currentFirmwareVersion));
			}
			return null;
		}

		return upgrade(hub, currentFirmwareVersion, targetFirmwareResult.getTarget(), HubAdvancedCapability.FirmwareUpdateRequest.PRIORITY_URGENT, true);
	}

	public boolean updateFirmwareUpgradeProcess(String hubId, String upgradeStatus, Double percentDone) {
		HubRegistration hubReg = findHubRegistration(hubId);
		if (hubReg != null) {
			if (HubRegistration.RegistrationState.DOWNLOADING.name().equalsIgnoreCase(upgradeStatus)) {
				hubReg.setState(HubRegistration.RegistrationState.DOWNLOADING);
				if (percentDone != null) {
					int percentInt = Math.min(100,
							Math.max(0, ((int) Math.round(percentDone.doubleValue() * 10)) * 10));
					hubReg.setDownloadProgress(percentInt);
				}
			}
			hubReg.setLastConnected(new Date());
			hubRegistrationDao.save(hubReg);
			return true;
		} else {
			logger.warn("The hub with id [{}] is already registered but sending firmware update messages to mothership",
					hubId);
			return false;
		}
	}

	public void firmwareUpgradeFailed(String hubId, String code, String msg) {
		// findHubRegistration only looks at the live in-memory cache, which is scoped to hubs
		// currently being tracked for an outstanding upgrade/registration - a hub can connect,
		// get added to it, and then be evicted by timeout() or reach REGISTERED well before its
		// ErrorEvent round-trips back (e.g. a slow download that fails after the cache entry has
		// already aged out). Without the DB fallback a failure in that window is dropped with no
		// log, no counter, and no DB write - silently reproducing the exact "a real failure looks
		// identical to never attempted" problem this is meant to fix.
		HubRegistration hubReg = findHubRegistration(hubId);
		if (hubReg == null) {
			hubReg = hubRegistrationDao.findById(hubId);
		}
		firmwareUpgradeFailed(hubReg, code, msg);
	}

   protected void timeout() {
      logger.debug("HubRegistrationRegistry.timeout is called");
      long currentTimeMs = System.currentTimeMillis();
      for (HubRegistration hubReg : hubsInRegistration.values()) {
         // an exception escaping a scheduleWithFixedDelay task silently cancels every later run,
         // and then nothing trims the cache again, so one bad entry must not end the watchdog
         try {
            expireIfStale(hubReg, currentTimeMs);
         }
         catch (Exception e) {
            logger.warn("Could not check hub [{}] for the upgrade timeout, will retry", hubReg.getId(), e);
         }
      }
   }

   private void expireIfStale(HubRegistration hubReg, long currentTimeMs) {
      // a row loaded at startup can have no lastConnected; dropping it is safe, since the hub's
      // next online() loads it again
      Date lastConnected = hubReg.getLastConnected();
      boolean stale = lastConnected == null || currentTimeMs - lastConnected.getTime() > this.upgradeTimeoutMs;
      logger.trace("Inspecting hub [{}] - [{}] - remove?-[{}]", hubReg.getId(), hubReg.getState(), stale);
      if (!stale) {
         return;
      }
      HubRegistration fromDb = hubRegistrationDao.findById(hubReg.getId());
      hubsInRegistration.remove(hubReg.getId());
      if (fromDb == null) {
         // HubDeletedListener deletes the row when the hub is deleted
         logger.debug("Remove hub with id [{}] from cache because it has no hub_registration row", hubReg.getId());
      } else if (RegistrationState.REGISTERED.equals(fromDb.getState())) {
         logger.debug("Remove hub with id [{}] from cache because state is REGISTERED", hubReg.getId());
      } else {
         logger.warn("Hub with id [{}] has reached upgrade timeout limit, remove from cache.  Current state is [{}]",
               hubReg.getId(), fromDb.getState());
      }
   }

	@Nullable
	protected HubRegistration findHubRegistration(String hubId) {
		return hubsInRegistration.get(hubId);
	}

	private void initHubRegistrationCache() {
		Stream<HubRegistration> allHubRegFromDb = hubRegistrationDao.streamAll();
		if (allHubRegFromDb != null) {
			allHubRegFromDb.forEach((curHubReg) -> {
				if (!RegistrationState.REGISTERED.equals(curHubReg.getState())) {
					hubsInRegistration.putIfAbsent(curHubReg.getId(), curHubReg);
				}
			});
		}
	}

	private HubRegistration loadOrCreateNewHubRegistration(String hubId) {
		HubRegistration curHubReg = hubRegistrationDao.findById(hubId);
		if (curHubReg == null) {
			curHubReg = new HubRegistration();
			curHubReg.setId(hubId);
			curHubReg.setState(RegistrationState.ONLINE);
		}

		return curHubReg;

	}

	private void firmwareUpgradeFailed(HubRegistration hubReg, String code, String msg) {
		firmwareUpgradeFailed(hubReg, code, msg, false);
	}
	
	private void firmwareUpgradeFailed(HubRegistration hubReg, String code, String msg, boolean retry) {
		if (hubReg != null) {
         firmwareUpgradeFailures.inc();
         // per-code counter so a refused update can be told apart from a download error
         Counter byCode = code == null ? null : FIRMWARE_UPGRADE_FAILURES_BY_CODE.get(code);
         (byCode != null ? byCode : FIRMWARE_UPGRADE_FAILURES_OTHER).inc();
			hubReg.setUpgradeErrorCode(code);
			hubReg.setUpgradeErrorMessage(msg);
			hubReg.setUpgradeErrorTime(new Date());
			hubReg.setLastConnected(new Date());
			hubRegistrationDao.save(hubReg);
			logger.warn("Hub with id [{}] firmware upgrade failed, reason - [{}] - [{}]. {}", hubReg.getId(), code, msg, retry?"Will retry.":"Will NOT retry.");
			if(!retry) {
				hubsInRegistration.remove(hubReg.getId());
			}
		}
	}

}

