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
package com.iris.core.dao.cassandra;

import static com.datastax.oss.driver.api.querybuilder.QueryBuilder.deleteFrom;
import static com.datastax.oss.driver.api.querybuilder.QueryBuilder.literal;
import static org.junit.Assert.assertEquals;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import org.easymock.EasyMock;
import org.junit.Before;
import org.junit.Test;

import com.datastax.oss.driver.api.core.cql.Row;
import com.datastax.oss.driver.api.querybuilder.term.Term;
import com.iris.core.dao.cassandra.RecordingCqlSession.Bound;

/**
 * Removing every grant of a person, or every grant at a place, reads the grants first and then deletes
 * what it read.  Driver 4 renders an empty IN with no list at all, which Cassandra refuses, so a person
 * or place with no grants must not get one.  A person's grants are deleted row by row from both tables,
 * so the two tables never disagree about a grant written since the read.
 */
public class AuthorizationGrantDAOImplTest {
   private static final String FIND_FOR_ENTITY = "SELECT placeId, entityId, accountId, accountOwner, permissions, placeName FROM authorization_grant WHERE entityId = ?";
   private static final String FIND_FOR_PLACE = "SELECT placeId, entityId, accountId, accountOwner, permissions, placeName FROM authorization_grant_by_place WHERE placeId = ?";
   private static final String DELETE_GRANT = "DELETE FROM authorization_grant WHERE entityId = ? AND placeId = ?";
   private static final String DELETE_GRANT_BY_PLACE = "DELETE FROM authorization_grant_by_place WHERE entityId = ? AND placeId = ?";
   private static final String DELETE_PLACE = "DELETE FROM authorization_grant_by_place WHERE placeId = ?";

   private RecordingCqlSession cassandra;
   private AuthorizationGrantDAOImpl dao;
   private final UUID person = UUID.randomUUID();
   private final UUID otherPerson = UUID.randomUUID();
   private final UUID placeA = UUID.randomUUID();
   private final UUID placeB = UUID.randomUUID();

   @Before
   public void setUp() {
      // refuses an empty IN as Cassandra does
      cassandra = new RecordingCqlSession();
      dao = new AuthorizationGrantDAOImpl(cassandra.session);
   }

   @Test
   public void testTheDriverRendersAnEmptyInWithNoList() {
      // why the DAO checks: driver 3 rendered IN (), driver 4 renders nothing
      String cql = deleteFrom("authorization_grant_by_place")
            .whereColumn("placeId").in(Collections.<Term>emptyList())
            .whereColumn("entityId").isEqualTo(literal(person))
            .asCql();
      assertEquals("DELETE FROM authorization_grant_by_place WHERE placeid IN  AND entityid=" + person, cql);
   }

   @Test
   public void testRemovingTheGrantsOfAPersonWithNoneDeletesNothing() {
      // a login with no places, or an account owner whose places were all just deleted
      dao.removeGrantsForEntity(person);

      assertEquals(Arrays.asList(
            Arrays.asList(FIND_FOR_ENTITY + " [" + person + "]")
      ), executed());
   }

   @Test
   public void testRemovingTheGrantsOfAPersonDeletesEachGrantReadFromBothTables() {
      cassandra.results = bound -> RecordingCqlSession.result(true,
            bound.query.equals(FIND_FOR_ENTITY) ? Arrays.asList(row(person, placeA), row(person, placeB)) : Collections.<Row>emptyList());

      dao.removeGrantsForEntity(person);

      // and not the whole authorization_grant partition, which would also take a grant written since
      // the read from that table only
      assertEquals(Arrays.asList(
            Arrays.asList(FIND_FOR_ENTITY + " [" + person + "]"),
            Arrays.asList(
                  DELETE_GRANT + " [" + person + ", " + placeA + "]",
                  DELETE_GRANT_BY_PLACE + " [" + person + ", " + placeA + "]",
                  DELETE_GRANT + " [" + person + ", " + placeB + "]",
                  DELETE_GRANT_BY_PLACE + " [" + person + ", " + placeB + "]")
      ), executed());
   }

   @Test
   public void testRemovingThePlaceGrantsOfAPlaceWithNoneDeletesItsPartitionOnly() {
      dao.removeForPlace(placeA);

      assertEquals(Arrays.asList(
            Arrays.asList(FIND_FOR_PLACE + " [" + placeA + "]"),
            Arrays.asList(DELETE_PLACE + " [" + placeA + "]")
      ), executed());
   }

   @Test
   public void testRemovingThePlaceGrantsOfAPlaceDeletesEachPersonsRowForIt() {
      cassandra.results = bound -> RecordingCqlSession.result(true,
            bound.query.equals(FIND_FOR_PLACE) ? Arrays.asList(row(person, placeA), row(otherPerson, placeA)) : Collections.<Row>emptyList());

      dao.removeForPlace(placeA);

      assertEquals(Arrays.asList(
            Arrays.asList(FIND_FOR_PLACE + " [" + placeA + "]"),
            Arrays.asList(
                  "DELETE FROM authorization_grant WHERE entityid IN (" + person + "," + otherPerson + ") AND placeid=" + placeA + " []",
                  DELETE_PLACE + " [" + placeA + "]")
      ), executed());
   }

   private List<List<String>> executed() {
      List<List<String>> executed = new ArrayList<>();
      for (List<Bound> statements : cassandra.executed) {
         executed.add(statements.stream().map(Bound::toString).collect(Collectors.toList()));
      }
      return executed;
   }

   private static Row row(UUID entityId, UUID placeId) {
      Row row = EasyMock.createNiceMock(Row.class);
      EasyMock.expect(row.getUuid("entityId")).andReturn(entityId).anyTimes();
      EasyMock.expect(row.getUuid("placeId")).andReturn(placeId).anyTimes();
      EasyMock.expect(row.getUuid("accountId")).andReturn(UUID.randomUUID()).anyTimes();
      EasyMock.expect(row.getSet("permissions", String.class)).andReturn(Collections.singleton("*:*:*")).anyTimes();
      EasyMock.replay(row);
      return row;
   }
}
