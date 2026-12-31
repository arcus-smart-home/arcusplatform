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
package com.iris.messages;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.Test;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.iris.messages.address.Address;
import com.iris.messages.capability.AlarmIncidentCapability;
import com.iris.messages.capability.AlarmSubsystemCapability;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.CareSubsystemCapability;
import com.iris.messages.capability.DeviceCapability;
import com.iris.messages.capability.HubAdvancedCapability;
import com.iris.messages.capability.HubWiFiCapability;
import com.iris.messages.capability.HubZigbeeCapability;
import com.iris.messages.capability.HubZwaveCapability;
import com.iris.messages.capability.MobileDeviceCapability;
import com.iris.messages.capability.NotificationCapability;
import com.iris.messages.capability.PairingSubsystemCapability;
import com.iris.messages.capability.PersonCapability;
import com.iris.messages.capability.PlaceCapability;
import com.iris.messages.capability.RuleCapability;
import com.iris.messages.capability.SubsystemCapability;
import com.iris.messages.capability.WiFiCapability;
import com.iris.messages.errors.Errors;
import com.iris.messages.service.ApiKeyService;
import com.iris.messages.service.DeviceService;
import com.iris.messages.service.PersonService;

/**
 * Builds each secret message through its generated class, so that renaming one
 * in the capability XML fails here instead of quietly starting to log it.
 */
public class MessageBodySecretsTest {
   private static final String PIN = "12345";
   private static final String DSK = "00000-11111-22222-33333-44444-55555-11111-22222";
   // contains 11111 for assertClean
   private static final String API_KEY = "arcus_sk_11111111222222223333333344444444";

   // secrets in messages that aren't hidden whole; each is distinct so a leak names its source
   private static final String RESET_TOKEN = "reset-tok-7f3a91";
   private static final String INVITE_CODE = "INV9QZ";
   private static final String SESSION_ID = "sess-4d0c8e2b";
   private static final String PIN_HASH = "pinhash-0b5e77";
   private static final String PASSWORD = "Hunter2-pw-8812";
   private static final String NEW_PASSWORD = "Swordfish-pw-3307";
   private static final String PUSH_TOKEN = "push-tok-c41d2a";
   private static final String WIFI_KEY = "wifi-key-9e61";
   private static final String LINK_KEY = "linkkey-55aa01";
   private static final String NETWORK_KEY = "nwkkey-77bb02";
   private static final String ANSWER_1 = "answer-one-31c7";
   private static final String ANSWER_2 = "answer-two-58d0";
   private static final String ANSWER_3 = "answer-three-a4e9";
   private static final String PERSON_ID = UUID.randomUUID().toString();
   private static final String PLACE_ID = UUID.randomUUID().toString();

   @Test
   public void testHubPinRequestIsRedacted() {
      assertRedacted(
            HubZwaveCapability.S2PinRequiredEvent
               .builder()
               .withRequestId("request")
               .withNode(12)
               .withDsk(DSK)
               .withTimeoutMs(200000L)
               .build()
      );
   }

   @Test
   public void testHubPinAnswerIsRedacted() {
      assertRedacted(
            HubZwaveCapability.SubmitS2PinRequest
               .builder()
               .withRequestId("request")
               .withNode(12)
               .withPin(PIN)
               .build()
      );
   }

   @Test
   public void testClientPinAnswerIsRedacted() {
      assertRedacted(
            PairingSubsystemCapability.SubmitS2PinRequest
               .builder()
               .withRequestId("request")
               .withPin(PIN)
               .build()
      );
   }

   @Test
   public void testDskResponseIsRedacted() {
      assertRedacted(
            PairingSubsystemCapability.GetS2PinRequestResponse
               .builder()
               .withRequestId("request")
               .withDsk(DSK)
               .withExpires(new Date())
               .build()
      );
   }

   @Test
   public void testNewApiKeyIsRedacted() {
      assertRedacted(
            ApiKeyService.CreateResponse
               .builder()
               .withId("key-id")
               .withKey(API_KEY)
               .build()
      );
   }

   @Test
   public void testRedactionOnlyCoversPrinting() {
      Map<String, Object> attributes = ImmutableMap.of(PairingSubsystemCapability.SubmitS2PinRequest.ATTR_PIN, PIN);
      MessageBody body = MessageBody.buildMessage(PairingSubsystemCapability.SubmitS2PinRequest.NAME, attributes);

      assertEquals(attributes, body.getAttributes());
      assertEquals(body, MessageBody.buildMessage(PairingSubsystemCapability.SubmitS2PinRequest.NAME, attributes));
   }

