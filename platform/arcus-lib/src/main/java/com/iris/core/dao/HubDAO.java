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
package com.iris.core.dao;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import com.iris.messages.errors.NotFoundException;
import com.iris.messages.event.ModelChangedEvent;
import com.iris.messages.model.Hub;
import com.iris.platform.PagedQuery;
import com.iris.platform.PagedResults;
import com.iris.platform.model.ModelEntity;
import com.iris.platform.partition.PlatformPartition;

public interface HubDAO extends CRUDDao<String, Hub> {

   default PagedResults<Hub> listHubs(int limit) {
      HubQuery query = new HubQuery();
      query.setLimit(limit);
      return listHubs(query);
   }

   PagedResults<Hub> listHubs(HubQuery query);

	Hub findByMacAddr(String macAddr);

	Hub findHubForPlace(UUID placeId);

	Set<String> findHubIdsByAccount(UUID accountId);
	
	/**
	 * Sets the hubs state to NORMAL 
	 * IF the hub exists and hub:state == DOWN
	 *  hub:state DOWN
	 *  hubconn:state ONLINE
	 *  hubconn:lastChanged now()
	 *  
	 * If it is not DOWN this will be a no-op.
	 * 
	 * @param hubId
	 * @return The values set on the hub record if they are updated, an empty map otherwise.
	 * @throws NotFoundException if there is no record of the hub
	 */
	Map<String, Object> connected(String hubId) throws NotFoundException;

	/**
	 * The stored hubconn:state and hubconn:lastchange exactly as persisted (JSON text),
	 * keyed by attribute name, for use with {@link #updateConnectionState}. Read at serial
	 * consistency, so it reflects conditional writes from other instances. Empty if the
	 * hub doesn't exist or has no connection state.
	 * <p>
	 * Also holds hub:state, as JSON text like the others, from the same read: it's written
	 * together with the connection state (NORMAL/ONLINE, DOWN/OFFLINE), and a caller that
	 * repairs one needs to see the other.
	 */
	Map<String, String> findConnectionState(String hubId);

	/**
	 * Sets
	 *  hub:state DOWN
	 *  hubconn:state OFFLINE
	 *  hubconn:lastChanged now()
	 * IF the hub exists
	 * Returns the values set 
	 * @param hubId
	 * @throws NotFoundException if there is no record of the hub
	 */
	Map<String, Object> disconnected(String hubId) throws NotFoundException;

	/**
	 * Returns a stream of Hub objects, the entries in this stream may be loaded
	 * lazily as the stream is processed.
	 * @param partitionId
	 * @return
	 */
	Stream<Hub> streamByPartitionId(int partitionId);

	/**
	 * This method should be implemented as an async fire and forget method.
	 *
	 * @param hubId
	 * @param attrs
	 */
	void updateAttributes(String hubId, Map<String, Object> attrs);

	/**
	 * Sets hubconn:state and hubconn:lastchange IF the stored hubconn:lastchange still
	 * equals expectedLastChange (or the hub exists, when expectedLastChange is null).
	 * Lets writers on different partitions or instances apply connection changes in
	 * order: read with {@link #findConnectionState(String)}, compare, then write.
	 *
	 * @param expectedLastChange the stored hubconn:lastchange as returned by findConnectionState, or null if none
	 * @return true if the write was applied
	 */
	boolean updateConnectionState(String hubId, String state, Object lastChange, String expectedLastChange);

	/**
	 * Sets
	 *  hub:state NORMAL
	 *  hubconn:state ONLINE
	 *  hubconn:lastchange lastChange
	 * in one write, under the same condition as {@link #updateConnectionState}. Unlike
	 * {@link #connected(String)} it is ordered by hubconn:lastchange, so it doesn't replace
	 * a connection state written since the caller's read.
	 *
	 * @param expectedLastChange the stored hubconn:lastchange as returned by findConnectionState, or null if none
	 * @return true if the write was applied
	 */
	boolean connectedAsOf(String hubId, Object lastChange, String expectedLastChange);

	ModelEntity findHubModelForPlace(UUID placeId);
	ModelEntity findHubModel(String id);

	default Stream<Hub> streamByPartition(PlatformPartition partition) { return streamByPartitionId(partition.getId()); }

	public static class HubQuery extends PagedQuery {

	}
}

