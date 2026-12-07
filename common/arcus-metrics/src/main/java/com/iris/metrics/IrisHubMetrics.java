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

   // The aggregated metrics a hub reports, by reporting period. The hub registers
   // them in the agent's MetricsHandler and the hub bridge keeps one histogram per
   // name across all hubs, so it takes no other names. Add a new one here as well.
   public static final Set<String> HUB_METRIC_FAST_NAMES = Set.of(
      "hub.system.mem.free",
      "hub.system.load.15min",
      "hub.system.cpu.user",
      "hub.system.cpu.system",
      "hub.system.cpu.iowait",
      "hub.system.cpu.idle"
   );

   public static final Set<String> HUB_METRIC_MEDIUM_NAMES = Set.of(
      "hub.system.net.pri.inerr",
      "hub.system.net.pri.outerr"
   );

   public static final Set<String> HUB_METRIC_SLOW_NAMES = Set.of(
      "hub.system.disk.data.free"
   );
}

