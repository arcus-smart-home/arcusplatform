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

import static com.datastax.oss.driver.api.querybuilder.QueryBuilder.literal;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.stream.Stream;

import org.apache.commons.lang3.StringUtils;
import org.eclipse.jdt.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.codahale.metrics.Counter;
import com.codahale.metrics.Timer;
import com.codahale.metrics.Timer.Context;
import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.DefaultConsistencyLevel;
import com.datastax.oss.driver.api.core.cql.AsyncResultSet;
import com.datastax.oss.driver.api.core.cql.BoundStatement;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.ResultSet;
import com.datastax.oss.driver.api.core.cql.Row;
import com.datastax.oss.driver.api.core.cql.Statement;
import com.datastax.oss.driver.api.querybuilder.QueryBuilder;
import com.datastax.oss.driver.api.querybuilder.update.UpdateStart;
import com.google.common.base.Objects;
import com.google.common.base.Optional;
import com.google.common.base.Preconditions;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.iris.Utils;
import com.iris.capability.key.NamespacedKey;
import com.iris.capability.registry.CapabilityRegistry;
import com.iris.core.dao.HubAttributesPersistenceFilter;
import com.iris.core.dao.HubDAO;
import com.iris.core.dao.cassandra.DeviceDAOImpl.NonEntityColumns;
import com.iris.core.dao.metrics.DaoMetrics;
import com.iris.device.attributes.AttributeKey;
import com.iris.device.attributes.AttributeMap;
import com.iris.device.model.AttributeDefinition;
import com.iris.device.model.CapabilityDefinition;
import com.iris.io.json.JSON;
import com.iris.messages.address.Address;
import com.iris.messages.capability.Capability;
import com.iris.messages.capability.HubAdvancedCapability;
import com.iris.messages.capability.HubCapability;
import com.iris.messages.capability.HubConnectionCapability;
import com.iris.messages.errors.NotFoundException;
import com.iris.messages.event.ModelChangedEvent;
import com.iris.messages.model.Hub;
import com.iris.messages.services.PlatformConstants;
import com.iris.platform.PagedResults;
import com.iris.platform.model.ModelEntity;
import com.iris.platform.partition.Partitioner;
import com.iris.platform.partition.PlatformPartition;
import com.iris.util.IrisAttributeLookup;
import com.iris.util.TypeMarker;


@Singleton
public class HubDAOImpl extends BaseCassandraCRUDDao<String, Hub> implements HubDAO {
   private static final Logger log = LoggerFactory.getLogger(HubDAOImpl.class);

   private static final Timer findByMacAddrTimer = DaoMetrics.readTimer(HubDAO.class, "findByMacAddr");
   private static final Timer findHubIdsByAccountTimer = DaoMetrics.readTimer(HubDAO.class, "findHubIdsByAccount");
   private static final Timer findHubForPlaceTimer = DaoMetrics.readTimer(HubDAO.class, "findHubForPlace");
   private static final Timer listHubsTimer = DaoMetrics.readTimer(HubDAO.class, "listHubs");
   private static final Timer streamByPartitionIdTimer = DaoMetrics.readTimer(HubDAO.class, "streamByPartitionId");
   private static final Timer updateAttributesTimer = DaoMetrics.updateTimer(HubDAO.class, "updateAttributes");
   private static final Timer connectedTimer = DaoMetrics.updateTimer(HubDAO.class, "connected");
   private static final Timer disconnectedTimer = DaoMetrics.updateTimer(HubDAO.class, "disconnected");
   private static final Timer findConnectionStateTimer = DaoMetrics.readTimer(HubDAO.class, "findConnectionState");
   private static final Timer updateConnectionStateTimer = DaoMetrics.updateTimer(HubDAO.class, "updateConnectionState");
   private static final Timer findHubModelTimer = DaoMetrics.readTimer(HubDAO.class, "findHubModel");
   private static final Timer findHubModelForPlaceTimer = DaoMetrics.readTimer(HubDAO.class, "findHubModelForPlace");
   private static final Counter hubUpdateAttributesFailure = DaoMetrics.counter(HubDAO.class, "update.attributes.failure");

   private static final String TABLE = "hub";
   private static final String HUB_MAC_INDEX_TABLE = "hub_macaddr";
   private static final String HUB_ACCOUNT_INDEX_TABLE = "hub_accountid";
   private static final String HUB_PLACE_INDEX_TABLE = "hub_placeid";

   static class Cols {
   	final static String MACADDR_0_7 = "macaddr_0_7";
   	final static String MACADDR = "macaddr";
   	final static String HUB_ID = "hubid";
   	final static String ACCOUNT_ID = "accountId";
   	final static String PLACE_ID = "placeid";
   }

   static class HubIdIndexColumns {
      final static String ID = "id";
      final static String HUB_MAC = "macAddress";
      final static String HUB_ACCOUNT_ID = "accountId";
   }

