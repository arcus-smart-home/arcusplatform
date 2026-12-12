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

import static com.iris.notification.provider.twilio.TwilioCallOutcome.AMBIGUOUS;
import static com.iris.notification.provider.twilio.TwilioCallOutcome.MISCONFIGURED;
import static com.iris.notification.provider.twilio.TwilioCallOutcome.NOT_PLACED;
import static com.iris.notification.provider.twilio.TwilioCallOutcome.NUMBER_REJECTED;
import static com.iris.notification.provider.twilio.TwilioCallOutcome.NUMBER_UNREACHABLE;
import static com.iris.notification.provider.twilio.TwilioCallOutcome.REJECTED;
import static org.junit.Assert.assertEquals;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;

import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.client5.http.HttpHostConnectException;
import org.apache.hc.core5.http.ConnectionRequestTimeoutException;
import org.apache.hc.core5.http.NoHttpResponseException;
import org.junit.Test;

import com.fasterxml.jackson.core.JsonParseException;
import com.twilio.exception.ApiConnectionException;
import com.twilio.exception.ApiException;

public class TwilioCallOutcomeTest {

   // what CallCreator throws for an error answer
   private static TwilioCallOutcome answer(int status, Integer code) {
      return TwilioCallOutcome.of(new ApiException("HTTP " + status, code, null, status, status, null, null, null), true, status);
   }

   // what NetworkHttpClient throws for an IOException, when no answer arrived, once the connection was made
   private static TwilioCallOutcome afterConnecting(IOException cause) {
      return TwilioCallOutcome.of(new ApiException(cause.getMessage(), cause), true, null);
   }

   // and before it was: leasing, connecting, the proxy's CONNECT or the TLS handshake failed
   private static TwilioCallOutcome beforeConnecting(IOException cause) {
      return TwilioCallOutcome.of(new ApiException(cause.getMessage(), cause), false, null);
   }

   @Test
   public void aRefusedRequestWasNotPlaced() {
      assertEquals(NOT_PLACED, answer(400, 21999)); // not known to be permanent
      assertEquals(NOT_PLACED, answer(400, null));
      assertEquals(NOT_PLACED, answer(429, 20429));
      assertEquals(NOT_PLACED, answer(503, 20503));
      assertEquals(NOT_PLACED, answer(503, null));
   }

   @Test
   public void aBadNumberIsRejected() {
      assertEquals(NUMBER_REJECTED, answer(400, 21211));
      assertEquals(NUMBER_REJECTED, answer(400, 13224));
      assertEquals(NUMBER_REJECTED, answer(400, 21217));
   }

   // a number Twilio cannot reach or may not call for now can clear, and these were retried before; an alarm call still is
   @Test
   public void anUnreachableOrNotAllowedNumberIsNotFinal() {
      assertEquals(NUMBER_UNREACHABLE, answer(400, 21214));
      assertEquals(NUMBER_UNREACHABLE, answer(400, 21216));
      // the account's permission to call the country, not this number
      assertEquals(REJECTED, answer(400, 13227));
   }

   // the account, not the number, is what is wrong; during a Twilio incident these can clear on their own
   @Test
   public void anAccountProblemIsRejected() {
      assertEquals(REJECTED, answer(401, 20003));
      assertEquals(REJECTED, answer(400, 21215));
      assertEquals(REJECTED, answer(403, 20005));
      assertEquals(REJECTED, answer(401, 10001));
      assertEquals(REJECTED, answer(404, 20404));
      assertEquals(REJECTED, answer(400, 21210));
   }

   // a setting sent unchanged with every call: no retry can succeed
   @Test
   public void aBadSettingIsMisconfigured() {
      assertEquals(MISCONFIGURED, answer(400, 21205));
      assertEquals(MISCONFIGURED, answer(400, 21212));
      assertEquals(MISCONFIGURED, answer(400, 21213));
      assertEquals(MISCONFIGURED, answer(400, 21218));
   }

   // an error page in front of Twilio has no code, but the status alone says the credentials or account are wrong
   @Test
   public void unauthorizedForbiddenAndNotFoundAreRejected() {
      assertEquals(REJECTED, answer(401, null));
      assertEquals(REJECTED, answer(403, null));
      assertEquals(REJECTED, answer(404, null));
   }

