/*
 * Copyright 2026 Arcus Project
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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.InputStream;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.message.BasicHeader;
import org.junit.Test;

import com.google.common.base.Ticker;
import com.google.inject.Guice;
import com.google.inject.name.Names;
import com.iris.messages.model.Person;
import com.iris.notification.message.NotificationBuilder;
import com.iris.platform.notification.Notification;
import com.iris.platform.notification.NotificationMethod;
import com.twilio.exception.ApiException;
import com.twilio.http.HttpClient;
import com.twilio.http.HttpMethod;
import com.twilio.http.Request;
import com.twilio.http.Response;

/**
 * Runs POST /Calls through the real SDK against a transport that answers from a script, and checks what
 * each answer is taken to mean and how many requests reach Twilio.
 */
public class TwilioSenderTest {
   private static final String NUMBER = "+15555550199";

   private static class ScriptedTransport extends HttpClient {
      private final Supplier<Response> answer;
      int requests = 0;
      Request lastRequest;

      ScriptedTransport(Supplier<Response> answer) {
         this.answer = answer;
      }

      @Override
      public Response makeRequest(Request request) {
         requests++;
         lastRequest = request;
         return answer.get();
      }
   }

   private static final Header[] HEADERS = { new BasicHeader("Content-Type", "application/json") };

   // an answer from Twilio, or from a load balancer in front of it, so the request was sent
   private static Supplier<Response> respond(int status, String body) {
      return () -> {
         SingleAttemptHttpClient.markConnected();
         return new Response(body, status, HEADERS);
      };
   }

   // a proxy refusing to open the tunnel: Apache HttpClient returns its answer to the CONNECT, and nothing was sent
   private static Supplier<Response> proxyRefuses(int status) {
      return () -> new Response("<html><body>Refused</body></html>", status, HEADERS);
   }

   private static Supplier<Response> twilioError(int status, int code) {
      return respond(status, String.format(
            "{\"code\": %d, \"message\": \"The 'To' number %s is not a valid phone number.\", \"more_info\": \"https://www.twilio.com/docs/errors/%d\", \"status\": %d}",
            code, NUMBER, code, status));
   }

   // what NetworkHttpClient throws for an IOException once Apache HttpClient has a connection to Twilio
   private static Supplier<Response> transportFailsAfterConnecting(Exception cause) {
      return () -> {
         SingleAttemptHttpClient.markConnected();
         throw new ApiException(cause.getMessage(), cause);
      };
   }

   // and before it has one
   private static Supplier<Response> transportFailsBeforeConnecting(Exception cause) {
      return () -> { throw new ApiException(cause.getMessage(), cause); };
   }

   // each request gets the next answer
   @SafeVarargs
   private static Supplier<Response> inTurn(Supplier<Response>... answers) {
      Iterator<Supplier<Response>> next = Arrays.asList(answers).iterator();
      return () -> next.next().get();
   }

   private static final class FakeTicker extends Ticker {
      private long nanos = 0;

      @Override
      public long read() {
         return nanos;
      }

      void advance(Duration duration) {
         nanos += duration.toNanos();
      }
   }

   private ScriptedTransport transport;
   private final FakeTicker ticker = new FakeTicker();
   private long verifyDelayMs = TwilioHttpConfig.DEFAULT_VERIFY_DELAY_MS;

   private TwilioSender sender(Supplier<Response> answer) {
      return sender(answer, "https://callback.invalid");
   }

   private TwilioSender sender(Supplier<Response> answer, String callbackUrl) {
      return sender(answer, callbackUrl, "+15555550100");
   }

   private TwilioSender sender(Supplier<Response> answer, String callbackUrl, String from) {
      transport = new ScriptedTransport(answer);
      TwilioSender sender = new TwilioSender("ACtest", "authtest", transport, TwilioSender.knownCallRetention(verifyDelayMs), ticker);
      Guice.createInjector(binder -> {
         binder.bindConstant().annotatedWith(Names.named("twilio.account.from")).to(from);
         binder.bindConstant().annotatedWith(Names.named("twilio.callback.serverurl")).to(callbackUrl);
      }).injectMembers(sender);
      return sender;
   }

