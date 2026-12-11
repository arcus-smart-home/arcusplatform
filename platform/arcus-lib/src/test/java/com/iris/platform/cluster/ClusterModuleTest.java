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
package com.iris.platform.cluster;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Properties;
import java.util.stream.Collectors;

import org.junit.Test;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.inject.Binding;
import com.google.inject.Guice;
import com.google.inject.Key;
import com.google.inject.name.Names;
import com.google.inject.spi.Element;
import com.google.inject.spi.Elements;
import com.google.inject.spi.LinkedKeyBinding;
import com.google.inject.spi.Message;
import com.iris.bootstrap.Bootstrap;
import com.iris.platform.cluster.cassandra.CassandraClusterServiceDao;
import com.iris.platform.cluster.zookeeper.ZookeeperClusterServiceDao;

/**
 * Reads the bindings ClusterModule records rather than building an injector,
 * so no Cassandra or ZooKeeper is needed.
 */
public class ClusterModuleTest {

   @Test
   public void unsetUsesZookeeper() throws Exception {
      // As Guice leaves it when cluster.service.dao is not configured.
      ClusterModule module = new ClusterModule();
      assertEquals(ZookeeperClusterServiceDao.class, daoBoundBy(module));
      assertEquals(ImmutableList.of(), errors(module));
   }

   @Test
   public void zookeeper() throws Exception {
      ClusterModule module = module("zookeeper");
      assertEquals(ZookeeperClusterServiceDao.class, daoBoundBy(module));
      assertEquals(ImmutableList.of(), errors(module));
   }

   @Test
   public void cassandra() throws Exception {
      ClusterModule module = module("cassandra");
      assertEquals(CassandraClusterServiceDao.class, daoBoundBy(module));
      assertEquals(ImmutableList.of(), errors(module));
   }

   @Test
   public void unknownStopsStartup() throws Exception {
      assertEquals(
            ImmutableList.of("cluster.service.dao is 'etcd': set it to zookeeper or cassandra"),
            errors(module("etcd")));
   }

   @Test
   public void oldDefaultSentinelStopsStartup() throws Exception {
      // "default" stood for unset back when unset meant Cassandra.
      assertEquals(
            ImmutableList.of("cluster.service.dao is 'default': set it to zookeeper or cassandra"),
            errors(module("default")));
   }

   @Test
   public void fromTheEnvironment() throws Exception {
      // As the bootstrap sets it up: CLUSTER_SERVICE_DAO becomes
      // cluster.service.dao, and the module's fields are injected from it.
      Properties properties = new Properties();
      Bootstrap.mergeEnvironment(properties, ImmutableMap.of("CLUSTER_SERVICE_DAO", "cassandra"));
      ClusterModule module = new ClusterModule();
      Guice.createInjector(binder -> Names.bindProperties(binder, properties)).injectMembers(module);
      assertEquals(CassandraClusterServiceDao.class, daoBoundBy(module));
      assertEquals(ImmutableList.of(), errors(module));
   }

   private static ClusterModule module(String dao) throws Exception {
      ClusterModule module = new ClusterModule();
      Field field = ClusterModule.class.getDeclaredField("clusterServiceDao");
      field.setAccessible(true);
      field.set(module, dao);
      return module;
   }

   private static Class<?> daoBoundBy(ClusterModule module) {
      Key<ClusterServiceDao> key = Key.get(ClusterServiceDao.class);
      for (Element element : Elements.getElements(module)) {
         if (element instanceof Binding && key.equals(((Binding<?>) element).getKey())) {
            return ((LinkedKeyBinding<?>) element).getLinkedKey().getTypeLiteral().getRawType();
         }
      }
      fail("ClusterModule bound no ClusterServiceDao");
      return null;
   }

   private static List<String> errors(ClusterModule module) {
      return Elements.getElements(module).stream()
            .filter(Message.class::isInstance)
            .map(element -> ((Message) element).getMessage())
            .collect(Collectors.toList());
   }
}
