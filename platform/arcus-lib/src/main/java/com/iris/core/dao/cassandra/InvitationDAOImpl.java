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

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.codahale.metrics.Counter;
import com.codahale.metrics.Timer;
import com.codahale.metrics.Timer.Context;
import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.DriverException;
import com.datastax.oss.driver.api.core.DefaultConsistencyLevel;
import com.datastax.oss.driver.api.core.cql.BatchStatement;
import com.datastax.oss.driver.api.core.cql.BatchStatementBuilder;
import com.datastax.oss.driver.api.core.cql.BatchableStatement;
import com.datastax.oss.driver.api.core.cql.BoundStatement;
import com.datastax.oss.driver.api.core.cql.DefaultBatchType;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.ResultSet;
import com.datastax.oss.driver.api.core.cql.Row;
import com.datastax.oss.driver.api.core.cql.Statement;
import com.google.common.base.Preconditions;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.google.inject.name.Named;
import com.iris.core.dao.InvitationDAO;
import com.iris.core.dao.metrics.DaoMetrics;
import com.iris.messages.errors.ErrorEventException;
import com.iris.messages.errors.Errors;
import com.iris.messages.type.Invitation;
import com.iris.util.TokenUtil;

import static com.datastax.oss.driver.api.querybuilder.QueryBuilder.*;

@Singleton
public class InvitationDAOImpl implements InvitationDAO {
   private static final Logger logger = LoggerFactory.getLogger(InvitationDAOImpl.class);

   private static final String TABLE = "invitation";
   private static final String TABLE_PLACE_IDX = "invitation_place_idx";
   private static final String TABLE_PERSON_IDX = "invitation_person_idx";

   private static final long TTL = TimeUnit.SECONDS.convert(7, TimeUnit.DAYS);
   // a claim outlives its invitation by up to this much, see claimTtl
   private static final long CLAIM_TTL_MARGIN = TimeUnit.SECONDS.convert(1, TimeUnit.DAYS);

   private static final Timer insertTimer = DaoMetrics.insertTimer(InvitationDAO.class, "insert");
   private static final Timer claimTimer = DaoMetrics.updateTimer(InvitationDAO.class, "claim");
   private static final Timer unclaimTimer = DaoMetrics.updateTimer(InvitationDAO.class, "unclaim");
   private static final Timer rejectTimer = DaoMetrics.updateTimer(InvitationDAO.class, "reject");
   private static final Timer findTimer = DaoMetrics.readTimer(InvitationDAO.class, "find");
   private static final Timer pendingForInviteeTimer = DaoMetrics.readTimer(InvitationDAO.class, "pendingForInvitee");
   private static final Timer listForPlaceTimer = DaoMetrics.readTimer(InvitationDAO.class, "listForPlace");
   private static final Timer cancelTimer = DaoMetrics.deleteTimer(InvitationDAO.class, "cancel");
   private static final Counter invitationCodeConflictCounter = DaoMetrics.counter(InvitationDAO.class, "code.conflict");

   private enum Column {
      code, placeId, placeName, streetAddress1, streetAddress2, city, stateProv,
      zipCode, inviteeId, inviteeEmail, inviteeFirstName, inviteeLastName, invitorId,
      invitorFirstName, invitorLastName, placeOwnerId, placeOwnerFirstName,
      placeOwnerLastName, created, accepted, rejected, rejectReason, relationship, invitationText,
      personalizedGreeting;


      private static String[] names() {
         String[] names = new String[Column.values().length];
         Column[] columns = Column.values();
         for(int i = 0; i < columns.length; i++) {
            names[i] = columns[i].name();
         }
         return names;
      }
   }

   @Named("invitation.dao.token.length")
   @Inject(optional = true)
   private int tokenLength = 6;

   @Named("invitation.dao.token.conflict.retries")
   @Inject(optional = true)
   private int tokenRetries = 2;

   private final CqlSession session;
   private final PreparedStatement insert;
   private final PreparedStatement insertPlaceIdx;
   private final PreparedStatement insertPersonIdx;
   private final PreparedStatement claim;
   private final PreparedStatement unclaim;
   private final PreparedStatement reject;
   private final PreparedStatement select;
   private final PreparedStatement selectCodesForPerson;
   private final PreparedStatement selectCodesForPlace;
   private final PreparedStatement delete;
   private final PreparedStatement deletePersonIdx;
   private final PreparedStatement deletePlaceIdx;

