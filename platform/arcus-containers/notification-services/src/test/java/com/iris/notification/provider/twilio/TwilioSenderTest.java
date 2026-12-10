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
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.InputStream;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.util.UUID;
import java.util.function.Supplier;

import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.message.BasicHeader;
import org.junit.Test;

import com.google.inject.Guice;
import com.google.inject.name.Names;
import com.iris.messages.model.Person;
import com.iris.notification.message.NotificationBuilder;
import com.iris.platform.notification.Notification;
import com.iris.platform.notification.NotificationMethod;
import com.iris.platform.notification.NotificationPriority;
import com.twilio.exception.ApiException;
import com.twilio.http.HttpClient;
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

   private static Supplier<Response> respond(int status, String body) {
      return () -> new Response(body, status, HEADERS);
   }

   private static Supplier<Response> twilioError(int status, int code) {
      return respond(status, String.format(
            "{\"code\": %d, \"message\": \"The 'To' number %s is not a valid phone number.\", \"more_info\": \"https://www.twilio.com/docs/errors/%d\", \"status\": %d}",
            code, NUMBER, code, status));
   }

   // what NetworkHttpClient throws for an IOException
   private static Supplier<Response> transportFails(Exception cause) {
      return () -> { throw new ApiException(cause.getMessage(), cause); };
   }

   private ScriptedTransport transport;

   private TwilioSender sender(Supplier<Response> answer) {
      return sender(answer, "https://callback.invalid");
   }

   private TwilioSender sender(Supplier<Response> answer, String callbackUrl) {
      transport = new ScriptedTransport(answer);
      TwilioSender sender = new TwilioSender("ACtest", "authtest", transport);
      Guice.createInjector(binder -> {
         binder.bindConstant().annotatedWith(Names.named("twilio.account.from")).to("+15555550100");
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
      assertEquals(TwilioCallOutcome.AMBIGUOUS, failure(transportFails(new SocketTimeoutException("Read timed out"))).getOutcome());
      assertEquals(1, transport.requests);
   }

   @Test
   public void aConnectFailureWasNotPlaced() {
      assertEquals(TwilioCallOutcome.NOT_PLACED, failure(transportFails(new ConnectException("Connection refused"))).getOutcome());
      assertEquals(TwilioCallOutcome.NOT_PLACED, failure(transportFails(new ConnectTimeoutException("Connect timed out"))).getOutcome());
   }

   @Test
   public void anUnreadableSuccessIsAmbiguous() {
      assertEquals(TwilioCallOutcome.AMBIGUOUS, failure(respond(201, "not json")).getOutcome());
   }

   // the SDK can throw anything once Twilio has answered; the call still exists
   @Test
   public void anyFailureAfterAnAcceptedAnswerIsAmbiguous() {
      Supplier<Response> accepted = () -> new Response("{}", 201, HEADERS) {
         @Override
         public InputStream getStream() {
            throw new IllegalStateException("stream already consumed");
         }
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

   // a phone password reset has a person but no place; building its request used to throw
   @Test
   public void aCallWithNoPlaceIsPlaced() throws Exception {
      Notification reset = new NotificationBuilder()
            .withMethod(NotificationMethod.IVR)
            .withPriority(NotificationPriority.HIGH)
            .withPersonId(UUID.randomUUID())
            .withPlaceId(null)
            .withMessageKey("person.passwordreset")
            .build();

      String sid = sender(respond(201, "{\"sid\": \"CA00000000000000000000000000000002\", \"status\": \"queued\"}")).sendIVR(reset, recipient());

      assertEquals("CA00000000000000000000000000000002", sid);
      assertEquals(1, transport.requests);
      String url = transport.lastRequest.getPostParams().get("Url").get(0);
      assertTrue(url, url.contains("&placeId=&"));
      assertTrue(url, url.contains("personId=" + reset.getPersonId()));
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