   static class HubEntityColumns {
      final static String ID = "id";
      final static String CREATED = "created";
      final static String MODIFIED = "modified";
      final static String TAGS = "tags";
      final static String STATE = "state";
      final static String ACCOUNT_ID = "accountId";
      final static String PLACE_ID = "placeId";
      final static String CAPS = "caps";
      final static String NAME = "name";
      final static String VENDOR = "vendor";
      final static String MODEL = "model";
      final static String SERIAL_NUM = "serialNum";
      final static String HARDWARE_VER = "hardwareVer";
      final static String MAC_ADDRESS = "macAddress";
      final static String MFG_INFO = "mfgInfo";
      final static String FIRMWARE_GROUP = "firmwareGroup";
      final static String OS_VER = "osVer";
      final static String AGENT_VER = "agentVer";
      final static String BOOTLOADER_VER = "bootloaderVer";
      final static String REGISTRATIONSTATE = "registrationState";
      final static String PARTITION_ID = "partitionId";
      final static String LAST_DEVICE_ADD_REMOVE = "lastDeviceAddRemove";
      final static String LAST_RESET = "lastReset";
   };

   private static final String[] COLUMN_ORDER = {
      HubEntityColumns.STATE,
      HubEntityColumns.ACCOUNT_ID,
      HubEntityColumns.PLACE_ID,
      HubEntityColumns.CAPS,
      HubEntityColumns.NAME,
      HubEntityColumns.VENDOR,
      HubEntityColumns.MODEL,
      HubEntityColumns.SERIAL_NUM,
      HubEntityColumns.HARDWARE_VER,
      HubEntityColumns.MAC_ADDRESS,
      HubEntityColumns.MFG_INFO,
      HubEntityColumns.FIRMWARE_GROUP,
      HubEntityColumns.OS_VER,
      HubEntityColumns.AGENT_VER,
      HubEntityColumns.BOOTLOADER_VER,
      HubEntityColumns.REGISTRATIONSTATE,
      HubEntityColumns.PARTITION_ID,
      HubEntityColumns.LAST_DEVICE_ADD_REMOVE,
      HubEntityColumns.LAST_RESET
   };

   private static final String ATTRIBUTES_COLUMN = "attributes";

   private PreparedStatement streamByPartition;
   private PreparedStatement insertMacAddrIdx;
   private PreparedStatement findIdByMacAddr;
   private PreparedStatement deleteMacAddrIdx;
   private PreparedStatement insertAccountIdx;
   private PreparedStatement findIdsByAccount;
   private PreparedStatement deleteAccountIdx;
   private PreparedStatement insertPlaceIdx;
   private PreparedStatement findIdForPlace;
   private PreparedStatement deletePlaceIdx;
   private PreparedStatement connected;
   private PreparedStatement disconnected;
   private PreparedStatement findAttributes;
   private PreparedStatement updateConnectionState;
   private PreparedStatement updateConnectionStateIfExists;
   private PreparedStatement connectedAsOf;
   private PreparedStatement connectedAsOfIfExists;

   private final PreparedStatement listPaged;

   private final Partitioner partitioner;
   private final CapabilityRegistry registry;

   private final HubAttributesPersistenceFilter filter = new HubAttributesPersistenceFilter();