   @Inject
   public InvitationDAOImpl(CqlSession session) {
      this.session = session;
      insert = prepareInsert(session);
      insertPlaceIdx = prepareInsertPlaceIdx(session);
      insertPersonIdx = prepareInsertPersonIdx(session);
      claim = prepareClaim(session);
      unclaim = prepareUnclaim(session);
      reject = prepareReject(session);
      select = prepareSelect(session);
      selectCodesForPerson = prepareSelectCodesForPerson(session);
      selectCodesForPlace = prepareSelectCodesForPlace(session);
      delete = prepareDelete(session);
      deletePersonIdx = prepareDeletePersonIdx(session);
      deletePlaceIdx = prepareDeletePlaceIdx(session);
   }

   private PreparedStatement prepareInsert(CqlSession session) {
      return CassandraQueryBuilder.insert(TABLE)
            .addColumns(Column.names())
            .withTtlSec(TTL)
            .ifNotExists()
            .prepare(session);
   }

   private PreparedStatement prepareInsertPlaceIdx(CqlSession session) {
      return CassandraQueryBuilder.insert(TABLE_PLACE_IDX)
            .addColumns(Column.placeId.name(), Column.code.name())
            .withTtlSec(TTL)
            .prepare(session);
   }

   private PreparedStatement prepareInsertPersonIdx(CqlSession session) {
      return CassandraQueryBuilder.insert(TABLE_PERSON_IDX)
            .addColumns(Column.inviteeId.name(), Column.code.name())
            .withTtlSec(TTL)
            .prepare(session);
   }

   // the placeId condition fails once the row is gone, so a claim can't bring back an invitation
   // that was cancelled or expired after it was read
   private PreparedStatement prepareClaim(CqlSession session) {
      return session.prepare(
            "UPDATE " + TABLE + " USING TTL ? SET " + Column.accepted + " = ?, " + Column.inviteeId + " = ? " +
            "WHERE " + Column.code + " = ? " +
            "IF " + Column.placeId + " = ? AND " + Column.accepted + " = null AND " + Column.rejected + " = null");
   }

   private PreparedStatement prepareUnclaim(CqlSession session) {
      return session.prepare(
            "UPDATE " + TABLE + " USING TTL ? SET " + Column.accepted + " = null, " + Column.inviteeId + " = ? " +
            "WHERE " + Column.code + " = ? " +
            "IF " + Column.accepted + " = ?");
   }

   private PreparedStatement prepareReject(CqlSession session) {
      return CassandraQueryBuilder.update(TABLE)
            .addColumns(Column.rejected.name(), Column.rejectReason.name())
            .addWhereColumnEquals(Column.code.name())
            .prepare(session);
   }

   private PreparedStatement prepareSelect(CqlSession session) {
      return CassandraQueryBuilder.select(TABLE)
            .addColumns(Column.names())
            .addWhereColumnEquals(Column.code.name())
            .prepare(session);
   }

   private PreparedStatement prepareSelectCodesForPerson(CqlSession session) {
      return CassandraQueryBuilder.select(TABLE_PERSON_IDX)
            .addColumn(Column.code.name())
            .addWhereColumnEquals(Column.inviteeId.name())
            .prepare(session);
   }

   private PreparedStatement prepareSelectCodesForPlace(CqlSession session) {
      return CassandraQueryBuilder.select(TABLE_PLACE_IDX)
            .addColumn(Column.code.name())
            .addWhereColumnEquals(Column.placeId.name())
            .prepare(session);
   }

   private PreparedStatement prepareDelete(CqlSession session) {
      return CassandraQueryBuilder.delete(TABLE)
            .addWhereColumnEquals(Column.code.name())
            .prepare(session);
   }

   private PreparedStatement prepareDeletePersonIdx(CqlSession session) {
      return CassandraQueryBuilder.delete(TABLE_PERSON_IDX)
            .addWhereColumnEquals(Column.code.name())
            .addWhereColumnEquals(Column.inviteeId.name())
            .prepare(session);
   }

   private PreparedStatement prepareDeletePlaceIdx(CqlSession session) {
      return CassandraQueryBuilder.delete(TABLE_PLACE_IDX)
            .addWhereColumnEquals(Column.code.name())
            .addWhereColumnEquals(Column.placeId.name())
            .prepare(session);
   }

