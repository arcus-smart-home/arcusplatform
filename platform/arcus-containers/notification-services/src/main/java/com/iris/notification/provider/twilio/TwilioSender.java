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
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.ChainElement;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.io.SocketConfig;
import org.apache.hc.core5.util.Timeout;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Ticker;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.google.inject.name.Named;
import com.iris.capability.util.PhoneNumbers;
import com.iris.messages.model.Person;
import com.iris.platform.notification.Notification;
import com.iris.platform.notification.provider.ivr.TwilioHelper;
import com.iris.util.Net;
import com.twilio.base.Page;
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
   // far more than the calls one person gets from this service in the time it takes to check
   private final static long CALL_LOOKUP_PAGE_SIZE = 20;

   /**
    * How long after a request failed a call can be created and still be taken for the one it created: Twilio
    * dates a call by its own clock, and can finish creating it just after its answer was lost. Kept short,
    * since any call created within it, another alarm's included, is taken for this one.
    */
   static final Duration CREATED_AFTER_FAILURE_LIMIT = Duration.ofSeconds(2);

   /**
    * How much longer than the wait before the call log check ({@code twilio.verifyDelayMs}) a call SID stays in
    * {@link #knownCalls}. It covers the unclear request's own read timeout, the window the check searches, a
    * dispatch pool that is slow to run the check, and the lookup itself, with plenty to spare. A SID dropped
    * before the check runs would let the check take that call for the unclear one.
    */
   static final Duration KNOWN_CALL_MARGIN = Duration.ofMinutes(5);
   // far more calls than this service places in that time; past it the oldest SIDs go first
   static final long KNOWN_CALL_LIMIT = 2000;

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

   /**
    * SIDs of the calls this service knows belong to a notification: those Twilio returned when it created them,
    * and those the call log check has already taken for an unclear call. The check skips them, so it cannot take
    * another notification's call, such as a second alarm at the same place calling the same person, for the one
    * it is looking for. Notify requests are partitioned by place, so one instance normally places all of a
    * place's calls.
    */
   private final Cache<String, Boolean> knownCalls;

   @Inject
   public TwilioSender(@Named("twilio.account.sid") String twilioAccountSid, @Named("twilio.account.auth") String twilioAccountAuth, TwilioHttpConfig httpConfig) {
      this(twilioAccountSid, twilioAccountAuth, newTransport(httpConfig.getConnectTimeoutMs(), httpConfig.getReadTimeoutMs()),
            knownCallRetention(httpConfig.getVerifyDelayMs()), Ticker.systemTicker());
   }

   @VisibleForTesting
   TwilioSender(String twilioAccountSid, String twilioAccountAuth, HttpClient transport, Duration knownCallRetention, Ticker ticker) {
      this.twilioAccountSid = twilioAccountSid;
      this.twilioAccountAuth = twilioAccountAuth;
      this.transport = transport;
      this.knownCalls = CacheBuilder.newBuilder()
            .expireAfterWrite(knownCallRetention)
            .maximumSize(KNOWN_CALL_LIMIT)
            .ticker(ticker)
            .build();
   }

   /** How long a call SID stays in {@link #knownCalls}: the wait before the call log check, plus a margin. */
   static Duration knownCallRetention(long verifyDelayMs) {
      return Duration.ofMillis(verifyDelayMs).plus(KNOWN_CALL_MARGIN);
   }

   /**
    * The SDK's default client with explicit timeouts (see {@link TwilioHttpConfig}), changed in three ways:
    * <ul>
    * <li>Apache HttpClient's own retries are off: its default strategy re-sends any request, a POST
    *     included, that is answered 429 or 503.</li>
    * <li>Connections are not reused. A pooled connection that Twilio or a proxy has closed while it sat idle
    *     fails only once the request is written to it, as a reset or a NoHttpResponseException, and by then
    *     nothing says whether the call was created. A new connection for each request costs a TLS handshake
    *     on a call that is rare and must not be lost.</li>
    * <li>{@link SingleAttemptHttpClient#MARK_CONNECTED} runs once the connection, including any proxy tunnel
    *     and the TLS handshake, is made, so a failure before then is known to be one that sent nothing.</li>
    * </ul>
    */
   static HttpClient newTransport(int connectTimeoutMs, int readTimeoutMs) {
      return newTransport(connectTimeoutMs, readTimeoutMs, 20, null);
   }

   /**
    * @param proxy a proxy to use in place of the https.proxyHost system property, for tests
    */
   static HttpClient newTransport(int connectTimeoutMs, int readTimeoutMs, int maxConnPerRoute, HttpHost proxy) {
      Timeout connect = Timeout.ofMilliseconds(connectTimeoutMs);
      Timeout read = Timeout.ofMilliseconds(readTimeoutMs);
      HttpClientBuilder builder = HttpClientBuilder.create()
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
                  .setMaxConnPerRoute(maxConnPerRoute)
                  .setMaxConnTotal(100)
                  .build())
            .setDefaultRequestConfig(RequestConfig.custom()
                  .setConnectionRequestTimeout(connect)
                  .setResponseTimeout(read)
                  .build())
            .setConnectionReuseStrategy((request, response, context) -> false)
            .addExecInterceptorAfter(ChainElement.CONNECT.name(), "twilio-connected", SingleAttemptHttpClient.MARK_CONNECTED)
            .disableAutomaticRetries();
      if(proxy != null) {
         builder.setProxy(proxy);
      }
      return new NetworkHttpClient(builder);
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
      Instant sentAt = Instant.now();
      Call call;
      try {
         call = creator.create(client(attempt));
      }
      catch(RuntimeException e) {
         throw failure(e, attempt, sentAt, Instant.now());
      }
      String sid = call.getSid();
      if(sid != null) {
         knownCalls.put(sid, Boolean.TRUE);
      }
      return sid;
   }

   /**
    * Asks Twilio for a call it created to the recipient from this service's number between {@code sentAt}
    * and just after {@code failedAt}. An alarm call whose outcome was unclear is checked this way before it
    * is placed again.
    *
    * <p>The list is filtered by To, From and a start time no earlier than the send time, so one short page
    * holds every candidate. A call's creation time, which Twilio gives to the second, must then fall between
    * the second the request was sent in and {@link #CREATED_AFTER_FAILURE_LIMIT} after it failed: a call
    * created before the request was sent cannot be the one it created, and one created well after the
    * failure belongs to another notification, such as a second alarm at the same place calling the same
    * person moments later. Inside that window, a call this service created and got a SID back for, or one
    * an earlier check already took, is another notification's and is skipped ({@link #knownCalls}); the call
    * that is found is then taken, so no later check takes it too. A call to the same person created inside
    * the window by another instance of this service would still be taken for this one. A call Twilio dates
    * after the window, or one still queued with no start time (which the start time filter leaves out), is
    * not found, so the alarm call is placed again: a second call is better than a missed one.
    *
    * <p>Arcus keeps a person's number as (555) 555-0100. Twilio accepts that form when a call is placed but
    * lists the call under +15555550100, so the numbers are searched for in that form ({@link #listedForm}).
    *
    * @return the SID of a matching call, or null if there is none
    * @throws RuntimeException if Twilio could not be asked or its answer could not be read
    */
   public String findCall(Person recipient, Instant sentAt, Instant failedAt) {
      Instant since = sentAt.truncatedTo(ChronoUnit.SECONDS);
      Instant until = failedAt.plus(CREATED_AFTER_FAILURE_LIMIT);
      Page<Call> page = Call.reader()
            .setTo(new PhoneNumber(listedForm(recipient.getMobileNumber())))
            .setFrom(new PhoneNumber(listedForm(twilioAccountFrom)))
            .setStartTimeAfter(ZonedDateTime.ofInstant(since, ZoneOffset.UTC))
            .setPageSize(CALL_LOOKUP_PAGE_SIZE)
            .firstPage(client(new SingleAttemptHttpClient(transport)));
      for(Call call : page.getRecords()) {
         ZonedDateTime created = call.getDateCreated();
         if(created != null && !created.toInstant().isBefore(since) && !created.toInstant().isAfter(until) && take(call.getSid())) {
            return call.getSid();
         }
      }
      return null;
   }

   /** Takes a call for the unclear one being checked, unless this service already knows it as another's. */
   private boolean take(String sid) {
      return sid != null && knownCalls.asMap().putIfAbsent(sid, Boolean.TRUE) == null;
   }

   /**
    * The E.164 form Twilio lists a North American number under: +15555550100 for (555) 555-0100, which is
    * how Arcus keeps a person's number, or for 555-555-0100 or 15555550100. Any other number is returned as
    * it is.
    */
   static String listedForm(String number) {
      if(number == null || (number.trim().startsWith("+") && !number.trim().startsWith("+1"))) {
         return number;
      }
      try {
         com.iris.capability.util.PhoneNumber phone = PhoneNumbers.fromString(number);
         return phone == null ? number : "+" + phone.getCountryCode() + phone.getAreaCode() + phone.getNumber();
      }
      catch(IllegalArgumentException e) {
         return number;
      }
   }

   private TwilioRestClient client(HttpClient httpClient) {
      return new TwilioRestClient.Builder(twilioAccountSid, twilioAccountAuth).httpClient(httpClient).build();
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
            .put(TwilioHelper.PLACE_ID_PARAM_NAME, notification.getPlaceId().toString())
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

   private static TwilioCallException failure(RuntimeException e, SingleAttemptHttpClient attempt, Instant sentAt, Instant failedAt) {
      TwilioCallOutcome outcome = TwilioCallOutcome.of(e, attempt.wasConnected(), attempt.getStatus());
      Integer status = attempt.getStatus();
      if(status == null) {
         return new TwilioCallException(outcome, String.valueOf(e), e, sentAt, failedAt);
      }
      if(!attempt.wasConnected()) {
         return new TwilioCallException(outcome, format("the proxy refused the tunnel to Twilio with HTTP %d", status), null, sentAt, failedAt);
      }
      if(TwilioRestClient.SUCCESS.test(status)) {
         return new TwilioCallException(outcome, format("Twilio answered HTTP %d, but the answer could not be read", status), e, sentAt, failedAt);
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
      return new TwilioCallException(outcome, message, null, sentAt, failedAt);
   }
}
