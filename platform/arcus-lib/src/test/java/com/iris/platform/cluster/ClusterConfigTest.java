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

import java.util.Properties;

import org.junit.Test;

import com.google.inject.Guice;
import com.google.inject.name.Names;

/**
 * The ZooKeeper connection settings as Guice injects them, the way the
 * bootstrap binds configuration: from properties bound by name.
 */
public class ClusterConfigTest {

   @Test
   public void defaultsWithNothingConfigured() {
      ClusterConfig config = Guice.createInjector().getInstance(ClusterConfig.class);
      assertEquals("zookeeper.eyeris:2181", config.getClusterZkHost());
      assertEquals(15000, config.getClusterZkTimeout());
      assertEquals("/arcus/", config.getClusterZkPathPrefix());
   }

   @Test
   public void propertiesOverrideTheDefaults() {
      Properties properties = new Properties();
      properties.setProperty("cluster.zk.host", "zk1:2181,zk2:2181,zk3:2181");
      properties.setProperty("cluster.zk.timeout", "30000");
      properties.setProperty("cluster.zk.pathPrefix", "/dc2");
      ClusterConfig config =
            Guice.createInjector(binder -> Names.bindProperties(binder, properties))
               .getInstance(ClusterConfig.class);
      assertEquals("zk1:2181,zk2:2181,zk3:2181", config.getClusterZkHost());
      assertEquals(30000, config.getClusterZkTimeout());
      assertEquals("/dc2/", config.getClusterZkPathPrefix());
   }
}
