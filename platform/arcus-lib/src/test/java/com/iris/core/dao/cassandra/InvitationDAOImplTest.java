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
package com.iris.core.dao.cassandra;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.easymock.EasyMock;
import org.junit.Before;
import org.junit.Test;

import com.datastax.oss.driver.api.core.DefaultConsistencyLevel;
import com.datastax.oss.driver.api.core.DriverTimeoutException;
import com.datastax.oss.driver.api.core.cql.Row;
import com.datastax.oss.driver.api.core.servererrors.DefaultWriteType;
import com.datastax.oss.driver.api.core.servererrors.WriteTimeoutException;
import com.iris.core.dao.InvitationDAO;
import com.iris.core.dao.cassandra.RecordingCqlSession.Bound;
import com.iris.messages.type.Invitation;

/**
 * An invitation lets one person in, so accepting one has to be a single conditional write: the
 * handlers check the invitation they read, but two accepts can both pass those checks. These tests
 * pin the statements; that Cassandra applies only one of two such claims, and none to a deleted
 * row, is the lightweight transaction's job.
 */
public class InvitationDAOImplTest {
   private static final long DAY = TimeUnit.DAYS.toSeconds(1);
   // with no creation time a claim gets the whole seven days, plus the margin
   private static final int CLAIM_TTL = (int) (7 * DAY + DAY);

   private RecordingCqlSession cassandra;
   private InvitationDAOImpl dao;
   private Invitation invite;
   private UUID placeId;

   @Before
   public void setUp() {
      cassandra = new RecordingCqlSession();
      dao = new InvitationDAOImpl(cassandra.session);

      placeId = UUID.randomUUID();
      invite = new Invitation();
      invite.setCode("ABC123");
      invite.setPlaceId(placeId.toString());
      invite.setInviteeEmail("invitee@example.com");
      invite.setInvitorId(UUID.randomUUID().toString());
      invite.setPlaceOwnerId(invite.getInvitorId());
   }

   @Test
   public void testClaimIsOneConditionalWrite() {
      UUID personId = UUID.randomUUID();

      Date claimed = dao.claim(invite, personId);

      assertNotNull(claimed);
      Bound claim = onlyInvitationWrite();
      assertEquals(
            "UPDATE invitation USING TTL ? SET accepted = ?, inviteeId = ? WHERE code = ? IF placeId = ? AND accepted = null AND rejected = null",
            claim.query);
      assertEquals(Arrays.asList(CLAIM_TTL, claimed.toInstant(), personId, "abc123", placeId), claim.values);
   }

   @Test
   public void testOnlyAnAppliedClaimCounts() {
      // what Cassandra answers when two claims race: the first applies, the second finds it accepted
      AtomicBoolean accepted = new AtomicBoolean();
      cassandra.results = bound -> RecordingCqlSession.result(!isClaim(bound) || accepted.compareAndSet(false, true), Collections.emptyList());

      assertNotNull(dao.claim(invite, UUID.randomUUID()));
      assertNull(dao.claim(invite, UUID.randomUUID()));
   }

   @Test
   public void testClaimOfAnInvitationThatIsGoneWritesNothingElseToIt() {
      // a cancel deleted the row after the accept read it, so the placeId condition fails
      cassandra.results = bound -> RecordingCqlSession.result(!isClaim(bound), Collections.emptyList());

      assertNull(dao.claim(invite, UUID.randomUUID()));
      // the old accept was an unconditional update, which brought the row back without its other
      // columns or a TTL
      onlyInvitationWrite();
   }

   @Test
   public void testClaimWithoutAPersonKeepsTheInviteeItWasSentTo() {
      // the REST accept claims before the login exists
      UUID inviteeId = UUID.randomUUID();
      invite.setInviteeId(inviteeId.toString());

      Date claimed = dao.claim(invite, null);

      assertEquals(Arrays.asList(CLAIM_TTL, claimed.toInstant(), inviteeId, "abc123", placeId), onlyInvitationWrite().values);
      assertFalse(cassandra.executed.toString(), cassandra.executed.stream().flatMap(List::stream).anyMatch(b -> b.query.contains("invitation_person_idx")));
   }