   @Override
   public Invitation insert(Invitation invitation) {
      Preconditions.checkNotNull(invitation, "invitation is required");

      try(Context timer = insertTimer.time()) {
         for(int i = 0; i < tokenRetries; i++) {
            String token = generateToken();
            Date created = new Date();
            BoundStatement stmt = insert.bind()
               .setString(Column.code.name(), token)
               .setUuid(Column.placeId.name(), UUID.fromString(invitation.getPlaceId()))
               .setString(Column.placeName.name(), invitation.getPlaceName())
               .setString(Column.streetAddress1.name(), invitation.getStreetAddress1())
               .setString(Column.streetAddress2.name(), invitation.getStreetAddress2())
               .setString(Column.city.name(), invitation.getCity())
               .setString(Column.stateProv.name(), invitation.getStateProv())
               .setString(Column.zipCode.name(), invitation.getZipCode())
               .setUuid(Column.inviteeId.name(), invitation.getInviteeId() == null ? null : UUID.fromString(invitation.getInviteeId()))
               .setString(Column.inviteeEmail.name(), InvitationDAO.normalizeEmail(invitation.getInviteeEmail()))
               .setString(Column.inviteeFirstName.name(), invitation.getInviteeFirstName())
               .setString(Column.inviteeLastName.name(), invitation.getInviteeLastName())
               .setUuid(Column.invitorId.name(), UUID.fromString(invitation.getInvitorId()))
               .setString(Column.invitorFirstName.name(), invitation.getInvitorFirstName())
               .setString(Column.invitorLastName.name(), invitation.getInvitorLastName())
               .setUuid(Column.placeOwnerId.name(), UUID.fromString(invitation.getPlaceOwnerId()))
               .setString(Column.placeOwnerFirstName.name(), invitation.getPlaceOwnerFirstName())
               .setString(Column.placeOwnerLastName.name(), invitation.getPlaceOwnerLastName())
               .setInstant(Column.created.name(), created.toInstant())
               .setInstant(Column.accepted.name(), null)
               .setInstant(Column.rejected.name(), null)
               .setString(Column.rejectReason.name(), invitation.getRejectReason())
               .setString(Column.relationship.name(), invitation.getRelationship())
               .setString(Column.invitationText.name(), invitation.getInvitationText())
               .setString(Column.personalizedGreeting.name(), invitation.getPersonalizedGreeting());
            ResultSet rs = session.execute(stmt);
            if(rs.wasApplied()) {
               insertIndexes(invitation.getPlaceId(), invitation.getInviteeId(), token);
               invitation.setCode(token);
               invitation.setCreated(created);
               return invitation;
            }
         }
         invitationCodeConflictCounter.inc();
         throw new ErrorEventException(Errors.CODE_GENERIC, "unique token could not be found after " + tokenRetries + " attempts");
      }
   }

   private void insertIndexes(String placeId, String inviteeId, String token) {
      BatchStatementBuilder batch = BatchStatement.builder(DefaultBatchType.LOGGED);
      BoundStatement placeIdx = insertPlaceIdx.bind()
         .setUuid(Column.placeId.name(), UUID.fromString(placeId))
         .setString(Column.code.name(), token);
      batch.addStatement(placeIdx);
      if(inviteeId != null) {
         batch.addStatement(bindInsertPersonIdx(UUID.fromString(inviteeId), token));
      }
      session.execute(batch.build());
   }

   private BoundStatement bindInsertPersonIdx(UUID inviteeId, String token) {
      return insertPersonIdx.bind()
         .setUuid(Column.inviteeId.name(), inviteeId)
         .setString(Column.code.name(), token);
   }