   @Test
   public void testOtherMessagesStillPrintTheirAttributes() {
      MessageBody body = HubZwaveCapability.CancelS2PinRequest.builder().withRequestId("request").withNode(12).build();
      assertTrue(body.toString(), body.toString().contains("request"));

      body = HubZwaveCapability.S2PinFinishedEvent
            .builder()
            .withRequestId("request")
            .withNode(12)
            .withResult(HubZwaveCapability.S2PinFinishedEvent.RESULT_GRANTED)
            .build();
      assertTrue(body.toString(), body.toString().contains("GRANTED"));
   }

   @Test
   public void testNotificationParamValuesAreRedacted() {
      MessageBody body = NotificationCapability.NotifyRequest
            .builder()
            .withPersonId(PERSON_ID)
            .withPlaceId(PLACE_ID)
            .withMsgKey("account.password.reset")
            .withMsgParams(ImmutableMap.of("token", RESET_TOKEN, "deviceName", "Front Door Lock"))
            .withPriority(NotificationCapability.NotifyRequest.PRIORITY_LOW)
            .build();

      // every parameter value is hidden, whatever its name; the rest of the request stays readable
      assertHidden(body, RESET_TOKEN, "Front Door Lock");
      assertShown(body, "account.password.reset", PERSON_ID, PLACE_ID, "priority=" + NotificationCapability.NotifyRequest.PRIORITY_LOW, "token=<redacted>", "deviceName=<redacted>");
   }

   @Test
   public void testEmailParamValuesAreRedacted() {
      MessageBody body = NotificationCapability.EmailRequest
            .builder()
            .withRecipient(ImmutableMap.<String, Object>of("email", "invitee@example.com"))
            .withPlaceId(PLACE_ID)
            .withMsgKey("account.person.invited")
            .withMsgParams(ImmutableMap.of("code", INVITE_CODE))
            .build();

      assertHidden(body, INVITE_CODE);
      assertShown(body, "account.person.invited", PLACE_ID, "code=<redacted>");
   }

   @Test
   public void testNewSessionIdIsRedacted() {
      MessageBody body = PersonCapability.PasswordChangedEvent.builder().withSession(SESSION_ID).build();
      assertHidden(body, SESSION_ID);
      assertShown(body, PersonCapability.PasswordChangedEvent.NAME, "<redacted>");

      body = MessageBody.buildMessage("sess:SessionExpired", ImmutableMap.<String, Object>of("sessionId", SESSION_ID));
      assertHidden(body, SESSION_ID);
   }

   @Test
   public void testHubPinHashesAreRedacted() {
      MessageBody body = DeviceService.SyncDevicesResponse
            .builder()
            .withPins(ImmutableMap.of(PERSON_ID, PIN_HASH))
            .withDevices("devices-blob")
            .withDrivers("drivers-blob")
            .build();

      assertHidden(body, PIN_HASH, PERSON_ID);
      assertShown(body, "pins=<redacted>", "devices-blob", "drivers-blob");
   }

   @Test
   public void testPasswordsAndResetTokensAreRedacted() {
      MessageBody change = PersonService.ChangePasswordRequest
            .builder()
            .withEmailAddress("owner@example.com")
            .withCurrentPassword(PASSWORD)
            .withNewPassword(NEW_PASSWORD)
            .build();
      assertHidden(change, PASSWORD, NEW_PASSWORD);
      assertShown(change, "owner@example.com");

      MessageBody reset = PersonService.ResetPasswordRequest
            .builder()
            .withEmail("owner@example.com")
            .withToken(RESET_TOKEN)
            .withPassword(NEW_PASSWORD)
            .build();
      assertHidden(reset, RESET_TOKEN, NEW_PASSWORD);
      assertShown(reset, "owner@example.com");

      MessageBody verify = PersonCapability.VerifyEmailRequest.builder().withToken(RESET_TOKEN).build();
      assertHidden(verify, RESET_TOKEN);
   }

   @Test
   public void testInvitationCodesAreRedacted() {
      MessageBody accept = PersonCapability.AcceptInvitationRequest
            .builder()
            .withCode(INVITE_CODE)
            .withInviteeEmail("guest@example.com")
            .build();
      assertHidden(accept, INVITE_CODE);
      assertShown(accept, "guest@example.com");

      // nested in a list of invitations
      MessageBody pending = PlaceCapability.PendingInvitationsResponse
            .builder()
            .withInvitations(ImmutableList.<Map<String, Object>>of(
                  ImmutableMap.<String, Object>of("code", INVITE_CODE, "inviteeFirstName", "Pat", "placeId", PLACE_ID)))
            .build();
      assertHidden(pending, INVITE_CODE);
      assertShown(pending, "Pat", PLACE_ID);
   }