   @Inject
   public HubDAOImpl(CqlSession session, Partitioner partitioner, CapabilityRegistry registry) {
      super(session, TABLE, COLUMN_ORDER);

      streamByPartition =
            CassandraQueryBuilder
               .select(TABLE)
               .addColumns(BASE_COLUMN_ORDER)
               .addColumns(COLUMN_ORDER)
               .addWhereColumnEquals("partitionId")
               .prepare(session);
      insertMacAddrIdx = prepareInsertMacAddrIdx();
      findIdByMacAddr  = prepareFindIdByMacaddr();
      deleteMacAddrIdx = prepareDeleteMacaddrIndex();
      insertAccountIdx = prepareInsertAccountIndex();
      findIdsByAccount = prepareFindIdsByAccount();
      deleteAccountIdx = prepareDeleteAccountIndex();
      insertPlaceIdx   = prepareInsertPlaceIndex();
      findIdForPlace   = prepareFindIdForPlace();
      deletePlaceIdx   = prepareDeletePlaceIndex();

      listPaged =
            CassandraQueryBuilder
               .select(TABLE)
               .addColumns(BASE_COLUMN_ORDER)
               .addColumns(COLUMN_ORDER)
               // TODO push this down into the query builder
               .where("token(" + HubEntityColumns.ID + ") >= token(?) LIMIT ?")
               .prepare(session);

      connected =
             CassandraQueryBuilder
                .update(TABLE)
                .addColumns(
                      HubEntityColumns.STATE,
                      String.format("%s['%s']", ATTRIBUTES_COLUMN, HubConnectionCapability.ATTR_STATE),
                      String.format("%s['%s']", ATTRIBUTES_COLUMN, HubConnectionCapability.ATTR_LASTCHANGE),
                      BaseEntityColumns.MODIFIED
                )
                .addWhereColumnEquals(HubEntityColumns.ID)
                .ifClause(HubEntityColumns.STATE + " = '" + HubCapability.STATE_DOWN + "'")
                .prepare(session);

      disconnected =
            CassandraQueryBuilder
               .update(TABLE)
               .addColumns(
                     HubEntityColumns.STATE,
                     String.format("%s['%s']", ATTRIBUTES_COLUMN, HubConnectionCapability.ATTR_STATE),
                     String.format("%s['%s']", ATTRIBUTES_COLUMN, HubConnectionCapability.ATTR_LASTCHANGE),
                     BaseEntityColumns.MODIFIED
               )
               .addWhereColumnEquals(HubEntityColumns.ID)
               .ifExists()
               .prepare(session);

      findAttributes =
            CassandraQueryBuilder
               .select(TABLE)
               .addColumns(ATTRIBUTES_COLUMN, HubEntityColumns.STATE)
               .addWhereColumnEquals(HubEntityColumns.ID)
               .prepare(session);

      updateConnectionState =
            CassandraQueryBuilder
               .update(TABLE)
               .addColumns(
                     String.format("%s['%s']", ATTRIBUTES_COLUMN, HubConnectionCapability.ATTR_STATE),
                     String.format("%s['%s']", ATTRIBUTES_COLUMN, HubConnectionCapability.ATTR_LASTCHANGE),
                     BaseEntityColumns.MODIFIED
               )
               .addWhereColumnEquals(HubEntityColumns.ID)
               .ifClause(String.format("%s['%s'] = ?", ATTRIBUTES_COLUMN, HubConnectionCapability.ATTR_LASTCHANGE))
               .prepare(session);

      updateConnectionStateIfExists =
            CassandraQueryBuilder
               .update(TABLE)
               .addColumns(
                     String.format("%s['%s']", ATTRIBUTES_COLUMN, HubConnectionCapability.ATTR_STATE),
                     String.format("%s['%s']", ATTRIBUTES_COLUMN, HubConnectionCapability.ATTR_LASTCHANGE),
                     BaseEntityColumns.MODIFIED
               )
               .addWhereColumnEquals(HubEntityColumns.ID)
               .ifExists()
               .prepare(session);

      connectedAsOf =
            CassandraQueryBuilder
               .update(TABLE)
               .addColumns(
                     HubEntityColumns.STATE,
                     String.format("%s['%s']", ATTRIBUTES_COLUMN, HubConnectionCapability.ATTR_STATE),
                     String.format("%s['%s']", ATTRIBUTES_COLUMN, HubConnectionCapability.ATTR_LASTCHANGE),
                     BaseEntityColumns.MODIFIED
               )
               .addWhereColumnEquals(HubEntityColumns.ID)
               .ifClause(String.format("%s['%s'] = ?", ATTRIBUTES_COLUMN, HubConnectionCapability.ATTR_LASTCHANGE))
               .prepare(session);

      connectedAsOfIfExists =
            CassandraQueryBuilder
               .update(TABLE)
               .addColumns(
                     HubEntityColumns.STATE,
                     String.format("%s['%s']", ATTRIBUTES_COLUMN, HubConnectionCapability.ATTR_STATE),
                     String.format("%s['%s']", ATTRIBUTES_COLUMN, HubConnectionCapability.ATTR_LASTCHANGE),
                     BaseEntityColumns.MODIFIED
               )
               .addWhereColumnEquals(HubEntityColumns.ID)
               .ifExists()
               .prepare(session);

      this.partitioner = partitioner;
      this.registry = registry;
   }

   @Override
   protected CassandraQueryBuilder selectNonEntityColumns(CassandraQueryBuilder queryBuilder) {
      queryBuilder.addColumns(ATTRIBUTES_COLUMN);
      return super.selectNonEntityColumns(queryBuilder);
   }

   @Override
   protected List<Statement<?>> prepareIndexInserts(String id, Hub entity) {
      List<Statement<?>> indexInserts = new ArrayList<>();
      addMacAddrIndexInsert(indexInserts, id, entity);
      addAccountIndexInsert(indexInserts, id, entity);
      addPlaceIndexInsert(indexInserts, id, entity);
      return indexInserts;
   }

   @Override
   protected List<Statement<?>> prepareIndexUpdates(Hub entity) {
      Hub currentHub = findById(entity.getId());
      List<Statement<?>> statements = new ArrayList<>();
      if (currentHub == null) {
         statements.addAll(prepareIndexInserts(entity.getId(), entity));
      }
      else {
         if (!StringUtils.equals(entity.getMac(), currentHub.getMac())) {
            addMacAddrIndexInsert(statements, entity.getId(), entity);
         }
         if (!Objects.equal(entity.getAccount(), currentHub.getAccount())) {
            addAccountIndexDelete(statements, currentHub);
            addAccountIndexInsert(statements, entity.getId(), entity);
         }
         if (!Objects.equal(entity.getPlace(), currentHub.getPlace())) {
            addPlaceIndexDelete(statements, currentHub);
            addPlaceIndexInsert(statements, entity.getId(), entity);
         }
      }
      return statements;
   }