   @Override
   public Date claim(Invitation invitation, UUID inviteeId) {
      Preconditions.checkNotNull(invitation, "invitation is required");
      Preconditions.checkNotNull(invitation.getCode(), "code is required");
      Preconditions.checkNotNull(invitation.getPlaceId(), "placeId is required");

      String code = StringUtils.lowerCase(invitation.getCode());
      UUID invitee = inviteeId == null ? toUuid(invitation.getInviteeId()) : inviteeId;
      Date accepted = new Date();
      try(Context timer = claimTimer.time()) {
         if(inviteeId != null) {
            // a conditional update can't share a batch with another table, so this goes first: if
            // the claim then fails, the entry points at an invitation that isn't pending, which
            // pendingForInvitee leaves out
            session.execute(bindInsertPersonIdx(inviteeId, code));
         }
         ResultSet rs;
         try {
            rs = session.execute(claim.bind(
                  claimTtl(invitation, accepted), accepted.toInstant(), invitee, code, UUID.fromString(invitation.getPlaceId())));
         }
         catch(DriverException e) {
            // a conditional write that fails can still commit afterwards, which would use the
            // invitation up with nothing granted, so try to undo this attempt. the unclaim matches
            // only its time. when Cassandra reported the failure, as a CAS write timeout or
            // CASWriteUnknown, the unclaim's Paxos round completes the claim's round or supersedes
            // it, so the claim ends up undone or never happens. when the driver gave up or lost the
            // connection, the claim may not have reached Cassandra yet, and can still commit after
            // the unclaim found nothing to undo
            try {
               unclaim(invitation, accepted);
            }
            catch(RuntimeException unclaimFailure) {
               logger.warn("Unable to undo an accept of invitation [{}] to place [{}] that failed, it may stay accepted with nothing granted", code, invitation.getPlaceId(), unclaimFailure);
               e.addSuppressed(unclaimFailure);
            }
            throw e;
         }
         return rs.wasApplied() ? accepted : null;
      }
   }

   @Override
   public boolean unclaim(Invitation invitation, Date claimed) {
      Preconditions.checkNotNull(invitation, "invitation is required");
      Preconditions.checkNotNull(invitation.getCode(), "code is required");
      Preconditions.checkNotNull(claimed, "claimed is required");

      try(Context timer = unclaimTimer.time()) {
         ResultSet rs = session.execute(unclaim.bind(
               claimTtl(invitation, new Date()), toUuid(invitation.getInviteeId()), StringUtils.lowerCase(invitation.getCode()), claimed.toInstant()));
         return rs.wasApplied();
      }
   }

   /**
    * The TTL for the cells a claim writes. Cells written without one would outlive the invitation,
    * which expires seven days after it was sent, and leave a fragment of it behind. This is the time
    * the invitation has left plus a margin, so that clock differences can't expire the claim first
    * and make an accepted invitation pending again for a moment. build() ignores the fragment the
    * margin leaves.
    */
   static int claimTtl(Invitation invitation, Date now) {
      long left = TTL;
      if(invitation.getCreated() != null) {
         left -= TimeUnit.MILLISECONDS.toSeconds(now.getTime() - invitation.getCreated().getTime());
      }
      return (int) (Math.max(0, Math.min(TTL, left)) + CLAIM_TTL_MARGIN);
   }

   private static UUID toUuid(String id) {
      return id == null ? null : UUID.fromString(id);
   }

   @Override
   public void reject(String code, String reason) {
      Preconditions.checkNotNull(code, "code is required");

      try(Context timer = rejectTimer.time()) {
         BoundStatement stmt = reject.bind()
            .setString(Column.code.name(), StringUtils.lowerCase(code))
            .setInstant(Column.rejected.name(), new Date().toInstant())
            .setString(Column.rejectReason.name(), reason);
         session.execute(stmt);
      }
   }

   @Override
   public Invitation find(String code) {
      Preconditions.checkNotNull(code, "code is required");

      try(Context timer = findTimer.time()) {
         BoundStatement stmt = select.bind()
            .setString(Column.code.name(), StringUtils.lowerCase(code));
         return build(session.execute(stmt).one());
      }
   }

   @Override
   public List<Invitation> pendingForInvitee(UUID inviteeId) {
      Preconditions.checkNotNull(inviteeId, "inviteeId is required");

      try(Context timer = pendingForInviteeTimer.time()) {
         BoundStatement stmt = selectCodesForPerson.bind()
            .setUuid(Column.inviteeId.name(), inviteeId);
         return listByIndex(stmt, (r) -> {
            return (r.isNull(Column.accepted.name())) && (r.isNull(Column.rejected.name()));
         });
      }
   }

   @Override
   public List<Invitation> listForPlace(UUID placeId) {
      Preconditions.checkNotNull(placeId, "placeId is required");

      try(Context timer = listForPlaceTimer.time()) {
         BoundStatement stmt = selectCodesForPlace.bind()
            .setUuid(Column.placeId.name(), placeId);
         return listByIndex(stmt, (r) -> { return true; });
      }
   }



