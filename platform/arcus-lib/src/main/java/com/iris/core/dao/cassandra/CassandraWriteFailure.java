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

import java.util.List;

import com.datastax.oss.driver.api.core.AllNodesFailedException;
import com.datastax.oss.driver.api.core.DriverException;
import com.datastax.oss.driver.api.core.DriverExecutionException;
import com.datastax.oss.driver.api.core.DriverTimeoutException;
import com.datastax.oss.driver.api.core.NoNodeAvailableException;
import com.datastax.oss.driver.api.core.RequestThrottlingException;
import com.datastax.oss.driver.api.core.connection.ClosedConnectionException;
import com.datastax.oss.driver.api.core.connection.HeartbeatException;
import com.datastax.oss.driver.api.core.servererrors.CASWriteUnknownException;
import com.datastax.oss.driver.api.core.servererrors.QueryValidationException;
import com.datastax.oss.driver.api.core.servererrors.UnavailableException;
import com.datastax.oss.driver.api.core.servererrors.WriteFailureException;
import com.datastax.oss.driver.api.core.servererrors.WriteTimeoutException;

/**
 * What a write that threw may have left behind, judged from the exception alone. In order of how
 * much is left unknown.
 */
public enum CassandraWriteFailure {
   /**
    * It wasn't written and won't be: the request never reached a replica, or the coordinator
    * refused it before writing anything. A failure that isn't the driver's, such as a check before
    * the statement, is taken as this too.
    */
   NOT_WRITTEN,
   /**
    * The exception doesn't say, and nothing suggests the write is still in flight, so a read can
    * tell.
    */
   UNCLEAR,
   /**
    * It may have been written, or may be written later, so reading it back now can't rule it out.
    * A logged batch that timed out is in the batchlog and will be replayed, replicas that failed
    * can sit beside replicas that applied it, and a request the client gave up on, or lost the
    * connection for, may still be on its way.
    */
   MAY_BE_WRITTEN;

   public static CassandraWriteFailure of(Throwable error) {
      if(error instanceof DriverExecutionException && error.getCause() != null) {
         return of(error.getCause());
      }
      if(!(error instanceof DriverException)) {
         return NOT_WRITTEN;
      }
      if(error instanceof NoNodeAvailableException) {
         return NOT_WRITTEN;
      }
      if(error instanceof AllNodesFailedException) {
         // the worst of what the nodes it tried answered
         CassandraWriteFailure worst = NOT_WRITTEN;
         for(List<Throwable> errors : ((AllNodesFailedException) error).getAllErrors().values()) {
            for(Throwable nodeError : errors) {
               CassandraWriteFailure failure = of(nodeError);
               if(failure.ordinal() > worst.ordinal()) {
                  worst = failure;
               }
            }
         }
         return worst;
      }
      if(
            error instanceof UnavailableException ||
            error instanceof RequestThrottlingException ||
            error instanceof QueryValidationException
      ) {
         return NOT_WRITTEN;
      }
      if(
            error instanceof WriteTimeoutException ||
            error instanceof WriteFailureException ||
            error instanceof CASWriteUnknownException ||
            error instanceof DriverTimeoutException ||
            error instanceof ClosedConnectionException ||
            error instanceof HeartbeatException
      ) {
         return MAY_BE_WRITTEN;
      }
      return UNCLEAR;
   }
}
