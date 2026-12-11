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

import static com.iris.core.dao.cassandra.CassandraWriteFailure.MAY_BE_WRITTEN;
import static com.iris.core.dao.cassandra.CassandraWriteFailure.NOT_WRITTEN;
import static com.iris.core.dao.cassandra.CassandraWriteFailure.UNCLEAR;
import static org.junit.Assert.assertEquals;

import java.net.InetSocketAddress;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import org.easymock.EasyMock;
import org.junit.Test;

import com.datastax.oss.driver.api.core.AllNodesFailedException;
import com.datastax.oss.driver.api.core.DefaultConsistencyLevel;
import com.datastax.oss.driver.api.core.DriverExecutionException;
import com.datastax.oss.driver.api.core.DriverTimeoutException;
import com.datastax.oss.driver.api.core.NoNodeAvailableException;
import com.datastax.oss.driver.api.core.RequestThrottlingException;
import com.datastax.oss.driver.api.core.connection.ClosedConnectionException;
import com.datastax.oss.driver.api.core.connection.HeartbeatException;
import com.datastax.oss.driver.api.core.metadata.Node;
import com.datastax.oss.driver.api.core.servererrors.CASWriteUnknownException;
import com.datastax.oss.driver.api.core.servererrors.DefaultWriteType;
import com.datastax.oss.driver.api.core.servererrors.InvalidQueryException;
import com.datastax.oss.driver.api.core.servererrors.OverloadedException;
import com.datastax.oss.driver.api.core.servererrors.ServerError;
import com.datastax.oss.driver.api.core.servererrors.UnavailableException;
import com.datastax.oss.driver.api.core.servererrors.WriteFailureException;
import com.datastax.oss.driver.api.core.servererrors.WriteTimeoutException;

/**
 * Callers leave an invitation used when a grant write may still land, so a failure is only
 * NOT_WRITTEN when it can't have written anything.
 */
public class CassandraWriteFailureTest {

   @Test
   public void testFailuresBeforeAnythingIsWritten() {
      assertEquals(NOT_WRITTEN, CassandraWriteFailure.of(new IllegalArgumentException("entity id must not be null")));
      assertEquals(NOT_WRITTEN, CassandraWriteFailure.of(new UnavailableException(null, DefaultConsistencyLevel.LOCAL_QUORUM, 2, 1)));
      assertEquals(NOT_WRITTEN, CassandraWriteFailure.of(new NoNodeAvailableException()));
      assertEquals(NOT_WRITTEN, CassandraWriteFailure.of(new RequestThrottlingException("too many requests")));
      assertEquals(NOT_WRITTEN, CassandraWriteFailure.of(new InvalidQueryException(null, "unconfigured table")));
   }

   @Test
   public void testFailuresThatMayStillBeWritten() {
      for(DefaultWriteType type : DefaultWriteType.values()) {
         assertEquals(type.name(), MAY_BE_WRITTEN, CassandraWriteFailure.of(new WriteTimeoutException(null, DefaultConsistencyLevel.LOCAL_QUORUM, 1, 2, type)));
      }
      assertEquals(MAY_BE_WRITTEN, CassandraWriteFailure.of(new WriteFailureException(null, DefaultConsistencyLevel.LOCAL_QUORUM, 1, 2, DefaultWriteType.BATCH, 1, Collections.emptyMap())));
      assertEquals(MAY_BE_WRITTEN, CassandraWriteFailure.of(new CASWriteUnknownException(null, DefaultConsistencyLevel.SERIAL, 1, 2)));
      assertEquals(MAY_BE_WRITTEN, CassandraWriteFailure.of(new DriverTimeoutException("Query timed out after PT12S")));
      assertEquals(MAY_BE_WRITTEN, CassandraWriteFailure.of(new ClosedConnectionException("Lost connection to remote peer")));
      assertEquals(MAY_BE_WRITTEN, CassandraWriteFailure.of(new HeartbeatException(new InetSocketAddress("127.0.0.1", 9042), "Heartbeat request failed", null)));
      assertEquals(MAY_BE_WRITTEN, CassandraWriteFailure.of(new DriverExecutionException(new DriverTimeoutException("Query timed out after PT12S"))));
   }

   @Test
   public void testFailuresThatDontSay() {
      assertEquals(UNCLEAR, CassandraWriteFailure.of(new ServerError(null, "unexpected")));
      assertEquals(UNCLEAR, CassandraWriteFailure.of(new OverloadedException(null)));
   }

   @Test
   public void testAllNodesFailedIsTheWorstOfWhatTheyAnswered() {
      Node first = EasyMock.createNiceMock(Node.class);
      Node second = EasyMock.createNiceMock(Node.class);
      EasyMock.replay(first, second);

      Map<Node, Throwable> refused = new LinkedHashMap<>();
      refused.put(first, new UnavailableException(null, DefaultConsistencyLevel.LOCAL_QUORUM, 2, 1));
      refused.put(second, new RequestThrottlingException("too many requests"));
      assertEquals(NOT_WRITTEN, CassandraWriteFailure.of(AllNodesFailedException.fromErrors(refused)));

      Map<Node, Throwable> unclear = new LinkedHashMap<>();
      unclear.put(first, new UnavailableException(null, DefaultConsistencyLevel.LOCAL_QUORUM, 2, 1));
      unclear.put(second, new ServerError(null, "unexpected"));
      assertEquals(UNCLEAR, CassandraWriteFailure.of(AllNodesFailedException.fromErrors(unclear)));

      Map<Node, Throwable> timedOut = new LinkedHashMap<>();
      timedOut.put(first, new ServerError(null, "unexpected"));
      timedOut.put(second, new ClosedConnectionException("Lost connection to remote peer"));
      assertEquals(MAY_BE_WRITTEN, CassandraWriteFailure.of(AllNodesFailedException.fromErrors(timedOut)));
   }
}