   @Override
   protected List<Statement<?>> prepareIndexDeletes(Hub entity) {
      List<Statement<?>> indexDeletes = new ArrayList<>();
      addMacAddrIndexDelete(indexDeletes, entity);
      addAccountIndexDelete(indexDeletes, entity);
      addPlaceIndexDelete(indexDeletes, entity);
      return indexDeletes;
   }

   @Override
   protected List<Object> getValues(Hub entity) {
      List<Object> values = new LinkedList<Object>();
      values.add(entity.getState());
      values.add(entity.getAccount());
      values.add(entity.getPlace());
      values.add(entity.getCaps());
      values.add(entity.getName());
      values.add(entity.getVendor());
      values.add(entity.getModel());
      values.add(entity.getSerialNum());
      values.add(entity.getHardwarever());
      values.add(entity.getMac());
      values.add(entity.getMfgInfo());
      values.add(entity.getFirmwareGroup());
      values.add(entity.getOsver());
      values.add(entity.getAgentver());
      values.add(entity.getBootloaderVer());
      values.add(entity.getRegistrationState());
      UUID placeId = entity.getPlace();
      PlatformPartition partition =
            placeId == null ?
                  partitioner.getPartitionForHubId(entity.getId()) :
                  partitioner.getPartitionForPlaceId(placeId);
      values.add(partition.getId());
      values.add(entity.getLastDeviceAddRemove());
      values.add(entity.getLastReset());

      log.trace("Hub:Values = [{}]", values );
      return values;
   }

   @Override
   protected Hub createEntity() {
      return new Hub();
   }

   @Override
   protected void populateEntity(Row row, Hub entity) {
      entity.setState(row.getString(HubEntityColumns.STATE));
      entity.setAccount(row.getUuid(HubEntityColumns.ACCOUNT_ID));
      entity.setPlace(row.getUuid(HubEntityColumns.PLACE_ID));
      entity.setCaps(row.getSet(HubEntityColumns.CAPS, String.class));
      entity.setName(row.getString(HubEntityColumns.NAME));
      entity.setVendor(row.getString(HubEntityColumns.VENDOR));
      entity.setModel(row.getString(HubEntityColumns.MODEL));
      entity.setSerialNum(row.getString(HubEntityColumns.SERIAL_NUM));
      entity.setHardwarever(row.getString(HubEntityColumns.HARDWARE_VER));
      entity.setMac(row.getString(HubEntityColumns.MAC_ADDRESS));
      entity.setMfgInfo(row.getString(HubEntityColumns.MFG_INFO));
      entity.setFirmwareGroup(row.getString(HubEntityColumns.FIRMWARE_GROUP));
      entity.setOsver(row.getString(HubEntityColumns.OS_VER));
      entity.setAgentver(row.getString(HubEntityColumns.AGENT_VER));
      entity.setBootloaderVer(row.getString(HubEntityColumns.BOOTLOADER_VER));
      entity.setRegistrationState(row.getString(HubEntityColumns.REGISTRATIONSTATE));
      entity.setLastDeviceAddRemove(row.getUuid(HubEntityColumns.LAST_DEVICE_ADD_REMOVE));
      entity.setLastReset(row.getUuid(HubEntityColumns.LAST_RESET));

   }

   @Override
   protected String getIdFromRow(Row row) {
      return row.getString(BaseEntityColumns.ID);
   }

   @Override
   protected String nextId(Hub hub) {
      return hub.getId();
   }

   @Override
   public Hub findByMacAddr(String macAddr) {
      if(StringUtils.isBlank(macAddr)) {
         return null;
      }
      try(Context ctx = findByMacAddrTimer.time()) {
          String hubId = findIdByMacAddr(macAddr);
          return hubId == null ? null : findById(hubId);
      }
   }

   @Override
   public Set<String> findHubIdsByAccount(UUID accountId) {
      Set<String> hubIds = new HashSet<String>();
      if (accountId != null) {
         BoundStatement boundStatement = findIdsByAccount.bind(accountId);
         ResultSet resultSet;
         try(Context ctxt = findHubIdsByAccountTimer.time()) {
        	 resultSet = session.execute(boundStatement);
         }

         List<Row> rows = resultSet.all();
         for (Row row : rows) {
            hubIds.add(row.getString("hubid"));
         }
      }
      return hubIds;
   }

   @Override
   public Hub findHubForPlace(UUID placeId) {
      if(placeId == null) {
         return null;
      }
      BoundStatement boundStatement = findIdForPlace.bind(placeId);
      try(Context ctxt = findHubForPlaceTimer.time()) {
    	  Row row = session.execute(boundStatement).one();
    	  if(row == null) {
    		  return null;
    	  }
    	  return findById(row.getString("hubid"));
      }
   }

   /* (non-Javadoc)
    * @see com.iris.core.dao.HubDAO#listHubs(com.iris.core.dao.HubDAO.HubQuery)
    */
   @Override
   public PagedResults<Hub> listHubs(HubQuery query) {
      BoundStatement bs = listPaged.bind(Optional.fromNullable(query.getToken()).or(""), query.getLimit() + 1);
      try(Context ctxt = listHubsTimer.time()) {
         return doList(bs, query.getLimit());
      }
   }

