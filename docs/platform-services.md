# Platform — Backend Microservices (`/platform`)

## Containerized Services (`arcus-containers/`)

**Bridge Services** — external entry points:

| Service | Purpose |
|---------|---------|
| `client-bridge` | WebSocket server for iOS/Android/Web clients; REST product catalog/invitation APIs |
| `hub-bridge` | Bidirectional protocol gateway between hub hardware and platform |
| `ipcd-bridge` | IPCD (Iris Protocol for Communication and Devices) edge protocol bridge |
| `api-bridge` | WebSocket server for API key clients (automation and integrations); see [api-bridge.md](api-bridge.md) |

**Core Platform Services:**

| Service | Purpose |
|---------|---------|
| `platform-services` | Account, device, and place registry — core data model |
| `driver-services` | Loads and runs Groovy device drivers; manages device lifecycle |
| `subsystem-service` | Feature subsystems (security, safety, care, climate, water, presence, weather) plus alarm incident notifications (call tree/IVR escalation, formerly the separate `alarm-service`) |
| `rule-service` | Executes user-defined automation rules and triggers |
| `scheduler-service` | Schedules timed events, reminders, and recurring tasks |
| `history-service` | Records device state changes and events for historical replay |
| `notification-services` | Multi-channel notifications: phone calls (Twilio), email (Mailgun), push (APNS), webhooks |
| `metrics-server` | Reads the services' metrics from the `metrics` Kafka topic and writes them to KairosDB |

**IVR:**

| Service | Purpose |
|---------|---------|
| `ivr-callback-server` | Interactive Voice Response callbacks |
| `ivr-fallback-server` | IVR fallback routing |

---

## Key Shared Libraries

| Module | Purpose |
|--------|---------|
| `arcus-lib` | Central framework: Kafka dispatchers, message bus, Cassandra DAOs, Guice wiring, OTA firmware, scene/action catalog |
| `bridge-common` | Netty networking, Shiro auth, protocol handling shared by all bridge services |
| `arcus-prodcat` | Product/device catalog with Lucene search, pairing metadata, capability mappings |
| `arcus-subsystems` | Subsystem state machine implementations (alarm, care, climate, etc.) |
| `arcus-rules` | Rule compilation and evaluation framework |
| `arcus-alarm` | Alarm notification service (call tree/IVR escalation, hosted by subsystem-service) and call tree DAO |
| `arcus-oauth` | OAuth 2.0 server library (authorization, token, revocation endpoints) |
| `arcus-security` | Shiro-based authentication/authorization with Cassandra-backed DAOs |
| `arcus-subscriptions` | User subscription plans and feature entitlements |
| `arcus-hubsession` | WebSocket session management for hub connections |
| `arcus-modelmanager` | Cassandra schema versioning CLI — applies XML-based changelogs to the primary and `history` keyspaces |
| `arcus-platform-drivers` | Cucumber/BDD driver test infrastructure (Zigbee, Z-Wave, IPCD command builders) |
| `arcus-test` | Common test fixtures, Cassandra Unit support, Guice test bootstrap (`IrisTestCase`, `IrisMockTestCase`) |
| `ipcd-common` | IPCD protocol Netty handlers |

---

## Message Flow Pattern

All inter-service communication goes through Kafka — no direct RPC calls between services.

```
Client Request (WebSocket)
  → client-bridge
  → Kafka topic (PlatformMessage with correlation ID)
  → Target service (e.g., driver-services)
      → Handler (subclass of AbstractPlatformMessageHandler)
      → Cassandra write / device command
  → Response published back to the `platform` Kafka topic
  → client-bridge → client
```

**Handler types in `arcus-lib`:**
- `PlatformRequestMessageHandler` — request/response RPC style
- `EventMessageHandler` — one-way event broadcasts
- `ContextualRequestHandler` / `ContextualEventHandler` — require place/account context

**Kafka partitioning:** `KafkaPlatformPartitioner` routes messages by place UUID for consistency.

---

## Cluster Membership

At startup each service instance claims a member id, from 0 to `partition.members` - 1, and keeps it while it runs. `DynamicPartitioner` turns the id into the partitions the instance consumes: every `partition.members`-th partition starting at the id, or all of them for a bridge with `partition.assignment=ALL`. An instance that can't claim an id keeps trying and consumes nothing until it does; one that loses its id stops consuming and, with `cluster.exitOnDeregistered` (the default), exits.

`ClusterModule` picks where the ids are claimed with `cluster.service.dao` (`CLUSTER_SERVICE_DAO`):

