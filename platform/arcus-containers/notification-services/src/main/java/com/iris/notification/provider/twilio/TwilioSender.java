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
package com.iris.notification.provider.twilio;

import static java.lang.String.format;

import java.net.URI;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.io.SocketConfig;
import org.apache.hc.core5.util.Timeout;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.google.inject.name.Named;
import com.iris.messages.model.Person;
import com.iris.platform.notification.Notification;
import com.iris.platform.notification.provider.ivr.TwilioHelper;
import com.iris.util.Net;
import com.twilio.exception.ApiException;
import com.twilio.http.HttpClient;
import com.twilio.http.HttpMethod;
import com.twilio.http.NetworkHttpClient;
import com.twilio.http.TwilioRestClient;
import com.twilio.rest.api.v2010.account.Call;
import com.twilio.rest.api.v2010.account.CallCreator;
import com.twilio.type.PhoneNumber;

@Singleton
public class TwilioSender {
   private final static String IRIS_ACK_HANDLER_PATH="/ivr/script/ack";
   private final static String IRIS_ACK_EVENT_HANDLER_PATH="/ivr/event/ack";
   private final static String CUSTOM_MESSAGE_PARAM_NAME = "customMessage";
   private final static String SCRIPT_PARAM_NAME = "script";
   private final static Set<String> MACHINE_DETECTION_VALUES = ImmutableSet.of("Enable", "DetectMessageEnd");

   @Inject @Named("twilio.account.from") private String twilioAccountFrom;
   @Inject @Named("twilio.callback.serverurl") private String twilioCallbackServerUrl;
   @Inject(optional = true) @Named("twilio.applicationSid") private String twilioApplicationSid;
   @Inject(optional = true) @Named("twilio.fallbackUrl") private String twilioFallbackUrl;
   private String machineDetection;
   @Inject(optional = true) @Named("twilio.recordCalls") boolean recordCalls=false;
   @Inject(optional = true) @Named("twilio.param.prefix") private String twilioNotificationParamPrefix="_";

   private final String twilioAccountSid;
   private final String twilioAccountAuth;
   private final HttpClient transport;

   @Inject
   public TwilioSender(@Named("twilio.account.sid") String twilioAccountSid, @Named("twilio.account.auth") String twilioAccountAuth, TwilioHttpConfig httpConfig) {
      this(twilioAccountSid, twilioAccountAuth, newTransport(httpConfig.getConnectTimeoutMs(), httpConfig.getReadTimeoutMs()));
   }

   TwilioSender(String twilioAccountSid, String twilioAccountAuth, HttpClient transport) {
      this.twilioAccountSid = twilioAccountSid;
      this.twilioAccountAuth = twilioAccountAuth;
      this.transport = transport;
   }

