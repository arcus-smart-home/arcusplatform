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
package com.iris.platform.services.apikey.handlers;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.easymock.Capture;
import org.easymock.CaptureType;
import org.easymock.EasyMock;
import org.junit.Test;

import com.google.common.util.concurrent.Futures;
import com.google.inject.Inject;
import com.iris.core.dao.AccountDAO;
import com.iris.core.dao.ApiKeyDAO;
import com.iris.core.messaging.memory.InMemoryMessageModule;
import com.iris.core.messaging.memory.InMemoryPlatformMessageBus;
import com.iris.core.notification.Notifications;
import com.iris.core.platform.PlatformMessageBus;
import com.iris.io.json.JSON;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.NotificationCapability;
import com.iris.messages.capability.NotificationCapability.NotifyRequest;
import com.iris.messages.errors.ErrorEventException;
import com.iris.messages.errors.Errors;
import com.iris.messages.model.Account;
import com.iris.messages.model.Place;
import com.iris.messages.service.ApiKeyService;
import com.iris.security.apikey.ApiKey;
import com.iris.security.authz.AuthzUtil;
import com.iris.test.IrisMockTestCase;
import com.iris.test.Mocks;
import com.iris.test.Modules;

@Mocks({ApiKeyDAO.class, AccountDAO.class})
@Modules({InMemoryMessageModule.class})
public class TestCreateApiKeyHandler extends IrisMockTestCase {

   @Inject ApiKeyDAO apiKeyDao;
   @Inject AccountDAO accountDao;
   @Inject InMemoryPlatformMessageBus messageBus;

   private CreateApiKeyHandler handler;
   private Place place;
   private Account account;
   private UUID ownerId;

   @Override
   public void setUp() throws Exception {
      super.setUp();
      handler = new CreateApiKeyHandler(apiKeyDao, accountDao, messageBus);

      ownerId = UUID.randomUUID();

      account = new Account();
      account.setId(UUID.randomUUID());
      account.setOwner(ownerId);

      place = new Place();
      place.setId(UUID.randomUUID());
      place.setAccount(account.getId());
      place.setName("Test Place");
      place.setPopulation("general");
   }

   @Override
   public void tearDown() throws Exception {
      verify();
      super.tearDown();
   }

   @Test
   public void testCreateSuccess() {
      EasyMock.expect(accountDao.findById(account.getId())).andReturn(account);
      EasyMock.expect(apiKeyDao.findByPlace(place.getId())).andReturn(Collections.emptyList());
      Capture<ApiKey> savedKey = EasyMock.newCapture();
      apiKeyDao.save(EasyMock.capture(savedKey));
      EasyMock.expectLastCall();
      replay();

      Set<String> perms = new HashSet<>();
      perms.add("device:*");
      PlatformMessage msg = buildRequest(ownerId, "test-label", perms, null);

      MessageBody response = handler.handleRequest(place, msg);
      assertEquals("apikey:CreateResponse", response.getMessageType());
      assertNotNull(response.getAttributes().get("id"));
      assertNotNull(response.getAttributes().get("key"));
      String key = (String) response.getAttributes().get("key");
      assertTrue(key.startsWith("arcus_sk_"));
      // wherever the response is logged
      assertFalse(response.toString(), response.toString().contains(key));

      ApiKey captured = savedKey.getValue();
      assertEquals("test-label", captured.getLabel());
      assertEquals(place.getId(), captured.getPlaceId());
      assertTrue(captured.getPermissions().contains("device:*"));
      assertNull(captured.getExpiresAt());

      PlatformMessage event = messageBus.poll();
      assertNotNull(event);
      assertEquals(ApiKeyService.CreatedEvent.NAME, event.getMessageType());
      assertEquals(Address.fromString(place.getAddress()), event.getSource());
      assertEquals(Address.platformService(ownerId, "person"), event.getActor());
      assertEquals(place.getId().toString(), event.getPlaceId());
      assertEquals(response.getAttributes().get("id"), ApiKeyService.CreatedEvent.getKeyId(event.getValue()));
      assertEquals("test-label", ApiKeyService.CreatedEvent.getLabel(event.getValue()));
   }