   @Override
   public Stream<Hub> streamByPartitionId(int partitionId) {
      BoundStatement bs = streamByPartition.bind(partitionId);
      try(Context ctxt = streamByPartitionIdTimer.time()) {
         ResultSet rs = session.execute(bs);
         return stream(rs, (row) -> buildEntity(row));
      }
   }

   @Override
   public Map<String, Object> connected(String hubId) {
      Date ts = new Date();
      BoundStatement bs = connectionStateWrite(connected.bind(HubCapability.STATE_NORMAL, JSON.toJson(HubConnectionCapability.STATE_ONLINE), JSON.toJson(ts), ts.toInstant(), hubId));
      Address hubAddress = Address.hubService(hubId, HubCapability.NAMESPACE);
      try(Context ctx = connectedTimer.time()) {
         ResultSet rs = session.execute(bs);
         if(rs.wasApplied()) {
            return ImmutableMap.of(
                  HubCapability.ATTR_STATE, HubCapability.STATE_NORMAL,
                  HubConnectionCapability.ATTR_STATE, HubConnectionCapability.STATE_ONLINE,
                  HubConnectionCapability.ATTR_LASTCHANGE, ts
            );
         }
         else {
            Row row = rs.one();
            if(row.getColumnDefinitions().contains(HubEntityColumns.STATE)) {
               return ImmutableMap.of();
            }
            else {
               throw new NotFoundException(hubAddress);
            }
         }
      }
   }

   @Override
   public Map<String, String> findConnectionState(String hubId) {
      try(Context ctx = findConnectionStateTimer.time()) {
         // serial, so a conditional write from another instance is visible and the
         // caller's condition on lastchange isn't checked against a stale value
         Row row = session.execute(findAttributes.bind(hubId).setConsistencyLevel(DefaultConsistencyLevel.LOCAL_SERIAL)).one();
         if(row == null) {
            return ImmutableMap.of();
         }
         Map<String, String> state = new HashMap<>();
         String hubState = row.getString(HubEntityColumns.STATE);
         if(hubState != null) {
            // a column, not an attribute; as JSON to match the attributes
            state.put(HubCapability.ATTR_STATE, JSON.toJson(hubState));
         }
         Map<String, String> attributes = row.getMap(ATTRIBUTES_COLUMN, String.class, String.class);
         if(attributes == null) {
            return state;
         }
         for(String name: new String[] { HubConnectionCapability.ATTR_STATE, HubConnectionCapability.ATTR_LASTCHANGE }) {
            if(attributes.get(name) != null) {
               state.put(name, attributes.get(name));
            }
         }
         return state;
      }
   }

   @Override
   public Map<String, Object> disconnected(String hubId) {
      Date ts = new Date();
      BoundStatement bs = connectionStateWrite(disconnected.bind(HubCapability.STATE_DOWN, JSON.toJson(HubConnectionCapability.STATE_OFFLINE), JSON.toJson(ts), ts.toInstant(), hubId));
      try(Context ctx = disconnectedTimer.time()) {
         ResultSet rs = session.execute(bs);
         if( !rs.wasApplied() ) {
            throw new NotFoundException( Address.hubService(hubId, HubCapability.NAMESPACE) );
         }
      }
      return ImmutableMap.of(
            HubCapability.ATTR_STATE, HubCapability.STATE_DOWN,
            HubConnectionCapability.ATTR_STATE, HubConnectionCapability.STATE_OFFLINE,
            HubConnectionCapability.ATTR_LASTCHANGE, ts
      );
   }

   @Override
   public void updateAttributes(String hubId, Map<String, Object> attrs) {
      Preconditions.checkNotNull(hubId, "device cannot be null");

      Map<String, Object> filtered = filter.filter(attrs);
      Map<String, String> attributesAsStrings = new HashMap<>();

      // Build the update CQL dynamically since we need conditional null handling
      StringBuilder cql = new StringBuilder("UPDATE ").append(TABLE).append(" SET ");
      List<Object> values = new ArrayList<>();
      boolean first = true;

      for (Map.Entry<String, Object> entry : filtered.entrySet()) {
         if (entry.getValue() == null) {
            if (!first) cql.append(", ");
            cql.append(ATTRIBUTES_COLUMN).append("['").append(entry.getKey().replace("'", "''")).append("'] = null");
            first = false;
         } else {
            attributesAsStrings.put(entry.getKey(), JSON.toJson(entry.getValue()));
         }
      }

      if (!first) cql.append(", ");
      cql.append(ATTRIBUTES_COLUMN).append(" = ").append(ATTRIBUTES_COLUMN).append(" + ?");
      values.add(attributesAsStrings);
      first = false;

      cql.append(" WHERE ").append(BaseEntityColumns.ID).append(" = ?");
      values.add(hubId);

      Statement<?> updateStmt = session.prepare(cql.toString()).bind(values.toArray())
            .setConsistencyLevel(DefaultConsistencyLevel.LOCAL_QUORUM);

      final Context ctxt = updateAttributesTimer.time();
      CompletionStage<AsyncResultSet> future = session.executeAsync(updateStmt);
      future.whenComplete((result, throwable) -> {
         ctxt.stop();
         if (throwable != null) {
            hubUpdateAttributesFailure.inc();
         } else if (!result.wasApplied()) {
            hubUpdateAttributesFailure.inc();
         }
      });
   }

