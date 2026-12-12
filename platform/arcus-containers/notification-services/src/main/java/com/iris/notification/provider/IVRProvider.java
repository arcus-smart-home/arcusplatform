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
package com.iris.notification.provider;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.codahale.metrics.Counter;
import com.google.common.base.Preconditions;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.iris.core.dao.AccountDAO;
import com.iris.core.dao.PersonDAO;
import com.iris.core.dao.PlaceDAO;
import com.iris.messages.model.BaseEntity;
import com.iris.messages.model.Person;
import com.iris.metrics.IrisMetricSet;
import com.iris.metrics.IrisMetrics;
import com.iris.notification.NotificationService;
import com.iris.notification.dispatch.DispatchException;
import com.iris.notification.dispatch.DispatchUnsupportedByUserException;
import com.iris.notification.dispatch.UnconfirmedDispatchException;
import com.iris.notification.message.NotificationMessageRenderer;
import com.iris.notification.provider.twilio.TwilioCallException;
import com.iris.notification.provider.twilio.TwilioHttpConfig;
import com.iris.notification.provider.twilio.TwilioSender;
import com.iris.notification.upstream.UpstreamNotificationResponder;
import com.iris.platform.notification.Notification;
import com.iris.platform.notification.NotificationPriority;
import com.iris.platform.notification.provider.NotificationProviderUtil;
import com.twilio.exception.ApiException;

/**
 * Places alarm and other phone calls through Twilio.
 *
 * <p>A retryable {@link DispatchException} makes the dispatcher try the whole call again, so this throws one
 * only when no call was placed, or, for an alarm call Twilio may have placed, as an
 * {@link UnconfirmedDispatchException} that checks Twilio's call log before the call is placed again. Any
 * other call Twilio may have placed ends with {@link DispatchException#possiblyDelivered}: the phone is not
 * tried again, but the next channel is. Once Twilio has the call, every later failure is logged instead.
 */
@Singleton
public class IVRProvider implements NotificationProvider {
   private static final Logger logger = LoggerFactory.getLogger(IVRProvider.class);
   private static final IrisMetricSet METRICS = IrisMetrics.metrics(NotificationService.SERVICE_NAME);

   /**
    * Twilio may or may not have placed the call. Other than an alarm call, it is not placed again, and the
    * priority strategy moves on to the next channel.
    */
   public static final String AMBIGUOUS_COUNTER = "ivr.ambiguous.count";
   /** The CRITICAL ones among them: alarm calls, which are checked in Twilio's call log. */
   public static final String AMBIGUOUS_CRITICAL_COUNTER = "ivr.ambiguous.critical.count";
   /** Twilio's call log showed the unconfirmed alarm call, so it was not placed again. */
   public static final String VERIFIED_PLACED_COUNTER = "ivr.verify.placed.count";
   /** Twilio's call log did not show the unconfirmed alarm call, so it was placed again. */
   public static final String VERIFIED_NOT_PLACED_COUNTER = "ivr.verify.notplaced.count";
   /** Twilio's call log could not be checked for the unconfirmed alarm call, so it was placed again. */
   public static final String VERIFY_FAILED_COUNTER = "ivr.verify.failed.count";
   /** Twilio placed the call, but recording that afterwards failed. */
   public static final String HANDOFF_ERROR_COUNTER = "ivr.handoff.error.count";
   /**
    * Twilio refused a call because of the credentials, the account or its permissions, or refused an alarm call
    * because it could not reach or may not call the number. Counted on every attempt.
    */
   public static final String REJECTED_COUNTER = "ivr.rejected.count";
   /** The CRITICAL ones among them, which are alarm calls and are tried again. */
   public static final String REJECTED_CRITICAL_COUNTER = "ivr.rejected.critical.count";

   private final Counter ambiguousCounter = METRICS.counter(AMBIGUOUS_COUNTER);
   private final Counter ambiguousCriticalCounter = METRICS.counter(AMBIGUOUS_CRITICAL_COUNTER);
   private final Counter verifiedPlacedCounter = METRICS.counter(VERIFIED_PLACED_COUNTER);
   private final Counter verifiedNotPlacedCounter = METRICS.counter(VERIFIED_NOT_PLACED_COUNTER);
   private final Counter verifyFailedCounter = METRICS.counter(VERIFY_FAILED_COUNTER);
   private final Counter handoffErrorCounter = METRICS.counter(HANDOFF_ERROR_COUNTER);
   private final Counter rejectedCounter = METRICS.counter(REJECTED_COUNTER);
   private final Counter rejectedCriticalCounter = METRICS.counter(REJECTED_CRITICAL_COUNTER);

