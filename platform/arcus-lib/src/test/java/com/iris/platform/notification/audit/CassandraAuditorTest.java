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
package com.iris.platform.notification.audit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.easymock.Capture;
import org.easymock.EasyMock;
import org.junit.Before;
import org.junit.Test;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.BoundStatement;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.google.common.collect.ImmutableMap;
import com.iris.messages.Redaction;
import com.iris.platform.notification.Notification;
import com.iris.platform.notification.NotificationMethod;
import com.iris.platform.notification.NotificationPriority;

/** Audit rows are kept, so they must not hold the secrets a notification carries, and must expire. */
public class CassandraAuditorTest {
   private static final String TOKEN = "reset-tok-7f3a91";
   private static final String CODE = "INV9QZ";
   private static final String PUSH_TOKEN = "fcm-push-token-0123456789abcdef0123456789abcdef";

   private CqlSession session;
   private PreparedStatement prepared;
   private BoundStatement bound;
   private Capture<String> cql;
   private Capture<Object> ttl;
   private Capture<Object> eventLog;

   @Before
   public void setUp() {
      session = EasyMock.createMock(CqlSession.class);
      prepared = EasyMock.createMock(PreparedStatement.class);
      bound = EasyMock.createMock(BoundStatement.class);
      cql = Capture.newInstance();
      ttl = Capture.newInstance();
      eventLog = Capture.newInstance();

      EasyMock.expect(session.prepare(EasyMock.capture(cql))).andReturn(prepared);
      EasyMock.expect(prepared.bind(EasyMock.capture(ttl), EasyMock.anyObject(), EasyMock.capture(eventLog), EasyMock.anyObject(), EasyMock.anyObject()))
            .andReturn(bound);
      EasyMock.expect(session.execute(bound)).andReturn(null);
      EasyMock.replay(session, prepared, bound);
   }

   @Test
   public void testSecretParamsAreMasked() {
      new CassandraAuditor(session, new NotificationAuditConfig()).log(notification(), AuditEventState.SENT);

      String row = (String) eventLog.getValue();
      assertFalse(row, row.contains(TOKEN));
      assertFalse(row, row.contains(CODE));
      assertFalse(row, row.contains(PUSH_TOKEN));
      assertTrue(row, row.startsWith("SENT::"));

      // the rest of the row is what it was, so it still reads back as a notification
      Notification audited = Notification.fromJsonString(row.substring("SENT::".length()));
      Map<String, String> params = audited.getMessageParams();
      assertEquals(Redaction.REDACTED, params.get("token"));
      assertEquals(Redaction.REDACTED, params.get("inviteCode"));
      assertEquals("Front Door Lock", params.get("deviceName"));
      assertEquals("account.person.invited", audited.getMessageKey());
      assertEquals("..." + PUSH_TOKEN.substring(PUSH_TOKEN.length() - 6), audited.getDeliveryEndpoint());
      EasyMock.verify(session, prepared, bound);
   }

   @Test
   public void testFailureRowsAreMaskedToo() {
      new CassandraAuditor(session, new NotificationAuditConfig()).log(notification(), AuditEventState.FAILED, new RuntimeException("gateway down"));

      String row = (String) eventLog.getValue();
      assertFalse(row, row.contains(TOKEN));
      assertTrue(row, row.endsWith("gateway down"));
   }

   @Test
   public void testWritesExpireAfterThirtyDaysByDefault() {
      new CassandraAuditor(session, new NotificationAuditConfig()).log(notification(), AuditEventState.SENT);

      assertTrue(cql.getValue(), cql.getValue().contains("USING TTL ?"));
      assertEquals((int) TimeUnit.DAYS.toSeconds(30), ttl.getValue());
   }

   @Test
   public void testTtlIsConfigurable() {
      NotificationAuditConfig config = new NotificationAuditConfig();
      config.setTtlDays(7);
      new CassandraAuditor(session, config).log(notification(), AuditEventState.SENT);

      assertEquals((int) TimeUnit.DAYS.toSeconds(7), ttl.getValue());
   }

   @Test
   public void testInvalidTtlFallsBackToTheDefault() {
      NotificationAuditConfig config = new NotificationAuditConfig();
      config.setTtlDays(0);
      new CassandraAuditor(session, config).log(notification(), AuditEventState.SENT);

      assertEquals((int) TimeUnit.DAYS.toSeconds(30), ttl.getValue());
   }

   private static Notification notification() {
      Notification notification = new Notification(false, false, NotificationPriority.LOW, NotificationMethod.EMAIL,
            UUID.randomUUID().toString(), UUID.randomUUID().toString(), "account.person.invited",
            ImmutableMap.of("token", TOKEN, "inviteCode", CODE, "deviceName", "Front Door Lock"), null,
            Instant.now(), 60, null);
      return notification.copy(NotificationMethod.APNS, PUSH_TOKEN);
   }
}