   @Test
   public void testSecurityAnswersAreRedacted() {
      MessageBody set = PersonCapability.SetSecurityAnswersRequest
            .builder()
            .withSecurityQuestion1("question.pet")
            .withSecurityAnswer1(ANSWER_1)
            .withSecurityQuestion2("question.street")
            .withSecurityAnswer2(ANSWER_2)
            .withSecurityQuestion3("question.school")
            .withSecurityAnswer3(ANSWER_3)
            .build();
      assertHidden(set, ANSWER_1, ANSWER_2, ANSWER_3);
      assertShown(set, "question.pet", "question.street", "question.school");

      MessageBody get = PersonCapability.GetSecurityAnswersResponse
            .builder()
            .withSecurityAnswers(ImmutableMap.of("question.pet", ANSWER_1))
            .build();
      assertHidden(get, ANSWER_1, "question.pet");
      assertShown(get, "securityAnswers=<redacted>");

      // the count isn't an answer
      MessageBody count = MessageBody.buildMessage(Capability.EVENT_VALUE_CHANGE, ImmutableMap.<String, Object>of(
            PersonCapability.ATTR_SECURITYANSWERCOUNT, 3));
      assertShown(count, PersonCapability.ATTR_SECURITYANSWERCOUNT + "=3");
   }

   @Test
   public void testPushTokenAttributeIsRedacted() {
      MessageBody body = MessageBody.buildMessage(Capability.EVENT_VALUE_CHANGE, ImmutableMap.<String, Object>of(
            MobileDeviceCapability.ATTR_NOTIFICATIONTOKEN, PUSH_TOKEN,
            MobileDeviceCapability.ATTR_NAME, "Kitchen Tablet"));
      assertHidden(body, PUSH_TOKEN);
      assertShown(body, MobileDeviceCapability.ATTR_NOTIFICATIONTOKEN + "=<redacted>", "Kitchen Tablet");
   }

   @Test
   public void testRadioKeysAreRedacted() {
      assertHidden(WiFiCapability.ConnectRequest.builder().withSsid("home-net").withSecurity("WPA2").withKey(WIFI_KEY).build(), WIFI_KEY);
      assertHidden(HubZigbeeCapability.PairingLinkKeyRequest.builder().withEuid("00:11").withLinkkey(LINK_KEY).withTimeout(30L).build(), LINK_KEY);
      assertHidden(HubZigbeeCapability.FormNetworkRequest.builder().withPanId(4660).withNwkkey(NETWORK_KEY).build(), NETWORK_KEY);
   }

   @Test
   public void testHistoryEntryKeysPrint() {
      List<Map<String, Object>> entries = ImmutableList.<Map<String, Object>>of(ImmutableMap.<String, Object>of(
            "key", "device.contact.opened", "subjectName", "Front Door", "shortMessage", "Opened"));
      for(MessageBody body : ImmutableList.of(
            DeviceCapability.ListHistoryEntriesResponse.builder().withResults(entries).withNextToken("page-2").build(),
            AlarmIncidentCapability.ListHistoryEntriesResponse.builder().withResults(entries).build(),
            AlarmIncidentCapability.HistoryAddedEvent.builder().withEvents(entries).build(),
            PersonCapability.ListHistoryEntriesResponse.builder().withResults(entries).build(),
            PlaceCapability.ListHistoryEntriesResponse.builder().withResults(entries).build(),
            PlaceCapability.ListDashboardEntriesResponse.builder().withResults(entries).build(),
            RuleCapability.ListHistoryEntriesResponse.builder().withResults(entries).build(),
            SubsystemCapability.ListHistoryEntriesResponse.builder().withResults(entries).build(),
            CareSubsystemCapability.ListDetailedActivityResponse.builder().withResults(entries).build())) {
         assertShown(body, "key=device.contact.opened", "Front Door");
      }
   }