   private final PersonDAO personDao;
   private final TwilioSender twilio;
   private final UpstreamNotificationResponder responder;
   private final PlaceDAO placeDao;
   private final AccountDAO accountDao;
   private long verifyDelayMs = TwilioHttpConfig.DEFAULT_VERIFY_DELAY_MS;

   @Inject
   public IVRProvider(TwilioSender twilio, PersonDAO personDao, PlaceDAO placeDao, AccountDAO accountDao, NotificationMessageRenderer messageRenderer, UpstreamNotificationResponder responder) {
      this.personDao = personDao;
      this.placeDao = placeDao;
      this.twilio = twilio;
      this.responder = responder;
      this.accountDao = accountDao;
   }

   /** Takes {@code twilio.verifyDelayMs} from the config TwilioSender also sizes its known calls from. */
   @Inject
   public void setTwilioConfig(TwilioHttpConfig config) {
      setVerifyDelayMs(config.getVerifyDelayMs());
   }

   public void setVerifyDelayMs(long verifyDelayMs) {
      Preconditions.checkArgument(verifyDelayMs >= 0, "twilio.verifyDelayMs must not be negative, got %s", verifyDelayMs);
      this.verifyDelayMs = verifyDelayMs;
   }

   @Override
   public void notifyCustomer(Notification notification) throws DispatchUnsupportedByUserException, DispatchException {

      // ivr-callback-server builds every call's script around its place and fails on a call without one, so the
      // person would hear Twilio's application error. No sender asks for a call without a place (a password reset
      // always goes by email), but one that did is refused like a person with no phone number, and the priority
      // strategy moves on to the next channel.
      if (notification.getPlaceId() == null) {
         throw new DispatchUnsupportedByUserException("A call needs a place, and this notification has none.");
      }

      Person recipient = findRecipient(notification);
      if (recipient == null) {
         throw new DispatchUnsupportedByUserException("No person found with id: " + notification.getPersonId());
      }

      // Recipient should have mobile number on file
      String mobileNumber = recipient.getMobileNumber();
      if (mobileNumber == null) {
         throw new DispatchUnsupportedByUserException("Person has no phone number on file.");
      }

      String callSid;
      try {
         callSid = twilio.sendIVR(notification, recipient);
      }
      catch (TwilioCallException e) {
         switch (e.getOutcome()) {
         case NOT_PLACED:
            throw new DispatchException(e);
         case NUMBER_REJECTED:
            throw new DispatchUnsupportedByUserException(e.getMessage());
         case NUMBER_UNREACHABLE:
            // One person's number, not the account, but it can clear. An alarm call is tried again like a rejected
            // one; any other call ends as for a rejected number, without the account-level counter and message.
            if (notification.getPriority() == NotificationPriority.CRITICAL) {
               throw rejected(notification, e);
            }
            throw new DispatchUnsupportedByUserException(e.getMessage());
         case REJECTED:
            throw rejected(notification, e);
         case MISCONFIGURED:
            // a setting sent with every call: no retry can succeed until someone fixes it
            throw DispatchException.permanent(e);
         case AMBIGUOUS:
         default:
            ambiguousCounter.inc();
            if (notification.getPriority() == NotificationPriority.CRITICAL) {
               throw unconfirmedAlarmCall(notification, recipient, e);
            }
            unconfirmed(notification, e);
            throw DispatchException.possiblyDelivered(e);
         }
      }

      handedOff(notification, callSid);
   }

   /** Twilio has the call. Nothing here may throw, or the call would be placed again. */
   private void handedOff(Notification notification, String callSid) {
      try {
         responder.handleHandOff(notification);
      }
      catch (RuntimeException e) {
         handoffErrorCounter.inc();
         logger.error("Twilio accepted call [{}] for [{}] but recording it failed; the call is not placed again",
               callSid, notification.getEventIdentifier(), e);
      }
   }

   private Person findRecipient(Notification notification) throws DispatchException {
      try {
         Map<String, BaseEntity<?, ?>> additionalEntityParams = NotificationProviderUtil.addAdditionalParamsAndReturnRecipient(placeDao, personDao, accountDao, notification);
         return NotificationProviderUtil.getPersonFromParams(additionalEntityParams);
      }
      catch (IllegalArgumentException e) {
         // a malformed person id; it will not parse next time either
         throw e;
      }
      catch (RuntimeException e) {
         // Nothing has gone to Twilio yet, so a lookup that failed (a Cassandra timeout, say) can be tried
         // again. Left as a RuntimeException the dispatcher would treat it as final and never call.
         throw new DispatchException(e);
      }
   }

