# Khakis — Docker Infrastructure (`/khakis`)

Khakis provides Dockerized infrastructure services (ZooKeeper, Kafka, Cassandra) for local development and deployment of the Arcus platform. All platform services depend on these infrastructure containers.

---

## Quick Start

```bash
# Build the arcus/* infrastructure images
./gradlew :khakis:distDocker

# Build the images, start ZooKeeper, Cassandra and Kafka (provisioning the keyspaces
# and topics), then apply the Cassandra schemas
./gradlew :khakis:startPlatform

# Stop infrastructure
./gradlew :khakis:stopPlatform
```

Anything that runs on the host rather than in a linked container, including the schema step of `startPlatform`, reaches the infrastructure by its default host names: Cassandra at `cassandra.eyeris`, Kafka at `kafka.eyeris` (also the address the broker advertises) and `kafkaops.eyeris`, and ZooKeeper, where the services claim their cluster membership, at `zookeeper.eyeris:2181`. Point them at the published ports with an `/etc/hosts` entry:

```
127.0.0.1 cassandra.eyeris kafka.eyeris kafkaops.eyeris zookeeper.eyeris
```

The schema step also needs the keys one of its changesets re-encrypts stored secrets with, and stops at that changeset without them. Set `IRIS_AES_SECRET`, `IRIS_AES_IV` and `QUESTIONS_AES_SECRET` in the environment, with the values the platform services will use.

To apply the schemas on their own, run `./gradlew :platform:arcus-modelmanager:run-platform :platform:arcus-modelmanager:run-history`. Don't use `:platform:arcus-modelmanager:run`: it runs those two first and then starts its own copy without `modelmanager.home`, which fails.

---

## Infrastructure Containers

ZooKeeper is built from `arcus/java`. Kafka and Cassandra are built from `arcus/java:jdk11`, because Kafka 2.8 and Cassandra 4.0 only support JDK 8 and 11.

### arcus/java (Base Image)

| Property | Value |
|----------|-------|
| Base | Debian Trixie |
| JDK | Temurin JRE (Adoptium) matching the JDK that runs `build.sh` (`JAVA_VERSION` build arg, default 21); `build.sh` also builds an `arcus/java:jdk11` variant for Kafka and Cassandra |
| User | `arcus` (UID 999) |
| Locale | `en_US.UTF-8` |
| Includes | procps, less |

### arcus/zookeeper

| Property | Value |
|----------|-------|
| Version | 3.9.7 |
| Ports | 2181 (client), 2888 (peer), 3888 (leader election) |
| Entry point | `zookeeper-cmd entry` → `zookeeper-cmd start` |
| Data dir | `/data` |

### arcus/kafka

| Property | Value |
|----------|-------|
| Version | 2.8.2 (Scala 2.12) |
| Port | 9092 |
| Entry point | `kafka-cmd entry` → `kafka-cmd start` |
| Data dir | `/data` |
| Scripts | `kafka-cmd`, `kafka-provision`, `kafka-operations-provision`, `kafka-console-consumer`, `kafka-console-producer` |

### arcus/cassandra

| Property | Value |
|----------|-------|
| Version | 4.0.21 |
| Ports | 9042 (CQL), 7000 (intra-node), 7001 (TLS intra-node), 7199 (JMX) |
| Entry point | `cassandra-cmd entry` → `cassandra-cmd start` |
| Data dir | `/data` |
| Extras | `cqlsh` and `nodetool` symlinked to `/usr/bin`, Python 3 for CQL shell |
| Scripts | `cassandra-cmd`, `cassandra-provision` |

### Tarball checksums

Each Dockerfile downloads its Apache tarball from archive.apache.org and checks it against a pinned SHA-256 (`ZOOKEEPER_SHA256`, `KAFKA_SHA256`, `CASSANDRA_SHA256`) before unpacking it. When bumping a version, update the hash next to it: download the new tarball, check it against Apache's published `.sha512` and `.asc` signature, then pin its `sha256sum`.

---

## Provisioning

### Kafka Topics

`kafka-provision` creates these topics on first startup (32 partitions each, replication factor configurable via `KAFKA_REPLICATION`):

| Topic | Purpose |
|-------|---------|
| `platform` | Platform messages (inter-service commands and events) |
| `protocol_todriver` | Protocol messages routed to driver-services |
| `protocol_tohub` | Protocol messages routed to hubs |
| `protocol_ipcdtodevice` | IPCD protocol messages to IP-connected devices |
| `test` | Test topic |

Provisioning is idempotent — skipped if `/data/install/.eyeris-kafka` exists (use `-f` to force re-run).

### Cassandra Keyspaces