   @Test
   public void testCreateEmailsTheOwner() {
      place.setTzId("America/Chicago");
      EasyMock.expect(accountDao.findById(account.getId())).andReturn(account);
      EasyMock.expect(apiKeyDao.findByPlace(place.getId())).andReturn(Collections.emptyList());
      Capture<ApiKey> savedKey = EasyMock.newCapture();
      apiKeyDao.save(EasyMock.capture(savedKey));
      EasyMock.expectLastCall();
      replay();

      MessageBody response = handler.handleRequest(place, buildRequest(ownerId, "Home Assistant", Collections.singleton("dev:r:*"), null));
      String rawKey = (String) response.getAttributes().get("key");

      assertEquals(ApiKeyService.CreatedEvent.NAME, messageBus.poll().getMessageType());
      PlatformMessage notice = messageBus.poll();
      assertNotNull("no email sent", notice);
      assertNull("more than one message after the email", messageBus.poll());

      assertEquals(Address.platformService(NotificationCapability.NAMESPACE), notice.getDestination());
      assertEquals("general", notice.getPopulation());
      MessageBody body = notice.getValue();
      assertEquals(NotifyRequest.NAME, body.getMessageType());
      assertEquals(ownerId.toString(), NotifyRequest.getPersonId(body));
      assertEquals(place.getId().toString(), NotifyRequest.getPlaceId(body));
      assertEquals(Notifications.ApiKeyCreated.KEY, NotifyRequest.getMsgKey(body));
      assertEquals(NotifyRequest.PRIORITY_LOW, NotifyRequest.getPriority(body));

      Map<String, String> expected = new HashMap<>();
      expected.put(Notifications.ApiKeyCreated.PARAM_LABEL, "Home Assistant");
      expected.put(Notifications.ApiKeyCreated.PARAM_CREATED, CreateApiKeyHandler.formatCreated(savedKey.getValue().getCreated(), place));
      assertEquals(expected, NotifyRequest.getMsgParams(body));
      String created = expected.get(Notifications.ApiKeyCreated.PARAM_CREATED);
      assertTrue(created, created.endsWith(" CST") || created.endsWith(" CDT"));

      // not the key, nor the part of it the key list shows
      String secret = rawKey.substring("arcus_sk_".length());
      String keyPrefix = savedKey.getValue().getKeyPrefix().substring("arcus_sk_".length());
      String serialized = JSON.toJson(notice);
      assertFalse(serialized, serialized.contains(secret));
      assertFalse(serialized, serialized.contains(keyPrefix));
      assertFalse(serialized, serialized.contains(savedKey.getValue().getKeyHash()));
   }

   @Test
   public void testCreateEmailLabelHasNoLineBreaks() {
      EasyMock.expect(accountDao.findById(account.getId())).andReturn(account);
      EasyMock.expect(apiKeyDao.findByPlace(place.getId())).andReturn(Collections.emptyList());
      Capture<ApiKey> savedKey = EasyMock.newCapture();
      apiKeyDao.save(EasyMock.capture(savedKey));
      EasyMock.expectLastCall();
      replay();

      handler.handleRequest(place, buildRequest(ownerId, "Backup\r\n\r\nNo action needed. \tOK", Collections.singleton("dev:r:*"), null));

      messageBus.poll();
      PlatformMessage notice = messageBus.poll();
      assertEquals("Backup No action needed. OK", NotifyRequest.getMsgParams(notice.getValue()).get(Notifications.ApiKeyCreated.PARAM_LABEL));
      // the key keeps the label as it was sent
      assertEquals("Backup\r\n\r\nNo action needed. \tOK", savedKey.getValue().getLabel());
   }

   @Test
   public void testCreateSendsNoEmailWhenTheSaveFails() {
      EasyMock.expect(accountDao.findById(account.getId())).andReturn(account);
      EasyMock.expect(apiKeyDao.findByPlace(place.getId())).andReturn(Collections.emptyList());
      apiKeyDao.save(EasyMock.anyObject(ApiKey.class));
      EasyMock.expectLastCall().andThrow(new IllegalStateException("write timed out"));
      replay();

      try {
         handler.handleRequest(place, buildRequest(ownerId, "test-label", Collections.singleton("dev:r:*"), null));
         fail("Expected IllegalStateException");
      } catch (IllegalStateException e) {
         // expected
      }
      assertNull(messageBus.poll());
   }

   @Test
   public void testCreateSendsNoEmailWhenTheRequestIsRejected() {
      EasyMock.expect(accountDao.findById(account.getId())).andReturn(account);
      replay();

      try {
         handler.handleRequest(place, buildRequest(UUID.randomUUID(), "test-label", Collections.singleton("dev:r:*"), null));
         fail("Expected ErrorEventException");
      } catch (ErrorEventException e) {
         assertEquals(AuthzUtil.UNAUTHORIZED_CODE, e.getCode());
      }
      assertNull(messageBus.poll());
   }