   @Override
   public void cancel(Invitation invitation) {
      Preconditions.checkNotNull(invitation, "invitation is required");

      try(Context timer = cancelTimer.time()) {
         BatchStatementBuilder batch = BatchStatement.builder(DefaultBatchType.LOGGED);
         BoundStatement tblDel = delete.bind()
            .setString(Column.code.name(), invitation.getCode());
         batch.addStatement(tblDel);
         BoundStatement placeIdxDel = deletePlaceIdx.bind()
            .setString(Column.code.name(), invitation.getCode())
            .setUuid(Column.placeId.name(), UUID.fromString(invitation.getPlaceId()));
         batch.addStatement(placeIdxDel);
         if(invitation.getInviteeId() != null) {
            BoundStatement personIdxDel = deletePersonIdx.bind()
               .setString(Column.code.name(), invitation.getCode())
               .setUuid(Column.inviteeId.name(), UUID.fromString(invitation.getInviteeId()));
            batch.addStatement(personIdxDel);
         }
         session.execute(batch.build());
      }
   }

   private List<Invitation> listByIndex(Statement<?> idxStmt, Predicate<Row> filter) {
      final List<String> codes = new ArrayList<>();
      session.execute(idxStmt).forEach((r) -> { codes.add(r.getString(Column.code.name())); });
      if(codes.isEmpty()) {
         return Collections.emptyList();
      }
      // Build a select with IN clause using the 4.x QueryBuilder
      Statement<?> getInvites = selectFrom(TABLE)
            .columns(Column.names())
            .whereColumn(Column.code.name()).in(codes.stream().map(c -> literal(c)).collect(Collectors.toList()))
            .build()
            .setConsistencyLevel(DefaultConsistencyLevel.LOCAL_QUORUM);
      List<Invitation> invitations = new ArrayList<>(codes.size());
      session.execute(getInvites).forEach((r) -> {
         if(filter.test(r)) {
            Invitation invitation = build(r);
            if(invitation != null) {
               invitations.add(invitation);
            }
         }
      });
      return invitations;
   }

   private Invitation build(Row r) {
      // a row with no place is a fragment, not an invitation: cells that an accept or reject wrote
      // with no TTL, or with a longer one, outlive the invitation that expired or was cancelled
      if(r == null || r.isNull(Column.placeId.name())) {
         return null;
      }
      Invitation invitation = new Invitation();
      invitation.setAccepted(r.isNull(Column.accepted.name()) ? null : Date.from(r.getInstant(Column.accepted.name())));
      invitation.setCity(r.getString(Column.city.name()));
      invitation.setCode(r.getString(Column.code.name()));
      invitation.setCreated(r.isNull(Column.created.name()) ? null : Date.from(r.getInstant(Column.created.name())));
      invitation.setInvitationText(r.getString(Column.invitationText.name()));
      invitation.setInviteeEmail(r.getString(Column.inviteeEmail.name()));
      invitation.setInviteeFirstName(r.getString(Column.inviteeFirstName.name()));

      UUID inviteeId = r.getUuid(Column.inviteeId.name());
      invitation.setInviteeId(inviteeId == null ? null : inviteeId.toString());

      invitation.setInviteeLastName(r.getString(Column.inviteeLastName.name()));
      invitation.setInvitorFirstName(r.getString(Column.invitorFirstName.name()));
      invitation.setInvitorId(r.getUuid(Column.invitorId.name()).toString());
      invitation.setInvitorLastName(r.getString(Column.invitorLastName.name()));
      invitation.setPersonalizedGreeting(r.getString(Column.personalizedGreeting.name()));
      invitation.setPlaceId(r.getUuid(Column.placeId.name()).toString());
      invitation.setPlaceName(r.getString(Column.placeName.name()));
      invitation.setPlaceOwnerFirstName(r.getString(Column.placeOwnerFirstName.name()));
      invitation.setPlaceOwnerId(r.getUuid(Column.placeOwnerId.name()).toString());
      invitation.setPlaceOwnerLastName(r.getString(Column.placeOwnerLastName.name()));
      invitation.setRejected(r.isNull(Column.rejected.name()) ? null : Date.from(r.getInstant(Column.rejected.name())));
      invitation.setRejectReason(r.getString(Column.rejectReason.name()));
      invitation.setRelationship(r.getString(Column.relationship.name()));
      invitation.setStateProv(r.getString(Column.stateProv.name()));
      invitation.setStreetAddress1(r.getString(Column.streetAddress1.name()));
      invitation.setStreetAddress2(r.getString(Column.streetAddress2.name()));
      invitation.setZipCode(r.getString(Column.zipCode.name()));

      return invitation;
   }

   private String generateToken() {
      return TokenUtil.randomTokenString(tokenLength);
   }

}
