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
/**
 * 
 */
package com.iris.platform.cluster;

import java.time.Clock;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;

import com.google.inject.Inject;
import com.google.inject.Provides;
import com.google.inject.Singleton;
import com.google.inject.TypeLiteral;
import com.google.inject.multibindings.OptionalBinder;
import com.google.inject.name.Named;
import com.iris.bootstrap.guice.AbstractIrisModule;
import com.iris.core.dao.cassandra.CassandraModule;
import com.iris.platform.cluster.cassandra.CassandraClusterServiceDao;
import com.iris.platform.cluster.zookeeper.ZookeeperClusterServiceDao;
import com.iris.util.ThreadPoolBuilder;
import com.iris.bootstrap.annotations.Modules;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 
 */
@Modules(include = { CassandraModule.class })
public class ClusterModule extends AbstractIrisModule {
   private static final Logger logger = LoggerFactory.getLogger(ClusterModule.class);

   // Where each instance claims its member id: zookeeper, which the deployment
   // runs, or cassandra. Not null: a switch on a null String throws before
   // reaching its default.
   @Inject(optional = true) @Named("cluster.service.dao")
   private String clusterServiceDao = "zookeeper";

   @Override
   protected void configure() {
      // TODO move Clock to a more generic module
      bind(Clock.class).toInstance(Clock.systemUTC());
      bind(ClusterService.class).asEagerSingleton();

      switch (clusterServiceDao) {
         case "zookeeper":
            logger.info("using zookeeper for cluster registration");
            bind(ClusterServiceDao.class).to(ZookeeperClusterServiceDao.class);
            break;
         case "cassandra":
            logger.info("using cassandra for cluster registration");
            bind(ClusterServiceDao.class).to(CassandraClusterServiceDao.class);
            break;
         default:
            // Any other value used to mean Cassandra, the old default. The two
            // backends don't see each other's claims, so an instance on a
            // backend nobody chose can take a member id another instance
            // holds and consume the same partitions. Stop startup instead.
            // Binding one keeps the error from being buried under a missing
            // binding.
            addError("cluster.service.dao is '%s': set it to zookeeper or cassandra", clusterServiceDao);
            bind(ClusterServiceDao.class).to(ZookeeperClusterServiceDao.class);
            break;
      }
      OptionalBinder.newOptionalBinder(binder(), new TypeLiteral<Set<ClusterServiceListener>>() {});
   }

   @Provides @Named(ClusterService.NAME_EXECUTOR) @Singleton
   public ScheduledExecutorService clusterServiceHeartbeatExecutor() {
      return ThreadPoolBuilder.newSingleThreadedScheduler("cluster-heartbeat-executor");
   }
}