   private static Notification notification() {
      return new NotificationBuilder()
            .withMethod(NotificationMethod.IVR)
            .withPersonId(UUID.randomUUID())
            .withPlaceId(UUID.randomUUID())
            .withMessageKey("alarm.security.triggered")
            .build();
   }

   private static Person recipient() {
      Person person = new Person();
      person.setMobileNumber(NUMBER);
      return person;
   }

   private TwilioCallException failure(Supplier<Response> answer) {
      return failure(sender(answer));
   }

   private TwilioCallException failure(TwilioSender sender) {
      try {
         String sid = sender.sendIVR(notification(), recipient());
         fail("expected a TwilioCallException, got call " + sid);
         return null;
      }
      catch(TwilioCallException e) {
         return e;
      }
   }

   @Test
   public void anAcceptedCallReturnsItsSid() throws Exception {
      String sid = sender(respond(201, "{\"sid\": \"CA00000000000000000000000000000001\", \"status\": \"queued\"}"))
            .sendIVR(notification(), recipient());

      assertEquals("CA00000000000000000000000000000001", sid);
      assertEquals(1, transport.requests);
   }

   // the SDK would otherwise send it three times, each one a new call if Twilio had created the first
   @Test
   public void aServerErrorIsSentOnceAndIsAmbiguous() {
      assertEquals(TwilioCallOutcome.AMBIGUOUS, failure(twilioError(500, 20500)).getOutcome());
      assertEquals(1, transport.requests);
   }

   @Test
   public void aGatewayErrorPageIsAmbiguous() {
      assertEquals(TwilioCallOutcome.AMBIGUOUS, failure(respond(502, "<html><body>Bad Gateway</body></html>")).getOutcome());
      assertEquals(1, transport.requests);
      assertEquals(TwilioCallOutcome.AMBIGUOUS, failure(respond(504, "<html><body>Gateway Timeout</body></html>")).getOutcome());
   }

   @Test
   public void unavailableIsSentOnceAndWasNotPlaced() {
      assertEquals(TwilioCallOutcome.NOT_PLACED, failure(twilioError(503, 20503)).getOutcome());
      assertEquals(1, transport.requests);
      // a load balancer's error page in front of Twilio has no Twilio body, but the status still counts
      assertEquals(TwilioCallOutcome.NOT_PLACED, failure(respond(503, "<html><body>Service Unavailable</body></html>")).getOutcome());
   }

   @Test
   public void aProxysRefusalWasNotPlaced() {
      for(int status : new int[] { 500, 502, 504, 403 }) {
         TwilioCallException e = failure(proxyRefuses(status));
         assertEquals("HTTP " + status, TwilioCallOutcome.NOT_PLACED, e.getOutcome());
         assertEquals("the proxy refused the tunnel to Twilio with HTTP " + status, e.getMessage());
         assertEquals(1, transport.requests);
      }
   }

   @Test
   public void rateLimitedWasNotPlaced() {
      assertEquals(TwilioCallOutcome.NOT_PLACED, failure(twilioError(429, 20429)).getOutcome());
   }

   @Test
   public void anUnknownRefusalWasNotPlaced() {
      assertEquals(TwilioCallOutcome.NOT_PLACED, failure(twilioError(400, 21999)).getOutcome());
   }

   @Test
   public void anInvalidNumberIsRejectedWithoutQuotingIt() {
      TwilioCallException e = failure(twilioError(400, 21211));
      assertEquals(TwilioCallOutcome.NUMBER_REJECTED, e.getOutcome());
      assertEquals("Twilio answered HTTP 400, error 21211 (https://www.twilio.com/docs/errors/21211)", e.getMessage());
      assertFalse(String.valueOf(e), String.valueOf(e).contains(NUMBER));
   }

