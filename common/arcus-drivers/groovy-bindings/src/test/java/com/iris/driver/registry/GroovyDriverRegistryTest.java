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
package com.iris.driver.registry;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.fail;

import java.io.File;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.codahale.metrics.Gauge;
import com.iris.driver.DeviceDriver;
import com.iris.driver.service.DriverConfig;
import com.iris.driver.service.registry.DriverScriptInfo;
import com.iris.messages.model.DriverId;
import com.iris.metrics.IrisMetrics;

public class GroovyDriverRegistryTest {
   private static final String[] GAUGES = { "registered", "compiled", "lightweight" };

   // Only the first registry in a JVM gets its gauges registered, so every test shares one.
   private static CountingRegistry registry;
   private static DriverConfig config;

   @BeforeClass
   public static void createRegistry() {
      config = new DriverConfig();
      config.setDriverDirectory(new File(System.getProperty("java.io.tmpdir")).getAbsolutePath());
      registry = new CountingRegistry(config);
   }

   @Before
   public void reset() {
      registry.invalidate();
      registry.loads = 0;
   }

   @Test
   public void testGaugesDoNotLoadDrivers() {
      for(boolean lazy: new boolean[] { false, true }) {
         config.setLazyLoading(lazy);
         for(String name: GAUGES) {
            assertEquals(name, 0, sample(name));
         }
      }
      assertEquals(0, registry.loads);
   }

   @Test
   public void testGaugesDoNotRetryFailedLoad() {
      config.setLazyLoading(false);
      try {
         registry.start();
         fail("the load should have failed");
      }
      catch(IllegalStateException expected) {
      }
      assertEquals(1, registry.loads);

      for(String name: GAUGES) {
         assertEquals(name, 0, sample(name));
      }
      assertEquals(1, registry.loads);
   }

   private static int sample(String name) {
      Gauge<?> gauge = IrisMetrics.registry().getGauges().get("drivers.registry." + name);
      assertNotNull("no gauge named " + name, gauge);
      return (Integer) gauge.getValue();
   }

   private static class CountingRegistry extends GroovyDriverRegistry {
      int loads = 0;

      CountingRegistry(DriverConfig config) {
         super(config, null);
      }

      @Override
      protected void invalidate() {
         super.invalidate();
      }

      @Override
      protected Map<DriverId, DeviceDriver> getScriptedDrivers(File driverDir, List<DriverScriptInfo> driversInfo) {
         loads++;
         throw new IllegalStateException("simulated load failure");
      }
   }
}