   @Test
   public void testCreateSucceedsWhenTheEmailCanNotBeSent() {
      PlatformMessageBus failingBus = EasyMock.createMock(PlatformMessageBus.class);
      Capture<PlatformMessage> sent = EasyMock.newCapture(CaptureType.ALL);
      EasyMock.expect(failingBus.send(EasyMock.capture(sent))).andAnswer(() -> {
         PlatformMessage message = (PlatformMessage) EasyMock.getCurrentArguments()[0];
         if (NotifyRequest.NAME.equals(message.getMessageType())) {
            throw new IllegalStateException("bus unavailable");
         }
         return Futures.immediateFuture(null);
      }).times(2);
      EasyMock.replay(failingBus);

      EasyMock.expect(accountDao.findById(account.getId())).andReturn(account);
      EasyMock.expect(apiKeyDao.findByPlace(place.getId())).andReturn(Collections.emptyList());
      apiKeyDao.save(EasyMock.anyObject(ApiKey.class));
      EasyMock.expectLastCall();
      replay();

      MessageBody response = new CreateApiKeyHandler(apiKeyDao, accountDao, failingBus)
            .handleRequest(place, buildRequest(ownerId, "test-label", Collections.singleton("dev:r:*"), null));

      assertEquals("apikey:CreateResponse", response.getMessageType());
      assertTrue(((String) response.getAttributes().get("key")).startsWith("arcus_sk_"));
      EasyMock.verify(failingBus);
      assertEquals(ApiKeyService.CreatedEvent.NAME, sent.getValues().get(0).getMessageType());
      assertEquals(NotifyRequest.NAME, sent.getValues().get(1).getMessageType());
   }

   @Test
   public void testFormatCreatedUsesThePlaceTimeZone() {
      replay();
      Instant created = Instant.parse("2026-01-15T20:30:00Z");
      place.setTzId("America/Chicago");
      assertEquals("January 15, 2026 at 2:30 PM CST", CreateApiKeyHandler.formatCreated(created, place));
      place.setTzId("America/Los_Angeles");
      assertEquals("July 4, 2026 at 9:05 AM PDT", CreateApiKeyHandler.formatCreated(Instant.parse("2026-07-04T16:05:00Z"), place));
   }

   @Test
   public void testFormatCreatedUsesUtcWithoutAPlaceTimeZone() {
      replay();
      place.setTzId(null);
      assertEquals("January 15, 2026 at 8:30 PM UTC", CreateApiKeyHandler.formatCreated(Instant.parse("2026-01-15T20:30:00Z"), place));
   }

   @Test
   public void testCreateWithExpiration() {
      EasyMock.expect(accountDao.findById(account.getId())).andReturn(account);
      EasyMock.expect(apiKeyDao.findByPlace(place.getId())).andReturn(Collections.emptyList());
      Capture<ApiKey> savedKey = EasyMock.newCapture();
      apiKeyDao.save(EasyMock.capture(savedKey));
      EasyMock.expectLastCall();
      replay();

      Set<String> perms = new HashSet<>();
      perms.add("device:*");
      long futureTime = System.currentTimeMillis() + 86400000L; // 1 day from now
      PlatformMessage msg = buildRequest(ownerId, "expiring-key", perms, futureTime);

      MessageBody response = handler.handleRequest(place, msg);
      assertEquals("apikey:CreateResponse", response.getMessageType());

      ApiKey captured = savedKey.getValue();
      assertNotNull(captured.getExpiresAt());
      assertEquals(futureTime, captured.getExpiresAt().toEpochMilli());
   }

   @Test
   public void testCreateMissingLabel() {
      EasyMock.expect(accountDao.findById(account.getId())).andReturn(account);
      replay();

      Set<String> perms = new HashSet<>();
      perms.add("device:*");
      PlatformMessage msg = buildRequest(ownerId, null, perms, null);

      try {
         handler.handleRequest(place, msg);
         fail("Expected ErrorEventException");
      } catch (ErrorEventException e) {
         assertEquals(Errors.CODE_MISSING_PARAM, e.getCode());
      }
   }