   @Override
   public boolean updateConnectionState(String hubId, String state, Object lastChange, String expectedLastChange) {
      Date ts = new Date();
      BoundStatement bs = connectionStateWrite(expectedLastChange != null
            ? updateConnectionState.bind(JSON.toJson(state), JSON.toJson(lastChange), ts.toInstant(), hubId, expectedLastChange)
            : updateConnectionStateIfExists.bind(JSON.toJson(state), JSON.toJson(lastChange), ts.toInstant(), hubId));
      try(Context ctx = updateConnectionStateTimer.time()) {
         return session.execute(bs).wasApplied();
      }
   }

   @Override
   public boolean connectedAsOf(String hubId, Object lastChange, String expectedLastChange) {
      Date ts = new Date();
      String online = JSON.toJson(HubConnectionCapability.STATE_ONLINE);
      BoundStatement bs = connectionStateWrite(expectedLastChange != null
            ? connectedAsOf.bind(HubCapability.STATE_NORMAL, online, JSON.toJson(lastChange), ts.toInstant(), hubId, expectedLastChange)
            : connectedAsOfIfExists.bind(HubCapability.STATE_NORMAL, online, JSON.toJson(lastChange), ts.toInstant(), hubId));
      try(Context ctx = updateConnectionStateTimer.time()) {
         return session.execute(bs).wasApplied();
      }
   }

   /**
    * Runs a conditional write of a hub's connection state at LOCAL_SERIAL, so the Paxos
    * round needs a quorum of this datacenter only, not of every datacenter.
    * <p>
    * Every other conditional write on the platform runs at the driver's default, SERIAL,
    * and should stay there: logins, passkeys, handoff tokens, id sequences and cluster
    * member claims rely on a value being claimed once across all datacenters. SERIAL
    * can't be served while too many replicas in the other datacenters are unreachable,
    * though, and a hub that connected during that time stayed marked offline until it
    * reconnected.
    * <p>
    * Hub connection state doesn't need the cross-datacenter guarantee. A hub has one
    * connection, so in practice one writer, and the state corrects itself on the next
    * heartbeat check or reconnect. Two datacenters racing on the same hub cost at worst
    * a stale flag until then. {@link #findConnectionState(String)} reads at LOCAL_SERIAL
    * for the same reason.
    * <p>
    * Driver statements are immutable: setSerialConsistencyLevel returns a new statement,
    * so execute the one this returns, not the one passed in.
    */
   private static BoundStatement connectionStateWrite(BoundStatement statement) {
      return statement.setSerialConsistencyLevel(DefaultConsistencyLevel.LOCAL_SERIAL);
   }

   @Override
   public ModelEntity findHubModel(String id) {
      try(Context ctxt = findHubModelTimer.time()) {
         BoundStatement boundStatement = findById.bind(id);
         Row r = session.execute(boundStatement).one();
         return toModel(r);
      }
   }

   @Override
   public ModelEntity findHubModelForPlace(UUID placeId) {
      if(placeId == null) {
         return null;
      }
      try(Context ctxt = findHubModelForPlaceTimer.time()) {
         BoundStatement boundStatement = findIdForPlace.bind(placeId);
         Row row = session.execute(boundStatement).one();
         if(row == null) {
            return null;
         }
         return findHubModel(row.getString("hubid"));
      }
   }

   private ModelEntity toModel(Row r) {
      if(r == null) {
         return null;
      }

      Map<String, Object> attributes = toAttributes(r);

      ModelEntity entity = new ModelEntity(attributes);
      entity.setCreated(r.isNull(BaseEntityColumns.CREATED) ? null : Date.from(r.getInstant(BaseEntityColumns.CREATED)));
      entity.setModified(r.isNull(BaseEntityColumns.MODIFIED) ? null : Date.from(r.getInstant(BaseEntityColumns.MODIFIED)));
      return entity;
   }