   @Test
   public void testClaimThatTimesOutIsUndone() {
      // a conditional write that times out may still commit, which would use the invitation up
      WriteTimeoutException timeout = new WriteTimeoutException(null, DefaultConsistencyLevel.SERIAL, 0, 1, DefaultWriteType.CAS);
      cassandra.results = bound -> {
         if(bound.query.contains(" IF placeId = ?")) {
            throw timeout;
         }
         return RecordingCqlSession.result(true, Collections.emptyList());
      };

      try {
         dao.claim(invite, UUID.randomUUID());
         fail("expected the timeout");
      }
      catch(WriteTimeoutException e) {
         assertEquals(timeout, e);
         assertEquals(0, e.getSuppressed().length);
      }

      Bound claim = write(" IF placeId = ?");
      Bound unclaim = write(" IF accepted = ?");
      // the unclaim matches only this attempt
      assertEquals(claim.values.get(1), unclaim.values.get(3));
   }

   @Test
   public void testFailureToUndoAClaimIsKeptWithTheClaimFailure() {
      DriverTimeoutException timeout = new DriverTimeoutException("Query timed out after PT12S");
      DriverTimeoutException unclaimTimeout = new DriverTimeoutException("Query timed out after PT12S");
      cassandra.results = bound -> {
         if(bound.query.contains(" IF placeId = ?")) {
            throw timeout;
         }
         if(bound.query.contains(" IF accepted = ?")) {
            throw unclaimTimeout;
         }
         return RecordingCqlSession.result(true, Collections.emptyList());
      };

      try {
         dao.claim(invite, null);
         fail("expected the timeout");
      }
      catch(DriverTimeoutException e) {
         assertEquals(timeout, e);
         assertEquals(Arrays.asList(unclaimTimeout), Arrays.asList(e.getSuppressed()));
      }
   }

   @Test
   public void testUnclaimOnlyUndoesThatClaim() {
      Date claimed = new Date(System.currentTimeMillis() - 1000);

      assertTrue(dao.unclaim(invite, claimed));

      Bound unclaim = onlyInvitationWrite();
      assertEquals("UPDATE invitation USING TTL ? SET accepted = null, inviteeId = ? WHERE code = ? IF accepted = ?", unclaim.query);
      assertEquals(Arrays.asList(CLAIM_TTL, null, "abc123", claimed.toInstant()), unclaim.values);
   }

   @Test
   public void testClaimExpiresWithTheInvitationPlusAMargin() {
      Date now = new Date();
      invite.setCreated(new Date(now.getTime() - TimeUnit.DAYS.toMillis(2)));
      assertEquals(5 * DAY + DAY, InvitationDAOImpl.claimTtl(invite, now));

      invite.setCreated(null);
      assertEquals(7 * DAY + DAY, InvitationDAOImpl.claimTtl(invite, now));

      // expired, the claim won't apply, but a TTL of 0 would mean no TTL
      invite.setCreated(new Date(now.getTime() - TimeUnit.DAYS.toMillis(8)));
      assertEquals(DAY, InvitationDAOImpl.claimTtl(invite, now));

      // created by a server with a clock ahead of this one
      invite.setCreated(new Date(now.getTime() + 60_000));
      assertEquals(7 * DAY + DAY, InvitationDAOImpl.claimTtl(invite, now));
   }

   @Test
   public void testInviteeEmailsAreTrimmedAndLowercasedWhateverTheLocale() {
      Locale locale = Locale.getDefault();
      try {
         // lowercasing in Turkish turns I into a dotless i
         Locale.setDefault(new Locale("tr", "TR"));
         assertEquals("visitor@example.com", InvitationDAO.normalizeEmail("  VISITOR@Example.COM\t"));
      }
      finally {
         Locale.setDefault(locale);
      }
      assertNull(InvitationDAO.normalizeEmail(null));
   }