   @Test
   public void aReadTimeoutIsAmbiguous() {
      Instant before = Instant.now();
      TwilioCallException e = failure(transportFailsAfterConnecting(new SocketTimeoutException("Read timed out")));
      assertEquals(TwilioCallOutcome.AMBIGUOUS, e.getOutcome());
      assertEquals(1, transport.requests);
      // the call log is searched from here
      assertNotNull(e.getSentAt());
      assertFalse(e.getSentAt().isBefore(before));
      // to just after here
      assertNotNull(e.getFailedAt());
      assertFalse(e.getFailedAt().isBefore(e.getSentAt()));
      assertFalse(e.getFailedAt().isAfter(Instant.now()));
   }

   @Test
   public void aConnectFailureWasNotPlaced() {
      assertEquals(TwilioCallOutcome.NOT_PLACED, failure(transportFailsBeforeConnecting(new ConnectException("Connection refused"))).getOutcome());
      assertEquals(TwilioCallOutcome.NOT_PLACED, failure(transportFailsBeforeConnecting(new ConnectTimeoutException("Connect timed out"))).getOutcome());
   }

   // through the proxy, a TLS handshake that times out in the tunnel looks just like a read timeout
   @Test
   public void aTimeoutBeforeConnectingWasNotPlaced() {
      assertEquals(TwilioCallOutcome.NOT_PLACED, failure(transportFailsBeforeConnecting(new SocketTimeoutException("Read timed out"))).getOutcome());
   }

   private static final Instant SENT_AT = Instant.parse("2026-12-11T10:00:00.400Z");
   private static final Instant FAILED_AT = Instant.parse("2026-12-11T10:00:01.300Z");

   private static Supplier<Response> calls(String... dateCreated) {
      StringBuilder calls = new StringBuilder();
      for(int i = 0; i < dateCreated.length; i++) {
         calls.append(i == 0 ? "" : ", ").append(String.format(
               "{\"sid\": \"CA0000000000000000000000000000000%d\", \"to\": \"%s\", \"from\": \"+15555550100\", \"status\": \"ringing\", \"date_created\": \"%s\"}",
               i, NUMBER, dateCreated[i]));
      }
      return respond(200, "{\"calls\": [" + calls + "], \"first_page_uri\": \"/2010-04-01/Accounts/ACtest/Calls.json?PageSize=20&Page=0\", \"next_page_uri\": null, \"previous_page_uri\": null, \"page\": 0, \"page_size\": 20, \"start\": 0, \"end\": 0, \"uri\": \"/2010-04-01/Accounts/ACtest/Calls.json?PageSize=20&Page=0\"}");
   }

   @Test
   public void theCallLogIsSearchedByNumbersAndStartTime() {
      TwilioSender sender = sender(calls());

      assertNull(sender.findCall(recipient(), SENT_AT, FAILED_AT));

      assertEquals(1, transport.requests);
      Request request = transport.lastRequest;
      assertEquals(HttpMethod.GET, request.getMethod());
      assertTrue(request.getUrl(), request.getUrl().endsWith("/Accounts/ACtest/Calls.json"));
      assertEquals(List.of(NUMBER), request.getQueryParams().get("To"));
      assertEquals(List.of("+15555550100"), request.getQueryParams().get("From"));
      // Twilio gives times to the second, so the search starts at the second the request was sent in
      assertEquals(List.of("2026-12-11T10:00:00"), request.getQueryParams().get("StartTime>"));
   }

   @Test
   public void aCallCreatedSinceTheRequestIsFound() {
      assertEquals("CA00000000000000000000000000000000", sender(calls("Fri, 11 Dec 2026 10:00:01 +0000")).findCall(recipient(), SENT_AT, FAILED_AT));
      // created in the same second, which Twilio truncates
      assertEquals("CA00000000000000000000000000000000", sender(calls("Fri, 11 Dec 2026 10:00:00 +0000")).findCall(recipient(), SENT_AT, FAILED_AT));
   }

