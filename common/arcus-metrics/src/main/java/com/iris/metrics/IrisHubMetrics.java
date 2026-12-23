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
package com.iris.metrics;

import java.util.Set;
import java.util.concurrent.TimeUnit;

public final class IrisHubMetrics {
   public static final long HUB_METRIC_FAST_PERIOD_NS = TimeUnit.MINUTES.toNanos(15);
   public static final long HUB_METRIC_MEDIUM_PERIOD_NS = TimeUnit.HOURS.toNanos(1);
   public static final long HUB_METRIC_SLOW_PERIOD_NS = TimeUnit.DAYS.toNanos(1);

   // The aggregated metrics a hub reports, by reporting period. The agent's
   // MetricsHandler registers them under these names and the hub bridge keeps one
   // histogram per name across all hubs, so it takes no other names. A new one
   // has to be added to the set for its period as well. Hubs in the field send
   // these names, so the values don't change.
   public static final String HUB_METRIC_MEM_FREE = "hub.system.mem.free";
   public static final String HUB_METRIC_LOAD_15MIN = "hub.system.load.15min";
   public static final String HUB_METRIC_CPU_USER = "hub.system.cpu.user";
   public static final String HUB_METRIC_CPU_SYSTEM = "hub.system.cpu.system";
   public static final String HUB_METRIC_CPU_IOWAIT = "hub.system.cpu.iowait";
   public static final String HUB_METRIC_CPU_IDLE = "hub.system.cpu.idle";
   public static final String HUB_METRIC_NET_PRI_INERR = "hub.system.net.pri.inerr";
   public static final String HUB_METRIC_NET_PRI_OUTERR = "hub.system.net.pri.outerr";
   public static final String HUB_METRIC_DISK_DATA_FREE = "hub.system.disk.data.free";

   public static final Set<String> HUB_METRIC_FAST_NAMES = Set.of(
      HUB_METRIC_MEM_FREE,
      HUB_METRIC_LOAD_15MIN,
      HUB_METRIC_CPU_USER,
      HUB_METRIC_CPU_SYSTEM,
      HUB_METRIC_CPU_IOWAIT,
      HUB_METRIC_CPU_IDLE
   );

   public static final Set<String> HUB_METRIC_MEDIUM_NAMES = Set.of(
      HUB_METRIC_NET_PRI_INERR,
      HUB_METRIC_NET_PRI_OUTERR
   );

   public static final Set<String> HUB_METRIC_SLOW_NAMES = Set.of(
      HUB_METRIC_DISK_DATA_FREE
   );
}