| Value | Claims |
|-------|--------|
| `zookeeper` (default) | An ephemeral node per instance at `<cluster.zk.pathPrefix>/<service>/<id>`. A clean shutdown deletes it; after a crash the id comes free when the session times out |
| `cassandra` | A row per instance in the `service` table, refreshed every 5 seconds. Another instance can take over a row that hasn't been refreshed for 20 seconds |

Any other value stops the service at startup.

The ZooKeeper settings:

| Key | Default | Description |
|-----|---------|-------------|
| `cluster.zk.host` | `zookeeper.eyeris:2181` | Connect string: every ensemble member as `host:port`, comma-separated. With a single member listed, every service loses its session whenever that member is away for longer than the session timeout. `cluster.zk.port` is not read |
| `cluster.zk.timeout` | `15000` | Session timeout in ms. The server holds it to between 2 and 20 times its `tickTime` (4 to 40 seconds at the default 2000) |
| `cluster.zk.pathPrefix` | `/arcus` | Parent node of the claims. From the environment it is `cluster_zk_pathPrefix`, case as written: `CLUSTER_ZK_PATHPREFIX` becomes `cluster.zk.pathprefix`, which nothing reads |

Installs that share a ZooKeeper ensemble must each set their own `cluster.zk.pathPrefix`. In Cassandra the claims were kept apart by each install's keyspace; in ZooKeeper only the path separates them. With the same path, the installs draw ids from one pool, and their instances either wait for an id the other install holds or cover only some of their own partitions.

The two backends don't see each other's claims, so instances of one service on different backends can hold the same id and consume the same partitions twice. To move an install from one to the other, stop every instance of a service before starting any on the new backend. Rolling back works the same way: going back one instance at a time to a release where unset meant Cassandra mixes the backends again. Stop everything first, or set `CLUSTER_SERVICE_DAO` (and, for ZooKeeper, `CLUSTER_ZK_HOST`) explicitly so both releases make the same choice. An install on ZooKeeper that leaves `CLUSTER_ZK_TIMEOUT` unset also changes its session timeout on the way back: the older release requests 3000 ms, which the server raises to 4 s, where the current default is 15000. Set it as well: `3000` for what the old default gave, or `15000` to keep the longer sessions.

The health checks (a worker's TCP port, a bridge's `GET /check`) follow `CassandraHealth`, which goes unhealthy only when the Cassandra backend's heartbeat, a write to the `service` table, fails. The ZooKeeper backend's heartbeat writes nothing and marks `CassandraHealth` healthy on every cycle, so with ZooKeeper nothing marks it unhealthy and the checks stay up while Cassandra is unreachable. With either backend they are up while a service is still waiting for an id, for example from a ZooKeeper it can't reach.

---

## Cassandra Schema

Managed by `arcus-modelmanager` using XML changelog files (similar to Liquibase).

| Keyspace | Data |
|----------|------|
| `dev` (default; set with `cassandra.keyspace`) | Places, people, devices, rules, scenes, scheduler, subsystem state, authorization grants, pairing |
| `history` | Device attribute change history and event analytics, time-ordered with TTLs for retention |

```bash
./gradlew :platform:arcus-modelmanager:run-platform :platform:arcus-modelmanager:run-history   # Apply schema migrations
```

Changelog files: `arcus-modelmanager/src/main/resources/changelogs/*.xml` (primary keyspace) and `arcus-modelmanager/src/dist/history-resources/changelogs/*.xml` (history)

---

## Device Driver System (overview)

Groovy DSL scripts in `driver-services/src/main/resources/`.

**Naming convention:** `{PROTOCOL}_{Vendor}_{Device}_{Major}_{Minor}.driver`
- `ZB_` — Zigbee
- `ZW_` — Z-Wave
- `IPCD_` — Iris Protocol for Communication and Devices
- `MOCK_` — Test/simulator drivers

See [driver-model.md](driver-model.md) and [driver-execution.md](driver-execution.md) for full details.

---

## Notable Schema/Config Files

- `arcus-lib/src/main/resources/schema/scene/scene-catalog.xsd` — Automation scene/action definitions (JAXB-generated)
- `arcus-prodcat/src/main/resources/schema/pairing_1.0.0.xsd` — Device pairing metadata schema
- `arcus-lib/src/main/resources/schema/ota/device-ota-firmware.xsd` — OTA firmware format
- `arcus-lib/src/main/resources/firmware.xsd` — Firmware version definitions
- `notification-services/src/main/resources/*-notification-messages.properties` — Message templates per channel (email, APNS, GCM, log)