`cassandra-provision` creates these keyspaces with `SimpleStrategy` replication:

| Keyspace | Purpose |
|----------|---------|
| `dev` (configurable via `CASSANDRA_KEYSPACE`) | Primary platform data (places, people, devices, rules, subsystems) |
| `support` | Support/operational data |
| `history` | Device attribute change history, partitioned by time |

Tables within these keyspaces are created by `arcus-modelmanager` (schema migration tool), which `startPlatform` runs through its `run-platform` and `run-history` tasks.

---

## Startup Sequence

`bin/start.sh` launches containers in this order:

```
1. ZooKeeper (eyeris-zookeeper)
2. Cassandra (eyeris-cassandra)      [parallel with ZooKeeper]
3. Kafka (eyeris-kafka)              [linked to eyeris-zookeeper]
4. sleep 2
5. cassandra-cmd setup (background)  [runs cassandra-provision: waits for Cassandra, creates keyspaces]
6. kafka-cmd setup (background)      [runs kafka-provision and kafka-operations-provision: waits for Kafka, creates topics]
7. wait for provisioning to complete
```

Then `startPlatform` runs `arcus-modelmanager` to apply schema migrations to Cassandra.

### Container Resource Defaults

| Container | CPU Shares | Memory |
|-----------|-----------|--------|
| ZooKeeper | 4 | 512m |
| Kafka | 4 | 768m |
| Cassandra | 4 | 1536m |

### Container Linking

Kafka links to ZooKeeper via `--link eyeris-zookeeper:zookeeper.eyeris`, and runs with `--hostname=kafka.eyeris` so the address it advertises also resolves inside its own container, where its controller connects to it.

In developer mode (`EYERIS_DEVELOPER_MODE=true`, the default), Cassandra runs in single-node mode (`CASSANDRA_SINGLE_NODE=true`).

---

## Gradle Tasks

Defined in `khakis/build.gradle` (project `:khakis`):

| Task | Description |
|------|-------------|
| `distDocker` | Build all infrastructure Docker images, tagged with the version from `version.properties` (calls `bin/build.sh`) |
| `startPlatformContainers` | Build the images, then start the containers and provision them (calls `bin/start.sh`) |
| `startPlatform` | Start infrastructure + install the platform and history schemas (`startPlatformContainers` + `:platform:arcus-modelmanager:run-platform` and `run-history`) |
| `stopPlatform` | Stop and delete the containers (calls `bin/stop.sh`) |
| `tagDocker` | Tag images for registry (calls `bin/tag.sh`) |
| `pushDocker` | Push images to registry (depends on `tagDocker`, calls `bin/push.sh`) |

---

## Shell Scripts (`khakis/bin/`)

| Script | Purpose |
|--------|---------|
| `build.sh` | Build Docker images for java, zookeeper, kafka, cassandra |
| `start.sh` | Start containers with resource limits and port mapping |
| `stop.sh` | Stop and delete containers (accepts specific names or defaults to all) |
| `connect.sh` | Exec into a running container: `./connect.sh eyeris-cassandra [cmd]` (defaults to bash) |
| `tag.sh` | Tag images for a Docker registry |
| `push.sh` | Push tagged images to registry (retries up to 4 times on failure) |
| `release.sh` | CI release script — builds, tags, and pushes all images (exits without doing anything outside the repositories listed in the script) |
| `setup-cassandra.sh` | Re-run keyspace provisioning (`cassandra-provision`) in the running `arcus/cassandra:latest` container |
| `common.sh` | Shared helpers: `docker_build`, `docker_run`, `docker_tag`, `docker_push`, `docker_stop` |
| `delete-untagged-images.sh` | Clean up untagged Docker images |

---

## Environment Variables

### Container Resource Control

| Variable | Default | Description |
|----------|---------|-------------|
| `EYERIS_PLATFORM_DIRECT_PORTS` | `1` | Map container ports to the same host ports |
| `EYERIS_DEVELOPER_MODE` | `true` | Single-node Cassandra mode |
| `ZOOKEEPER_CPUSHARES` | `4` | ZooKeeper CPU shares |
| `KAFKA_CPUSHARES` | `4` | Kafka CPU shares |
| `CASSANDRA_CPUSHARES` | `4` | Cassandra CPU shares |
| `ZOOKEEPER_MEMORY` | `512m` | ZooKeeper memory limit |
| `KAFKA_MEMORY` | `768m` | Kafka memory limit |
| `CASSANDRA_MEMORY` | `1536m` | Cassandra memory limit |

### Image Overrides

