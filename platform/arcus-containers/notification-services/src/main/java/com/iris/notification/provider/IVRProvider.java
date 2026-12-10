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

import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.codahale.metrics.Counter;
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
import com.iris.notification.message.NotificationMessageRenderer;
import com.iris.notification.provider.twilio.TwilioCallException;
import com.iris.notification.provider.twilio.TwilioSender;
import com.iris.notification.upstream.UpstreamNotificationResponder;
import com.iris.platform.notification.Notification;
import com.iris.platform.notification.provider.NotificationProviderUtil;

/**
 * Places alarm and other phone calls through Twilio.
 *
 * <p>A {@link DispatchException} makes the dispatcher try the whole call again, so this throws one only
 * when no call was placed. Once Twilio may have the call, every later failure is logged instead.
 */
@Singleton
public class IVRProvider implements NotificationProvider {
   private static final Logger logger = LoggerFactory.getLogger(IVRProvider.class);
   private static final IrisMetricSet METRICS = IrisMetrics.metrics(NotificationService.SERVICE_NAME);

   /** Twilio may or may not have placed the call; it was not tried again. */
   public static final String AMBIGUOUS_COUNTER = "ivr.ambiguous.count";
   /** Twilio placed the call, but recording that afterwards failed. */
   public static final String HANDOFF_ERROR_COUNTER = "ivr.handoff.error.count";

   private final Counter ambiguousCounter = METRICS.counter(AMBIGUOUS_COUNTER);
   private final Counter handoffErrorCounter = METRICS.counter(HANDOFF_ERROR_COUNTER);

   private final PersonDAO personDao;
   private final TwilioSender twilio;
   private final UpstreamNotificationResponder responder;
   private final PlaceDAO placeDao;
   private final AccountDAO accountDao;

   @Inject
   public IVRProvider(TwilioSender twilio, PersonDAO personDao, PlaceDAO placeDao, AccountDAO accountDao, NotificationMessageRenderer messageRenderer, UpstreamNotificationResponder responder) {
      this.personDao = personDao;
      this.placeDao = placeDao;
      this.twilio = twilio;
      this.responder = responder;
      this.accountDao = accountDao;
   }

   @Override
   public void notifyCustomer(Notification notification) throws DispatchUnsupportedByUserException, DispatchException {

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
         case AMBIGUOUS:
         default:
            unconfirmed(notification, e);
            return;
         }
      }

      // Twilio has the call. Nothing after this point may throw, or the call would be placed again.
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
    * Twilio may have placed the call. Placing it again could ring the person twice, and asking Twilio
    * whether it exists cannot tell this call from another one to the same number, so it is treated as
    * placed and left for an operator to check.
    */
   private void unconfirmed(Notification notification, TwilioCallException e) {
      ambiguousCounter.inc();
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