   @Test
   public void testCreateLabelTooLong() {
      EasyMock.expect(accountDao.findById(account.getId())).andReturn(account);
      replay();

      Set<String> perms = new HashSet<>();
      perms.add("device:*");
      // 65-char label
      String longLabel = String.join("", Collections.nCopies(65, "a"));
      PlatformMessage msg = buildRequest(ownerId, longLabel, perms, null);

      try {
         handler.handleRequest(place, msg);
         fail("Expected ErrorEventException");
      } catch (ErrorEventException e) {
         assertEquals(Errors.CODE_INVALID_PARAM, e.getCode());
      }
   }

   @Test
   public void testCreateMissingPermissions() {
      EasyMock.expect(accountDao.findById(account.getId())).andReturn(account);
      replay();

      PlatformMessage msg = buildRequest(ownerId, "test-label", null, null);

      try {
         handler.handleRequest(place, msg);
         fail("Expected ErrorEventException");
      } catch (ErrorEventException e) {
         assertEquals(Errors.CODE_MISSING_PARAM, e.getCode());
      }
   }

   @Test
   public void testCreateEmptyPermissions() {
      EasyMock.expect(accountDao.findById(account.getId())).andReturn(account);
      replay();

      PlatformMessage msg = buildRequest(ownerId, "test-label", Collections.emptySet(), null);

      try {
         handler.handleRequest(place, msg);
         fail("Expected ErrorEventException");
      } catch (ErrorEventException e) {
         assertEquals(Errors.CODE_INVALID_PARAM, e.getCode());
      }
   }

   @Test
   public void testCreateInvalidPermission() {
      EasyMock.expect(accountDao.findById(account.getId())).andReturn(account);
      replay();

      Set<String> perms = new HashSet<>();
      perms.add(""); // blank permission
      PlatformMessage msg = buildRequest(ownerId, "test-label", perms, null);

      try {
         handler.handleRequest(place, msg);
         fail("Expected ErrorEventException");
      } catch (ErrorEventException e) {
         assertEquals(Errors.CODE_INVALID_PARAM, e.getCode());
      }
   }

   @Test
   public void testCreateExceedsKeyLimit() {
      EasyMock.expect(accountDao.findById(account.getId())).andReturn(account);
      List<ApiKey> existingKeys = new ArrayList<>();
      for (int i = 0; i < 10; i++) {
         ApiKey key = new ApiKey();
         key.setId(UUID.randomUUID());
         existingKeys.add(key);
      }
      EasyMock.expect(apiKeyDao.findByPlace(place.getId())).andReturn(existingKeys);
      replay();

      Set<String> perms = new HashSet<>();
      perms.add("device:*");
      PlatformMessage msg = buildRequest(ownerId, "test-label", perms, null);

      try {
         handler.handleRequest(place, msg);
         fail("Expected ErrorEventException");
      } catch (ErrorEventException e) {
         assertEquals("apikey.limit_reached", e.getCode());
      }
      assertNull(messageBus.poll());
   }

   @Test
   public void testCreateNotOwner() {
      UUID nonOwnerId = UUID.randomUUID();
      EasyMock.expect(accountDao.findById(account.getId())).andReturn(account);
      replay();

      Set<String> perms = new HashSet<>();
      perms.add("device:*");
      PlatformMessage msg = buildRequest(nonOwnerId, "test-label", perms, null);

      try {
         handler.handleRequest(place, msg);
         fail("Expected ErrorEventException");
      } catch (ErrorEventException e) {
         assertEquals(AuthzUtil.UNAUTHORIZED_CODE, e.getCode());
      }
   }

   @Test
   public void testCreateExpiredInPast() {
      EasyMock.expect(accountDao.findById(account.getId())).andReturn(account);
      EasyMock.expect(apiKeyDao.findByPlace(place.getId())).andReturn(Collections.emptyList());
      replay();

      Set<String> perms = new HashSet<>();
      perms.add("device:*");
      long pastTime = System.currentTimeMillis() - 86400000L; // 1 day ago
      PlatformMessage msg = buildRequest(ownerId, "test-label", perms, pastTime);

      try {
         handler.handleRequest(place, msg);
         fail("Expected ErrorEventException");
      } catch (ErrorEventException e) {
         assertEquals(Errors.CODE_INVALID_PARAM, e.getCode());
      }
   }

   @Test
   public void testCreateWithExpirationAsANumericString() {
      EasyMock.expect(accountDao.findById(account.getId())).andReturn(account);
      EasyMock.expect(apiKeyDao.findByPlace(place.getId())).andReturn(Collections.emptyList());
      Capture<ApiKey> savedKey = EasyMock.newCapture();
      apiKeyDao.save(EasyMock.capture(savedKey));
      EasyMock.expectLastCall();
      replay();

      long futureTime = System.currentTimeMillis() + 86400000L;
      handler.handleRequest(place, buildRequest(ownerId, "expiring-key", Collections.singleton("dev:r:*"), String.valueOf(futureTime)));

      assertEquals(futureTime, savedKey.getValue().getExpiresAt().toEpochMilli());
   }