   private Map<String,Object> toAttributes(Row r) {
      Map<String, String> encoded = r.getMap(NonEntityColumns.ATTRIBUTES, String.class, String.class);
      AttributeMap attributes = AttributeMap.newMap();
      for(Map.Entry<String, String> entry: encoded.entrySet()) {
         AttributeKey<?> key = key(entry.getKey());
         if(key == null) {
            continue;
         }
         Object value = deserialize(key, entry.getValue());
         attributes.add(key.coerceToValue(value));
      }
      Map<String, Object> model = attributes.toMap();

      // base attributes
      String id = r.getString(HubEntityColumns.ID);
      Utils.setIf(Capability.ATTR_TYPE, HubCapability.NAMESPACE, model);
      Utils.setIf(Capability.ATTR_ID, id, model);
      Utils.setIf(Capability.ATTR_ADDRESS, Address.hubService(id, PlatformConstants.SERVICE_HUB).getRepresentation(), model);
      setOrDefault(Capability.ATTR_TAGS, r.getSet(BaseEntityColumns.TAGS, String.class), ImmutableSet.of(), model);
      setOrDefault(Capability.ATTR_CAPS, r.getSet(HubEntityColumns.CAPS, String.class), ImmutableSet.of(Capability.NAMESPACE, HubCapability.NAMESPACE), model);

      // hub attributes
      Utils.setIf(HubCapability.ATTR_ID, id, model);
      Utils.setIf(HubCapability.ATTR_ACCOUNT, Utils.coerceToString(r.getUuid(HubEntityColumns.ACCOUNT_ID)), model);
      Utils.setIf(HubCapability.ATTR_PLACE, Utils.coerceToString(r.getUuid(HubEntityColumns.PLACE_ID)), model);
      setOrDefault(HubCapability.ATTR_NAME, r.getString(HubEntityColumns.NAME), "My Hub", model);
      Utils.setIf(HubCapability.ATTR_VENDOR, r.getString(HubEntityColumns.VENDOR), model);
      Utils.setIf(HubCapability.ATTR_MODEL, r.getString(HubEntityColumns.MODEL), model);
      Utils.setIf(HubCapability.ATTR_STATE, r.getString(HubEntityColumns.STATE), model);
      Utils.setIf(HubCapability.ATTR_REGISTRATIONSTATE, r.getString(HubEntityColumns.REGISTRATIONSTATE), model);

      // hub advanced attributes
      Utils.setIf(HubAdvancedCapability.ATTR_MAC, r.getString(HubEntityColumns.MAC_ADDRESS), model);
      Utils.setIf(HubAdvancedCapability.ATTR_HARDWAREVER, r.getString(HubEntityColumns.HARDWARE_VER), model);
      Utils.setIf(HubAdvancedCapability.ATTR_OSVER, r.getString(HubEntityColumns.OS_VER), model);
      Utils.setIf(HubAdvancedCapability.ATTR_AGENTVER, r.getString(HubEntityColumns.AGENT_VER), model);
      Utils.setIf(HubAdvancedCapability.ATTR_SERIALNUM, r.getString(HubEntityColumns.SERIAL_NUM), model);
      Utils.setIf(HubAdvancedCapability.ATTR_MFGINFO, r.getString(HubEntityColumns.MFG_INFO), model);
      Utils.setIf(HubAdvancedCapability.ATTR_BOOTLOADERVER, r.getString(HubEntityColumns.BOOTLOADER_VER), model);
      Utils.setIf(HubAdvancedCapability.ATTR_FIRMWAREGROUP, r.getString(HubEntityColumns.FIRMWARE_GROUP), model);
      Utils.setIf(HubAdvancedCapability.ATTR_LASTRESET, Utils.coerceToString(r.getUuid(HubEntityColumns.LAST_RESET)), model);
      Utils.setIf(HubAdvancedCapability.ATTR_LASTDEVICEADDREMOVE, Utils.coerceToString(r.getUuid(HubEntityColumns.LAST_DEVICE_ADD_REMOVE)), model);

      return model;
   }

   // TODO: move to utils
   private <V> void setOrDefault(String key, V value, V defaultValue, Map<String, Object> model) {
      if(value == null) {
         model.put(key, defaultValue);
      }
      else {
         model.put(key, value);
      }
   }

   @Nullable
   private AttributeKey<?> key(String attributeName) {
      NamespacedKey name = NamespacedKey.parse(attributeName);
      CapabilityDefinition capability = registry.getCapabilityDefinitionByNamespace(name.getNamespace());
      if(capability == null) {
         if(IrisAttributeLookup.isDeprecatedNamespace(name.getNamespace())) {
            log.trace("Ignoring deprecated capability namespace [{}]", name.getNamespace());
         } else {
            log.warn("Unable to find capability namespace [{}]", name.getNamespace());
         }
         return null;
      }
      AttributeDefinition attribute = capability.getAttributes().get(name.getNamedRepresentation());
      if(attribute == null) {
         log.debug("Unable to find attribute [{}]", name.getNamedRepresentation());
         return null;
      }
      if(name.isInstanced()) {
         return attribute.getKey().instance(name.getInstance());
      }
      return attribute.getKey();
   }

   private Object deserialize(AttributeKey<?> key, String value) {
      if(value == null) {
         return null;
      }
      return JSON.fromJson(value, TypeMarker.wrap(key.getType()));
   }

   private PreparedStatement prepareInsertMacAddrIdx() {
   	return CassandraQueryBuilder.insert(HUB_MAC_INDEX_TABLE)
   					.addColumn(Cols.MACADDR_0_7)
   					.addColumn(Cols.MACADDR)
   					.addColumn(Cols.HUB_ID)
   					.prepare(session);
   }