   /**
    * Twilio refused the call because of the credentials, the account or its permissions, or, for an alarm call,
    * could not reach or may not call the number. It is logged and counted on every attempt so an alert need not
    * wait for the retries to run out. An alarm call is tried again on the normal backoff, because during a
    * Twilio incident a 401, a 404 or an inactive account can come back for a while and then clear; a missed
    * alarm call is worse than a late one. Any other call ends here, and the priority strategy falls back to the
    * next channel.
    */
   private DispatchException rejected(Notification notification, TwilioCallException e) {
      boolean critical = notification.getPriority() == NotificationPriority.CRITICAL;
      rejectedCounter.inc();
      if(critical) {
         rejectedCriticalCounter.inc();
      }
      logger.error("Twilio refused the {} call for [{}] message [{}] on attempt {}: {}. Check the Twilio account, its permissions and the person's number. {}",
            notification.getPriority(), notification.getEventIdentifier(), notification.getMessageKey(), notification.getDeliveryAttempts(),
            e.getMessage(), critical ? "It will be tried again." : "It will not be tried again.");
      return critical ? new DispatchException(e) : DispatchException.permanent(e);
   }

   /**
    * Twilio may have placed an alarm call. For an alarm a missed call is worse than a second one, so after
    * a wait the retry processor looks for the call in Twilio's call log ({@link #callWasPlaced}) and places
    * it again, on the normal backoff, unless the call is there.
    */
   private UnconfirmedDispatchException unconfirmedAlarmCall(Notification notification, Person recipient, TwilioCallException e) {
      ambiguousCriticalCounter.inc();
      logger.error("Twilio did not confirm the alarm call for [{}] message [{}] on attempt {}; Twilio's call log is checked in {} ms and the call is placed again unless it is there. Cause: {}",
            notification.getEventIdentifier(), notification.getMessageKey(), notification.getDeliveryAttempts(), verifyDelayMs, e.getMessage(), e.getCause());
      Instant sentAt = e.getSentAt();
      Instant failedAt = e.getFailedAt();
      return new UnconfirmedDispatchException(e, Duration.ofMillis(verifyDelayMs), () -> callWasPlaced(notification, recipient, sentAt, failedAt));
   }

   /**
    * Looks in Twilio's call log for the alarm call an unconfirmed attempt may have placed.
    *
    * @return true if the call is there, and so must not be placed again; false if it is not there, or if
    *         Twilio could not be asked or gave an answer that could not be read
    */
   private boolean callWasPlaced(Notification notification, Person recipient, Instant sentAt, Instant failedAt) {
      String callSid;
      try {
         Preconditions.checkState(sentAt != null && failedAt != null, "the attempt has no send or failure time");
         callSid = twilio.findCall(recipient, sentAt, failedAt);
      }
      catch (RuntimeException e) {
         verifyFailedCounter.inc();
         logger.warn("Could not check Twilio's call log for the unconfirmed alarm call for [{}] message [{}] ({}), so it is placed again",
               notification.getEventIdentifier(), notification.getMessageKey(), describe(e));
         return false;
      }
      if (callSid == null) {
         verifiedNotPlacedCounter.inc();
         logger.warn("Twilio's call log has no alarm call for [{}] message [{}] since the unconfirmed attempt, so it is placed again",
               notification.getEventIdentifier(), notification.getMessageKey());
         return false;
      }
      verifiedPlacedCounter.inc();
      logger.info("Twilio's call log shows call [{}] for [{}] message [{}], so the unconfirmed alarm call was placed and is not placed again",
            callSid, notification.getEventIdentifier(), notification.getMessageKey());
      handedOff(notification, callSid);
      return true;
   }

   // The lookup's URL holds the phone number, and an exception's message can quote it, so only its type and
   // Twilio's status and error code are given.
   private static String describe(RuntimeException e) {
      if (e instanceof ApiException) {
         ApiException api = (ApiException) e;
         return e.getClass().getSimpleName() + ", HTTP " + api.getStatusCode() + ", error " + api.getCode();
      }
      return e.getClass().getSimpleName();
   }

   /**
    * Twilio may have placed a call that is not an alarm call. For these a second ring is the worse
    * outcome, so the phone is not tried again and the call is left for an operator to check. The caller
    * then throws {@link DispatchException#possiblyDelivered}, so the priority strategy moves on to push and
    * email, which cannot ring the phone. A custom call has no other channel, so it ends here.
    */
   private void unconfirmed(Notification notification, TwilioCallException e) {
      logger.error("Twilio did not confirm the call for [{}] message [{}], so it may or may not have been placed; it is not placed again. Check Twilio's call log. Cause: {}",
            notification.getEventIdentifier(), notification.getMessageKey(), e.getMessage(), e.getCause());
      try {
         responder.handleError(notification, false, "Twilio outcome unknown, not retried: " + e.getMessage());
      }
      catch (RuntimeException re) {
         logger.warn("Could not record the unconfirmed call for [{}]", notification.getEventIdentifier(), re);
      }
   }
}