   @Test
   public void testIncidentTrackerKeysPrint() {
      List<Map<String, Object>> tracker = ImmutableList.<Map<String, Object>>of(ImmutableMap.<String, Object>of(
            "key", "security.alert", "state", "ALERT", "message", "Alarm"));
      Map<String, Object> incident = ImmutableMap.<String, Object>of(AlarmIncidentCapability.ATTR_TRACKER, tracker);

      assertShown(MessageBody.buildMessage(Capability.EVENT_VALUE_CHANGE, incident), "key=security.alert");
      assertShown(AlarmSubsystemCapability.ListIncidentsResponse.builder().withIncidents(ImmutableList.of(incident)).build(), "key=security.alert");
   }

   @Test
   public void testApiKeyListPrints() {
      MessageBody body = ApiKeyService.ListKeysResponse
            .builder()
            .withKeys(ImmutableList.<Map<String, String>>of(ImmutableMap.of("id", "key-id", "label", "Home Assistant", "keyPrefix", "arcus_sk_1a2b3c4d")))
            .build();
      assertShown(body, "key-id", "Home Assistant", "arcus_sk_1a2b3c4d");
   }

   @Test
   public void testWifiKeysAreStillRedacted() {
      assertHidden(HubWiFiCapability.WiFiConnectRequest.builder().withSsid("home-net").withSecurity("WPA2").withKey(WIFI_KEY).build(), WIFI_KEY);
      assertHidden(WiFiCapability.ConnectRequest.builder().withSsid("home-net").withSecurity("WPA2").withKey(WIFI_KEY).build(), WIFI_KEY);
   }

   @Test
   public void testNonSecretFieldsStillPrint() {
      // status codes, not invitation codes
      assertShown(PairingSubsystemCapability.PairingFailedEvent.builder().withCode("DEVICE_FAILED").withDescription("no answer").build(), "DEVICE_FAILED");
      assertShown(HubAdvancedCapability.AttentionEvent.builder().withCode("ZWAVE_DOWN").withMsg("radio").build(), "ZWAVE_DOWN");
      assertShown(Errors.fromCode("request.invalid", "bad request"), "request.invalid");

      // names that end in a secret word but aren't secrets, and booleans
      MessageBody person = MessageBody.buildMessage(Capability.EVENT_VALUE_CHANGE, ImmutableMap.<String, Object>of(
            PersonCapability.ATTR_HASPIN, true,
            PersonCapability.ATTR_PLACESWITHPIN, ImmutableList.of(PLACE_ID),
            "msgKey", "device.state.open"));
      assertShown(person, "person:hasPin=true", PLACE_ID, "device.state.open");

      // a message without secrets prints exactly as before
      Map<String, Object> attributes = ImmutableMap.<String, Object>of("ssid", "home-net", "level", 3);
      assertEquals("MessageBody [messageType=wifi:Scan, attributes=" + attributes + "]",
            MessageBody.buildMessage("wifi:Scan", attributes).toString());
   }

   @Test
   public void testSecretsStayOnTheWire() {
      Map<String, String> params = ImmutableMap.of("token", RESET_TOKEN);
      MessageBody body = NotificationCapability.NotifyRequest.builder().withMsgKey("account.password.reset").withMsgParams(params).build();

      assertEquals(params, NotificationCapability.NotifyRequest.getMsgParams(body));
      assertTrue(com.iris.io.json.JSON.toJson(body).contains(RESET_TOKEN));
   }

   private void assertRedacted(MessageBody body) {
      assertClean(body.toString());

      Address source = Address.platformService("test");
      assertClean(PlatformMessage.buildMessage(body, source, source).create().toString());
      assertClean(ClientMessage.builder().withPayload(body).withSource("test").create().toString());
   }

   /** None of the secrets appears however the message is printed. */
   private void assertHidden(MessageBody body, String... secrets) {
      for(String printed : printed(body)) {
         for(String secret : secrets) {
            assertFalse(printed, printed.contains(secret));
         }
      }
   }

   /** Each of the values appears however the message is printed. */
   private void assertShown(MessageBody body, String... values) {
      for(String printed : printed(body)) {
         for(String value : values) {
            assertTrue(printed, printed.contains(value));
         }
      }
   }

   private static String[] printed(MessageBody body) {
      Address source = Address.platformService("test");
      return new String[] {
            body.toString(),
            PlatformMessage.buildMessage(body, source, source).create().toString(),
            ClientMessage.builder().withPayload(body).withSource("test").create().toString()
      };
   }

   private void assertClean(String printed) {
      assertTrue(printed, printed.contains("<redacted>"));
      assertFalse(printed, printed.contains(PIN));
      assertFalse(printed, printed.contains("11111"));
   }
}