   @Test
   public void anOlderCallIsNotTakenForThisOne() {
      assertNull(sender(calls("Fri, 11 Dec 2026 09:59:59 +0000")).findCall(recipient(), SENT_AT, FAILED_AT));
      assertEquals("CA00000000000000000000000000000001",
            sender(calls("Fri, 11 Dec 2026 09:59:30 +0000", "Fri, 11 Dec 2026 10:00:02 +0000")).findCall(recipient(), SENT_AT, FAILED_AT));
   }

   // two seconds after the failure, to the second: 10:00:03.300
   @Test
   public void aCallCreatedJustAfterTheFailureIsFound() {
      assertEquals("CA00000000000000000000000000000000", sender(calls("Fri, 11 Dec 2026 10:00:03 +0000")).findCall(recipient(), SENT_AT, FAILED_AT));
   }

   // such as another alarm at the same place calling the same person moments later
   @Test
   public void aLaterCallIsNotTakenForThisOne() {
      assertNull(sender(calls("Fri, 11 Dec 2026 10:00:04 +0000")).findCall(recipient(), SENT_AT, FAILED_AT));
      assertEquals("CA00000000000000000000000000000001",
            sender(calls("Fri, 11 Dec 2026 10:00:09 +0000", "Fri, 11 Dec 2026 10:00:01 +0000")).findCall(recipient(), SENT_AT, FAILED_AT));
   }

   // Arcus keeps numbers as (555) 555-0100; Twilio lists the call under +15555550100
   @Test
   public void theCallLogIsSearchedByTheNumbersTwilioListsCallsUnder() {
      TwilioSender sender = sender(calls(), "https://callback.invalid", "(555) 555-0100");
      Person person = new Person();
      person.setMobileNumber("(555) 555-0199");

      assertNull(sender.findCall(person, SENT_AT, FAILED_AT));

      assertEquals(List.of(NUMBER), transport.lastRequest.getQueryParams().get("To"));
      assertEquals(List.of("+15555550100"), transport.lastRequest.getQueryParams().get("From"));
   }

   @Test
   public void numbersAreListedInE164Form() {
      assertEquals("+15555550199", TwilioSender.listedForm("(555) 555-0199"));
      assertEquals("+15555550199", TwilioSender.listedForm("555-555-0199"));
      assertEquals("+15555550199", TwilioSender.listedForm("15555550199"));
      assertEquals("+15555550199", TwilioSender.listedForm("+15555550199"));
      assertEquals("+15555550199", TwilioSender.listedForm("+1(555) 555-0199"));
      // not a North American number, so left as it is
      assertEquals("+442079460958", TwilioSender.listedForm("+442079460958"));
      assertEquals("+3912345678", TwilioSender.listedForm("+3912345678"));
      assertEquals("12345", TwilioSender.listedForm("12345"));
      assertNull(TwilioSender.listedForm(null));
   }

   private static Supplier<Response> created(String sid) {
      return respond(201, "{\"sid\": \"" + sid + "\", \"status\": \"queued\"}");
   }

   // such as a second alarm at the same place calling the same person while the first call's answer was lost
   @Test
   public void aCallThisServiceCreatedIsNotTakenForAnUnclearOne() throws Exception {
      TwilioSender sender = sender(inTurn(
            created("CA00000000000000000000000000000000"),
            calls("Fri, 11 Dec 2026 10:00:01 +0000"),
            calls("Fri, 11 Dec 2026 10:00:01 +0000", "Fri, 11 Dec 2026 10:00:02 +0000")));

      assertEquals("CA00000000000000000000000000000000", sender.sendIVR(notification(), recipient()));

      assertNull(sender.findCall(recipient(), SENT_AT, FAILED_AT));
      assertEquals("the other call in the window", "CA00000000000000000000000000000001", sender.findCall(recipient(), SENT_AT, FAILED_AT));
   }

   // two unclear calls to the same person, only one of which Twilio created, must not both take it
   @Test
   public void aCallIsTakenForOnlyOneUnclearCall() {
      TwilioSender sender = sender(calls("Fri, 11 Dec 2026 10:00:01 +0000"));

      assertEquals("CA00000000000000000000000000000000", sender.findCall(recipient(), SENT_AT, FAILED_AT));
      assertNull(sender.findCall(recipient(), SENT_AT, FAILED_AT));
   }