| Variable | Default | Description |
|----------|---------|-------------|
| `ZOOKEEPER_IMAGE` | `arcus/zookeeper` | Custom ZooKeeper image |
| `KAFKA_IMAGE` | `arcus/kafka` | Custom Kafka image |
| `CASSANDRA_IMAGE` | `arcus/cassandra` | Custom Cassandra image |

### Kafka Configuration

| Variable | Default | Description |
|----------|---------|-------------|
| `KAFKA_REPLICATION` | `1` (dev) / `3` (prod) | Topic replication factor |
| `KAFKAOPS_REPLICATION` | `1` | Operations topic replication |
| `KAFKA_HSIZE` | `512` | Kafka heap size (MB) |
| `ADVERTISED_HSTN` | (unset: the container's hostname) | Kafka advertised hostname. `start.sh` and the smoke test pass `kafka.eyeris` |
| `ZOOKEEPER` | `zookeeper.eyeris:2181` | ZooKeeper connection string |

### Cassandra Configuration

| Variable | Default | Description |
|----------|---------|-------------|
| `CASSANDRA_REPLICATION` | `1` (dev) / `3` (prod) | Keyspace replication factor |
| `CASSANDRA_HEAPSIZE` | `512` | Cassandra heap size (MB) |
| `CASSANDRA_SINGLE_NODE` | `true` (dev) | Run as a cluster of one: one token, no bootstrap, and the node seeds itself when no seeds are found |
| `CASSANDRA_KEYSPACE` | `dev` | Primary keyspace name |
| `CASSANDRA_HOSTNAME` | `$HOSTNAME` | Host `cassandra-provision` connects to with cqlsh |
| `CASSANDRA_LISTEN_ADDRESS` | (unset: listen on `eth0`) | Listen and RPC address |
| `CASSANDRA_SEEDS` | (looked up) | Seed addresses, separated by spaces or commas. Unset, `cassandra-cmd` uses the addresses DNS returns for `CASSANDRA_HOST`. If DNS has none and `CASSANDRA_SINGLE_NODE` is set, the node seeds itself: `CASSANDRA_LISTEN_ADDRESS` if set, otherwise its own hostname if that resolves (for example through `/etc/hosts`). Otherwise `127.0.0.1`, and a node that isn't at that address won't start |
| `CASSANDRA_HOST` | `$(hostname)` | Name looked up for the seeds when `CASSANDRA_SEEDS` is unset |

### Registry Configuration

| Variable | Default | Description |
|----------|---------|-------------|
| `REGISTRY_NAME` | (empty) | Registry hostname (e.g., `gcr.io/arcus-238802`) |
| `REGISTRY_SEPARATOR` | `/` | Path separator (`/` for GCR, `-` for GHCR as CI uses it). The old spelling `REGISTRY_SEPERATOR` makes `tag.sh` and `push.sh` exit with an error |
| `DOCKER_PREFIX_OVERRIDE` | (empty) | Replace `arcus` prefix in image names |
| `DOCKER_VERSION` | (from gradle) | Image version tag |

### Registry Examples

```bash
# Google Container Registry
REGISTRY_SEPARATOR='/' REGISTRY_NAME=gcr.io/arcus-238802 ./khakis/bin/tag.sh
REGISTRY_SEPARATOR='/' REGISTRY_NAME=gcr.io/arcus-238802 ./khakis/bin/push.sh

# GitHub Container Registry (images become ghcr.io/<owner>/<repo>/arcus-java etc.)
REGISTRY_SEPARATOR='-' REGISTRY_NAME=ghcr.io/<owner>/<repo> ./khakis/bin/tag.sh
REGISTRY_SEPARATOR='-' REGISTRY_NAME=ghcr.io/<owner>/<repo> ./khakis/bin/push.sh
```

---

## Versioning

- `version.properties` in `khakis/` controls container image versions
- `./bin/build.sh` tags images as `latest`
- `./gradlew :khakis:distDocker` tags images with the version from `version.properties` (e.g., `2026.2.1`)
- See [RELEASING.md](RELEASING.md) for how releases change `version.properties`

---

## Troubleshooting

```bash
# Check running containers
docker ps

# Check container logs
docker logs eyeris-cassandra
docker logs eyeris-kafka

# Shell into a container
./khakis/bin/connect.sh eyeris-cassandra

# Force re-provision Kafka topics
docker exec eyeris-kafka kafka-provision -f

# Force re-provision Cassandra keyspaces
docker exec eyeris-cassandra cassandra-provision -f

# CQL shell (Cassandra listens on the container's address, not localhost)
docker exec -it eyeris-cassandra sh -c 'cqlsh $HOSTNAME'

# Check Kafka topics
docker exec eyeris-kafka /opt/kafka/bin/kafka-topics.sh --zookeeper zookeeper.eyeris:2181 --list
```