   @Test
   public void testFindIgnoresWhatOutlivedAnInvitation() {
      // cells an accept or reject wrote with no TTL stay after the rest of the row expires
      Row fragment = EasyMock.createNiceMock(Row.class);
      EasyMock.expect(fragment.isNull("placeId")).andReturn(true).anyTimes();
      EasyMock.replay(fragment);
      cassandra.results = bound -> RecordingCqlSession.result(true, Collections.singletonList(fragment));

      assertNull(dao.find("abc123"));
   }

   @Test
   public void testListsSkipWhatOutlivedAnInvitation() {
      // an unclaim restores inviteeId with a TTL a day past the invitation's, so when the rest of
      // the row expires, a row with only that, and no accepted or rejected, can still be read
      Row pending = invitationRow("abc123");
      Row fragment = EasyMock.createNiceMock(Row.class);
      EasyMock.expect(fragment.isNull(EasyMock.anyString())).andReturn(true).anyTimes();
      EasyMock.replay(fragment);
      cassandra.results = bound -> {
         if(bound.query.contains("invitation_place_idx") || bound.query.contains("invitation_person_idx")) {
            return RecordingCqlSession.result(true, Arrays.asList(codeRow("abc123"), codeRow("gone11")));
         }
         if(bound.query.contains(" IN ")) {
            return RecordingCqlSession.result(true, Arrays.asList(pending, fragment));
         }
         return RecordingCqlSession.result(true, Collections.emptyList());
      };

      List<Invitation> forPlace = dao.listForPlace(placeId);
      List<Invitation> forInvitee = dao.pendingForInvitee(UUID.randomUUID());

      assertEquals(Arrays.asList("abc123"), Arrays.asList(forPlace.stream().map(Invitation::getCode).toArray()));
      assertEquals(Arrays.asList("abc123"), Arrays.asList(forInvitee.stream().map(Invitation::getCode).toArray()));
   }

   private static Row codeRow(String code) {
      Row row = EasyMock.createNiceMock(Row.class);
      EasyMock.expect(row.getString("code")).andReturn(code).anyTimes();
      EasyMock.replay(row);
      return row;
   }

   private Row invitationRow(String code) {
      Row row = EasyMock.createNiceMock(Row.class);
      // pending, with the columns build() needs
      EasyMock.expect(row.isNull("accepted")).andReturn(true).anyTimes();
      EasyMock.expect(row.isNull("rejected")).andReturn(true).anyTimes();
      EasyMock.expect(row.isNull("created")).andReturn(true).anyTimes();
      EasyMock.expect(row.getString("code")).andReturn(code).anyTimes();
      EasyMock.expect(row.getUuid("placeId")).andReturn(placeId).anyTimes();
      EasyMock.expect(row.getUuid("invitorId")).andReturn(UUID.fromString(invite.getInvitorId())).anyTimes();
      EasyMock.expect(row.getUuid("placeOwnerId")).andReturn(UUID.fromString(invite.getPlaceOwnerId())).anyTimes();
      EasyMock.replay(row);
      return row;
   }

   private Bound write(String condition) {
      return cassandra.executed.stream()
            .flatMap(List::stream)
            .filter(b -> b.query.contains(condition))
            .findFirst()
            .orElseThrow(() -> new AssertionError("no statement with" + condition + ": " + cassandra.executed));
   }

   private boolean isClaim(Bound bound) {
      return bound.query.startsWith("UPDATE invitation ");
   }

   private Bound onlyInvitationWrite() {
      Bound write = null;
      for(List<Bound> statements : cassandra.executed) {
         for(Bound bound : statements) {
            if(bound.query.startsWith("UPDATE invitation ") || bound.query.startsWith("INSERT INTO invitation ") || bound.query.startsWith("DELETE FROM invitation ")) {
               assertNull("more than one write to the invitation: " + cassandra.executed, write);
               assertEquals("in a batch: " + cassandra.executed, 1, statements.size());
               write = bound;
            }
         }
      }
      assertNotNull("no write to the invitation: " + cassandra.executed, write);
      assertTrue(write.query, write.query.contains(" IF "));
      return write;
   }
}