   @Test
   public void knownCallsAreForgottenAfterAFewMinutes() throws Exception {
      TwilioSender sender = sender(inTurn(
            created("CA00000000000000000000000000000000"),
            calls("Fri, 11 Dec 2026 10:00:01 +0000"),
            calls("Fri, 11 Dec 2026 10:00:01 +0000")));
      sender.sendIVR(notification(), recipient());

      ticker.advance(TwilioSender.knownCallRetention(verifyDelayMs).minusSeconds(1));
      assertNull(sender.findCall(recipient(), SENT_AT, FAILED_AT));
      ticker.advance(Duration.ofSeconds(2));
      assertEquals("CA00000000000000000000000000000000", sender.findCall(recipient(), SENT_AT, FAILED_AT));
   }

   // the check runs twilio.verifyDelayMs after the unclear call, so a long wait must not outlast the SIDs it skips
   @Test
   public void knownCallsAreKeptForTheWaitBeforeTheCheckAndAFewMinutesMore() throws Exception {
      assertEquals(Duration.ofMinutes(5).plusSeconds(15), TwilioSender.knownCallRetention(TwilioHttpConfig.DEFAULT_VERIFY_DELAY_MS));

      verifyDelayMs = Duration.ofMinutes(20).toMillis();
      TwilioSender sender = sender(inTurn(
            created("CA00000000000000000000000000000000"),
            calls("Fri, 11 Dec 2026 10:00:01 +0000"),
            calls("Fri, 11 Dec 2026 10:00:01 +0000")));
      sender.sendIVR(notification(), recipient());

      ticker.advance(Duration.ofMinutes(24));
      assertNull("still known when a late check runs", sender.findCall(recipient(), SENT_AT, FAILED_AT));
      ticker.advance(Duration.ofMinutes(2));
      assertEquals("CA00000000000000000000000000000000", sender.findCall(recipient(), SENT_AT, FAILED_AT));
   }

   @Test
   public void aFailedSearchThrows() {
      TwilioSender sender = sender(twilioError(500, 20500));
      try {
         sender.findCall(recipient(), SENT_AT, FAILED_AT);
         fail("expected the search to fail");
      }
      catch(ApiException expected) {
      }
      assertEquals("tried once", 1, transport.requests);
   }

   @Test
   public void anUnreadableSuccessIsAmbiguous() {
      assertEquals(TwilioCallOutcome.AMBIGUOUS, failure(respond(201, "not json")).getOutcome());
   }

   // the SDK can throw anything once Twilio has answered; the call still exists
   @Test
   public void anyFailureAfterAnAcceptedAnswerIsAmbiguous() {
      Supplier<Response> accepted = () -> {
         SingleAttemptHttpClient.markConnected();
         return new Response("{}", 201, HEADERS) {
            @Override
            public InputStream getStream() {
               throw new IllegalStateException("stream already consumed");
            }
         };
      };
      assertEquals(TwilioCallOutcome.AMBIGUOUS, failure(accepted).getOutcome());
      assertEquals(1, transport.requests);
   }

   // a bad callback URL will be just as bad next time
   @Test
   public void aRequestThatCannotBeBuiltIsNeverSent() {
      TwilioCallException e = failure(sender(respond(201, "{\"sid\": \"CA1\"}"), "https://callback.invalid/not a url"));
      assertEquals(TwilioCallOutcome.MISCONFIGURED, e.getOutcome());
      assertEquals(0, transport.requests);
   }

   @Test
   public void badCredentialsAreRejected() {
      assertEquals(TwilioCallOutcome.REJECTED, failure(twilioError(401, 20003)).getOutcome());
      assertEquals(1, transport.requests);
   }

   @Test
   public void missingGeoPermissionsAreRejected() {
      assertEquals(TwilioCallOutcome.REJECTED, failure(twilioError(400, 21215)).getOutcome());
   }
}