   /**
    * The SDK's default client with explicit timeouts (see {@link TwilioHttpConfig}), and with Apache
    * HttpClient's own retries turned off: its default strategy re-sends any request, a POST included,
    * that is answered 429 or 503.
    */
   static HttpClient newTransport(int connectTimeoutMs, int readTimeoutMs) {
      Timeout connect = Timeout.ofMilliseconds(connectTimeoutMs);
      Timeout read = Timeout.ofMilliseconds(readTimeoutMs);
      return new NetworkHttpClient(HttpClientBuilder.create()
            .useSystemProperties()
            .setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create()
                  .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(connect)
                        .setSocketTimeout(read)
                        .build())
                  .setDefaultSocketConfig(SocketConfig.custom()
                        .setSoTimeout(read)
                        .setSoKeepAlive(true)
                        .build())
                  .setMaxConnPerRoute(20)
                  .setMaxConnTotal(100)
                  .build())
            .setDefaultRequestConfig(RequestConfig.custom()
                  .setConnectionRequestTimeout(connect)
                  .setResponseTimeout(read)
                  .setConnectionKeepAlive(HttpClient.CONNECTION_KEEP_ALIVE)
                  .build())
            .disableAutomaticRetries());
   }

   /**
    * Replaces the old twilio.ifmachine setting. IfMachine no longer exists on
    * the Calls API, and MachineDetection does not take the same values, so a
    * mechanically renamed setting would otherwise be rejected by Twilio on
    * every call rather than at startup. Note that IfMachine=Hangup has no
    * equivalent: MachineDetection only reports AnsweredBy to the callback.
    */
   @Inject(optional = true)
   public void setMachineDetection(@Named("twilio.machineDetection") String machineDetection) {
      if(machineDetection != null && !MACHINE_DETECTION_VALUES.contains(machineDetection)) {
         throw new IllegalArgumentException(format(
               "twilio.machineDetection must be one of %s, got [%s]",
               MACHINE_DETECTION_VALUES, machineDetection));
      }
      this.machineDetection = machineDetection;
   }

   /**
    * Asks Twilio to place the call, sending the request once.
    *
    * @return the call SID
    * @throws TwilioCallException if Twilio did not return a SID; its outcome says whether the call may
    *         have been placed anyway, and so whether it is safe to try again
    */
   public String sendIVR(Notification notification, Person recipient) throws TwilioCallException {
      CallCreator creator;
      try {
         creator = creatorFor(notification, recipient);
      }
      catch(RuntimeException e) {
         // a bad setting, such as the callback URL, and it will be just as bad next time
         throw new TwilioCallException(TwilioCallOutcome.MISCONFIGURED, "could not build the call request: " + e, e);
      }

      // a client of its own, so what it saw can only be this call's (the connection pool is shared)
      SingleAttemptHttpClient attempt = new SingleAttemptHttpClient(transport);
      try {
         Call call = creator.create(new TwilioRestClient.Builder(twilioAccountSid, twilioAccountAuth).httpClient(attempt).build());
         return call.getSid();
      }
      catch(RuntimeException e) {
         throw failure(e, attempt);
      }
   }

   private CallCreator creatorFor(Notification notification, Person recipient) {
      Map<String,String> messageParameters = notification.getMessageParams() != null ? notification.getMessageParams() : new HashMap<>();

      if(notification.isCustomMessage()){
         messageParameters.put(CUSTOM_MESSAGE_PARAM_NAME, notification.getCustomMessage());
      }

      String parameters = Net.toQueryString(messageParameters, twilioNotificationParamPrefix);

      String linkback = String.join("&", new ImmutableMap.Builder<String,String>()
            .put(SCRIPT_PARAM_NAME, notification.getMessageKey() != null ? notification.getMessageKey() : "ivr.custom")
            .put(TwilioHelper.NOTIFICATION_ID_PARAM_NAME, notification.getEventIdentifier())
            .put(TwilioHelper.NOTIFICATION_EVENT_TIME_PARAM_NAME, Long.toString(notification.getRxTimestamp().toEpochMilli()))
            .put(TwilioHelper.PERSON_ID_PARAM_NAME, notification.getPersonId().toString())
            // a phone password reset is about a person, not a place; the script handler reads a blank place as none
            .put(TwilioHelper.PLACE_ID_PARAM_NAME, notification.getPlaceId() != null ? notification.getPlaceId().toString() : "")
            .build().entrySet().stream()
            .map(e -> format("%s=%s", e.getKey(), Net.urlEncode(e.getValue())))
            .collect(Collectors.toList()));

      String scriptUrl = format("%s%s?%s&%s",
            twilioCallbackServerUrl,
            IRIS_ACK_HANDLER_PATH,
            linkback,
            parameters);

      String statusCallbackUrl = format("%s%s?%s",
            twilioCallbackServerUrl, IRIS_ACK_EVENT_HANDLER_PATH, linkback);

      CallCreator creator = Call.creator(
            new PhoneNumber(recipient.getMobileNumber()),
            new PhoneNumber(twilioAccountFrom),
            URI.create(scriptUrl))
         .setMethod(HttpMethod.GET)
         .setStatusCallback(URI.create(statusCallbackUrl))
         .setStatusCallbackMethod(HttpMethod.GET)
         .setStatusCallbackEvent(Arrays.asList("completed"));

      if(recordCalls){
         creator.setRecord(true);
      }

      if(twilioApplicationSid != null){
         creator.setApplicationSid(twilioApplicationSid);
      }

      if(twilioFallbackUrl != null){
         creator.setFallbackUrl(URI.create(twilioFallbackUrl));
      }

      if(machineDetection != null){
         creator.setMachineDetection(machineDetection);
      }
      return creator;
   }

   private static TwilioCallException failure(RuntimeException e, SingleAttemptHttpClient attempt) {
      TwilioCallOutcome outcome = TwilioCallOutcome.of(e, attempt.wasSent(), attempt.getStatus());
      Integer status = attempt.getStatus();
      if(status == null) {
         return new TwilioCallException(outcome, String.valueOf(e), e);
      }
      if(TwilioRestClient.SUCCESS.test(status)) {
         return new TwilioCallException(outcome, format("Twilio answered HTTP %d, but the answer could not be read", status), e);
      }
      // Twilio's own message usually quotes the phone number, so it is left out of the logs and the audit.
      Integer code = e instanceof ApiException ? ((ApiException) e).getCode() : null;
      String moreInfo = e instanceof ApiException ? ((ApiException) e).getMoreInfo() : null;
      String message = format("Twilio answered HTTP %d", status);
      if(code != null) {
         message += ", error " + code;
      }
      if(moreInfo != null) {
         message += " (" + moreInfo + ")";
      }
      return new TwilioCallException(outcome, message, null);
   }
}