   private PreparedStatement prepareFindIdByMacaddr() {
   	return CassandraQueryBuilder.select(HUB_MAC_INDEX_TABLE)
   					.addColumn(Cols.HUB_ID)
   					.addWhereColumnEquals(Cols.MACADDR_0_7)
   					.addWhereColumnEquals(Cols.MACADDR)
   					.prepare(session);
   }

   private PreparedStatement prepareDeleteMacaddrIndex() {
   	return CassandraQueryBuilder.delete(HUB_MAC_INDEX_TABLE)
   					.addWhereColumnEquals(Cols.MACADDR_0_7)
   					.addWhereColumnEquals(Cols.MACADDR)
   					.prepare(session);
   }

   private PreparedStatement prepareInsertAccountIndex() {
   	return CassandraQueryBuilder.insert(HUB_ACCOUNT_INDEX_TABLE)
   					.addColumn(Cols.ACCOUNT_ID)
   					.addColumn(Cols.HUB_ID)
   					.prepare(session);
   }

   private PreparedStatement prepareFindIdsByAccount() {
   	return CassandraQueryBuilder.select(HUB_ACCOUNT_INDEX_TABLE)
   					.addColumn(Cols.HUB_ID)
   					.addWhereColumnEquals(Cols.ACCOUNT_ID)
   					.prepare(session);
   }

   private PreparedStatement prepareDeleteAccountIndex() {
   	return CassandraQueryBuilder.delete(HUB_ACCOUNT_INDEX_TABLE)
   					.addWhereColumnEquals(Cols.HUB_ID)
   					.addWhereColumnEquals(Cols.ACCOUNT_ID)
   					.prepare(session);
   }

   private PreparedStatement prepareInsertPlaceIndex() {
   	return CassandraQueryBuilder.insert(HUB_PLACE_INDEX_TABLE)
   					.addColumn(Cols.PLACE_ID)
   					.addColumn(Cols.HUB_ID)
   					.prepare(session);
   }

   private PreparedStatement prepareFindIdForPlace() {
   	return CassandraQueryBuilder.select(HUB_PLACE_INDEX_TABLE)
   					.addColumn(Cols.HUB_ID)
   					.addWhereColumnEquals(Cols.PLACE_ID)
   					.prepare(session);
   }

   private PreparedStatement prepareDeletePlaceIndex() {
   	return CassandraQueryBuilder.delete(HUB_PLACE_INDEX_TABLE)
   					.addWhereColumnEquals(Cols.HUB_ID)
   					.addWhereColumnEquals(Cols.PLACE_ID)
   					.prepare(session);
   }

   private void addMacAddrIndexInsert(List<Statement<?>> statements, String id, Hub entity) {
      if(!StringUtils.isBlank(entity.getMac())) {
         ParsedMacAddr parsed = ParsedMacAddr.parse(entity.getMac());
         statements.add(insertMacAddrIdx.bind(parsed.macAddr_0_7, parsed.macAddr, id));
      }
   }

   private void addAccountIndexInsert(List<Statement<?>> statements, String id, Hub entity) {
      if (entity.getAccount() != null) {
         statements.add(insertAccountIdx.bind(entity.getAccount(), entity.getId()));
      }
   }

   private void addPlaceIndexInsert(List<Statement<?>> statements, String id, Hub entity) {
      if (entity.getPlace() != null) {
         statements.add(insertPlaceIdx.bind(entity.getPlace(), entity.getId()));
      }
   }

   private void addMacAddrIndexDelete(List<Statement<?>> statements, Hub entity) {
      if(!StringUtils.isBlank(entity.getMac())) {
         ParsedMacAddr parsed = ParsedMacAddr.parse(entity.getMac());
         statements.add(deleteMacAddrIdx.bind(parsed.macAddr_0_7, parsed.macAddr));
      }
   }

   private void addAccountIndexDelete(List<Statement<?>> statements, Hub entity) {
      if(entity.getAccount() != null) {
         statements.add(deleteAccountIdx.bind(entity.getId(), entity.getAccount()));
      }
   }

   private void addPlaceIndexDelete(List<Statement<?>> statements, Hub entity) {
      if(entity.getPlace() != null) {
         statements.add(deletePlaceIdx.bind(entity.getId(), entity.getPlace()));
      }
   }

   private String findIdByMacAddr(String macAddr) {
      ParsedMacAddr parsed = ParsedMacAddr.parse(macAddr);
      BoundStatement boundStatement = findIdByMacAddr.bind(parsed.macAddr_0_7, parsed.macAddr);
      Row row = session.execute(boundStatement).one();
      return row == null ? null : row.getString("hubId");
   }

   private static class ParsedMacAddr {
      String macAddr_0_7;
      String macAddr;

      static ParsedMacAddr parse(String macAddr) {
         ParsedMacAddr parsed = new ParsedMacAddr();

         parsed.macAddr = macAddr;

         if(parsed.macAddr.length() > 8) {
            parsed.macAddr_0_7 = parsed.macAddr.substring(0, 8);
         } else {
            parsed.macAddr_0_7 = parsed.macAddr;
         }
         return parsed;
      }
   }

}