   @Test
   public void aServerErrorMayHavePlacedTheCall() {
      assertEquals(AMBIGUOUS, answer(500, 20500));
      assertEquals(AMBIGUOUS, answer(502, null));
      assertEquals(AMBIGUOUS, answer(504, null));
   }

   @Test
   public void aConnectionThatWasNeverMadeWasNotPlaced() {
      assertEquals(NOT_PLACED, beforeConnecting(new ConnectException("Connection refused")));
      assertEquals(NOT_PLACED, beforeConnecting(new HttpHostConnectException("Connect to api.twilio.com failed")));
      assertEquals(NOT_PLACED, beforeConnecting(new ConnectTimeoutException("Connect timed out")));
      assertEquals(NOT_PLACED, beforeConnecting(new UnknownHostException("api.twilio.com")));
      assertEquals(NOT_PLACED, beforeConnecting(new SSLHandshakeException("handshake failed")));
      assertEquals(NOT_PLACED, beforeConnecting(new ConnectionRequestTimeoutException("pool timed out")));
   }

   // Through a proxy, a TLS handshake that times out in the tunnel, or a CONNECT answered too slowly, is a plain
   // read timeout. Only where it happened says that nothing was sent.
   @Test
   public void aTimeoutBeforeTheConnectionWasMadeWasNotPlaced() {
      assertEquals(NOT_PLACED, beforeConnecting(new SocketTimeoutException("Read timed out")));
      assertEquals(NOT_PLACED, beforeConnecting(new SSLException("Connection reset")));
      assertEquals(NOT_PLACED, beforeConnecting(new NoHttpResponseException("proxy failed to respond")));
   }

   @Test
   public void aFailureAfterConnectingIsAmbiguous() {
      assertEquals(AMBIGUOUS, afterConnecting(new SocketTimeoutException("Read timed out")));
      assertEquals(AMBIGUOUS, afterConnecting(new NoHttpResponseException("api.twilio.com failed to respond")));
      assertEquals(AMBIGUOUS, afterConnecting(new SocketException("Connection reset")));
      assertEquals(AMBIGUOUS, afterConnecting(new SSLException("closed")));
      assertEquals(AMBIGUOUS, TwilioCallOutcome.of(new ApiConnectionException("Call creation failed: Unable to connect to server"), true, null));
   }

   // Twilio created the call, whatever went wrong reading the answer
   @Test
   public void aFailureAfterASuccessIsAmbiguous() {
      assertEquals(AMBIGUOUS, TwilioCallOutcome.of(new ApiException("Unexpected character", new JsonParseException(null, "Unexpected character")), true, 201));
      assertEquals(AMBIGUOUS, TwilioCallOutcome.of(new NullPointerException(), true, 201));
   }

   // the SDK reads an error page as an unparseable Twilio error, with no code
   @Test
   public void anErrorPageIsClassifiedByItsStatus() {
      ApiException unparsed = new ApiException("Unexpected character", new JsonParseException(null, "Unexpected character"));
      assertEquals(NOT_PLACED, TwilioCallOutcome.of(unparsed, true, 503));
      assertEquals(AMBIGUOUS, TwilioCallOutcome.of(unparsed, true, 502));
   }

   @Test
   public void aRequestThatWasNeverSentWasNotPlaced() {
      assertEquals(NOT_PLACED, TwilioCallOutcome.of(new IllegalStateException("Connection pool shut down"), false, null));
      assertEquals(NOT_PLACED, TwilioCallOutcome.of(new NullPointerException(), false, null));
   }

   // a proxy that refuses to open the tunnel answers the CONNECT itself; nothing reached Twilio, whatever the status
   @Test
   public void aProxysRefusalWasNotPlaced() {
      ApiException unparsed = new ApiException("Unexpected character", new JsonParseException(null, "Unexpected character"));
      assertEquals(NOT_PLACED, TwilioCallOutcome.of(unparsed, false, 502));
      assertEquals(NOT_PLACED, TwilioCallOutcome.of(unparsed, false, 504));
      assertEquals(NOT_PLACED, TwilioCallOutcome.of(unparsed, false, 500));
      assertEquals(NOT_PLACED, TwilioCallOutcome.of(unparsed, false, 403));
   }
}