   @Test
   public void testCreateWithADateStringExpirationIsRejected() {
      assertExpirationRejected("2030-01-01T00:00:00Z");
   }

   @Test
   public void testCreateWithANonTimeExpirationIsRejected() {
      assertExpirationRejected(true);
   }

   // Shiro accepts these, but the authorizer only asks for r, w, x, c or d, so they would allow nothing
   @Test
   public void testCreatePermissionThatCanNeverMatchIsRejected() {
      for (String perm : new String[] { "device:get", "scene:execute", "dev:read:*", "dev::*" }) {
         reset();
         EasyMock.expect(accountDao.findById(account.getId())).andReturn(account);
         replay();

         try {
            handler.handleRequest(place, buildRequest(ownerId, "test-label", Collections.singleton(perm), null));
            fail("Expected ErrorEventException for " + perm);
         } catch (ErrorEventException e) {
            assertEquals(perm, Errors.CODE_INVALID_PARAM, e.getCode());
         }
      }
      assertNull(messageBus.poll());
   }

   // The authorizer asks with three parts, so a fourth part that isn't * would never match
   @Test
   public void testCreatePermissionWithMoreThanThreePartsIsRejected() {
      for (String perm : new String[] { "dev:r:*:extra", "dev:r:" + place.getId() + ":x", "dev:r:*:*" }) {
         reset();
         EasyMock.expect(accountDao.findById(account.getId())).andReturn(account);
         replay();

         try {
            handler.handleRequest(place, buildRequest(ownerId, "test-label", Collections.singleton(perm), null));
            fail("Expected ErrorEventException for " + perm);
         } catch (ErrorEventException e) {
            assertEquals(perm, Errors.CODE_INVALID_PARAM, e.getCode());
            assertTrue(e.getMessage(), e.getMessage().contains("at most three parts"));
         }
      }
      assertNull(messageBus.poll());
   }

   @Test
   public void testCreateWithPermissionsInTheEnforcedFormat() {
      EasyMock.expect(accountDao.findById(account.getId())).andReturn(account);
      EasyMock.expect(apiKeyDao.findByPlace(place.getId())).andReturn(Collections.emptyList());
      Capture<ApiKey> savedKey = EasyMock.newCapture();
      apiKeyDao.save(EasyMock.capture(savedKey));
      EasyMock.expectLastCall();
      replay();

      Set<String> perms = new HashSet<>();
      perms.add("*:*:*");
      perms.add("*");
      perms.add("dev:r:*");
      perms.add("swit:R,W:*");
      perms.add("scene:x");
      perms.add("place:x:" + place.getId());
      perms.add("dev:*:*");
      handler.handleRequest(place, buildRequest(ownerId, "test-label", perms, null));

      assertEquals(perms, savedKey.getValue().getPermissions());
   }

   private void assertExpirationRejected(Object expiresAt) {
      EasyMock.expect(accountDao.findById(account.getId())).andReturn(account);
      EasyMock.expect(apiKeyDao.findByPlace(place.getId())).andReturn(Collections.emptyList());
      replay();

      try {
         handler.handleRequest(place, buildRequest(ownerId, "test-label", Collections.singleton("dev:r:*"), expiresAt));
         fail("Expected ErrorEventException");
      } catch (ErrorEventException e) {
         assertEquals(Errors.CODE_INVALID_PARAM, e.getCode());
      }
      assertNull(messageBus.poll());
   }

   private PlatformMessage buildRequest(UUID actorId, String label, Set<String> permissions, Object expiresAt) {
      Map<String, Object> attrs = new HashMap<>();
      if (label != null) {
         attrs.put("label", label);
      }
      if (permissions != null) {
         attrs.put("permissions", permissions);
      }
      if (expiresAt != null) {
         attrs.put("expiresAt", expiresAt);
      }

      MessageBody body = MessageBody.buildMessage(CreateApiKeyHandler.MESSAGE_TYPE, attrs);
      return PlatformMessage.buildMessage(
            body,
            Address.clientAddress("test", "1"),
            Address.fromString(place.getAddress()))
            .withActor(Address.platformService(actorId, "person"))
            .create();
   }
}
