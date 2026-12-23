# Build System

The Arcus platform uses Gradle 8.14.9 with a multi-project build spanning about 70 subprojects. Gradle runs on Java 11, 17, or 21; platform modules target the JDK running Gradle, while `common` and `agent` modules target Java 11, the JDK the hub runs. Docker images are built via Gradle tasks wrapping shell scripts.

---

## Table of Contents

- [Quick Reference](#quick-reference)
- [Project Structure](#project-structure)
- [Gradle Configuration Files](#gradle-configuration-files)
- [Dependency Management](#dependency-management)
- [Code Generation Pipeline](#code-generation-pipeline)
- [Docker Build System](#docker-build-system)
- [Agent Distribution](#agent-distribution)
- [CI/CD](#cicd)
- [Version Management](#version-management)
- [Testing](#testing)
- [Hub Deployment](#hub-deployment)

---

## Quick Reference

```bash
# Build everything
./gradlew build

# Run tests
./gradlew test

# Build and start infrastructure (ZooKeeper, Kafka, Cassandra), then apply the schemas
# (details in khakis.md)
./gradlew :khakis:startPlatform

# Start a platform service
./gradlew :platform:arcus-containers:driver-services:startService

# Stop a platform service
./gradlew :platform:arcus-containers:driver-services:stopService

# Build Docker images
./gradlew :khakis:distDocker

# Run Oculus debug tool
./gradlew :tools:oculus:run

# Generate capability docs
./gradlew :tools:arcus-captools:generateDoc

# List all tasks
./gradlew tasks
```

---

## Project Structure

### settings.gradle

Five sections with about 70 subprojects:

| Section | Projects | Description |
|---------|----------|-------------|
| `common/` | 16 | Shared libraries: messaging, model, protocol, drivers, metrics |
| `platform/` | 32 | Cloud services: bridges, subsystems, rules |
| `agent/` | 17 | Hub agent: controllers, HAL, router, gateway |
| `tools/` | 3 | Oculus, eye-kat, arcus-captools |
| `khakis/` | 1 | Docker infrastructure orchestration |

### Build scripts and what they apply to

The root `build.gradle` does only two things:
- Stops the build unless Gradle runs on Java 11, 17, or 21 (see [Java setup](overview.md#java) for selecting a JDK on macOS or Linux)
- Applies `gradle/dependencies.gradle`. Every subproject already gets it through `gradle/subproject.gradle`; the root copy is there because Dependabot only follows an `apply from` with a literal path

Everything else is set per area.

**`gradle/subproject.gradle`**: applied by every subproject (`common/` applies it from its `subprojects` block)
- **Repositories:** Maven Central and `libs/` as a flat directory (optional `mavenLocal` via `use_maven_local=true`)
- **Plugins:** `java-library`, `maven-publish`, `eclipse`, `project-report`, SpotBugs (failures ignored); OWASP dependency-check when `eyeris_owasp` is set; JaCoCo when `use_jacoco=true`
- **Java:** targets the JDK running Gradle; `common` and `agent` override this
- **Test dependencies:** JUnit, EasyMock, Logback, commons-lang 2, Hamcrest
- **Exclusions:** commons-logging (from `dependencies.gradle`), `guice-multibindings` (part of Guice core since 5.x)

**`common/build.gradle`**: `common/` subprojects only
- **Group:** `com.arcussmarthome`
- **Java:** `--release 11`, the JDK hubs run
- **Shared dependencies:** SLF4J API, Dropwizard Metrics core, Eclipse annotations, and the JAXB, `javax.annotation` and `javax.activation` APIs that left the JDK
- **Forced versions:** Jackson core, databind and annotations, pinned to the versions in `gradle/dependencies.gradle`, plus Eclipse annotations
- **Exclusions:** findbugs annotations, log4j, the old Codahale and Yammer `metrics-core`, and a few others
- **Caching:** dynamic and changing modules cached for 60 minutes

**`platform/build.gradle`**: `platform/` subprojects
- **Version:** from `platform/version.properties`
- **Java:** targets the JDK running Gradle; adds `javax.activation`

**`agent/build.gradle`**: `agent/` subprojects
- **Version:** from `agent/gradle.properties`
- **Java:** `--release 11`, the JDK hubs run
- **Netty:** tcnative is pinned to `tcnative_override_version` and every other Netty module to `netty_override_version`, both from `agent/gradle.properties`, so the platform Netty version that comes in through `common/` doesn't mix with it

---

## Gradle Configuration Files

All custom build logic lives in `gradle/`:

| File | Purpose |
|------|---------|
| `buildscript.gradle` | Build classpath: Shadow, Grgit, JMH, SpotBugs, OWASP dependency-check, Nebula contacts |
| `dependencies.gradle` | Centralized version catalog — 100+ libraries in an `ext.libraries` map |
| `subproject.gradle` | Applied to all subprojects: Java, Maven publishing, Eclipse, SpotBugs, shared test dependencies |
| `application.gradle` | Executable app setup: JVM opts, start scripts, manifest, `createApplicationInfo` task |
| `container.gradle` | Docker containerization: extends application, adds `distDocker`/`tagDocker`/`pushDocker` tasks |
| `deploy.gradle` | Agent SSH deployment to hubs via Ant SCP/SSH tasks (see [Hub Deployment](#hub-deployment)) |
| `version.gradle` | Applied by `agent/build.gradle` only. Its `bump_*` and `tag_release` tasks are left over from Iris and are not part of the release process ([RELEASING.md](RELEASING.md)) |
| `release.gradle` | Opens the Grgit repository and sets `buildTime`. Its `branchRelease`/`tagRelease` tasks are left over from Iris and are not part of the release process |
| `jaxb.gradle` | JAXB `xjc` code generation from XML schemas |
| `groovy.gradle` | Groovy plugin (minimal) |
| `snapshot.gradle` | Sets the version qualifier from git: none when `HEAD` is exactly at a tag, `-SNAPSHOT` otherwise |

### application.gradle Details

Applied to all executable services. Sets up:

```groovy
defaultJvmOpts = [
    '-Dsun.net.inetaddr.ttl=10',
    '-Djdk.tls.ephemeralDHKeySize=2048',
    '-Djava.security.egd=file:/dev/./urandom',
    '-Dio.netty.leakDetectionLevel=disabled',
    '-Dio.netty.buffer.bytebuf.checkAccessible=false',
    "-Xms${jvmMem}m", "-Xmx${jvmMem}m",
    '-XX:+UseNUMA', '-XX:+UseNUMAInterleaving',
    // plus --add-opens for java.base packages when built on JDK 17+
]
```

Generates `META-INF/application.properties` with version, name, and build timestamp.

### container.gradle Details

Extends `application.gradle` for Docker-based services:

- **Base image:** `arcus/java`
- **Container naming:** `{project-name}.arcus`
- **Version:** `{major}.{minor}.{patch}` (no qualifier)
- **Docker links:** zookeeper, kafka, cassandra
- **Key tasks:**

| Task | Description |
|------|-------------|
| `distDocker` | Builds Docker image |
| `tagDocker` | Tags image with optional registry prefix |
| `pushDocker` | Pushes to container registry |
| `startService` | Starts Docker container |
| `stopService` | Stops Docker container |
| `runDocker` | Runs container in foreground |

---

## Dependency Management

Centralized in `gradle/dependencies.gradle` as an `ext.libraries` map. Subprojects reference libraries by name.

### Key Libraries

Exact versions live in `gradle/dependencies.gradle`; a major version is given here only where it changes how you write code against the library.

| Library | Notes |
|---------|-------|
| Netty | Overridable via `netty_override_version` property; `agent/` sets its own in `agent/gradle.properties` |
| tcnative | Overridable via `tcnative_override_version` property; `agent/` sets its own in `agent/gradle.properties`, which the ARM32 library is built from |
| Groovy 5 | Driver DSL runtime (`org.apache.groovy`) |
| Guice 6 | DI framework; multibindings is part of the core jar |
| Cassandra Driver 4.x | DataStax `java-driver-core`, with its Netty and metrics excluded |
| Kafka | `kafka-clients` only |
| ZooKeeper | |
| GSON | Platform JSON (`com.iris.io.json.JSON`); defines the wire format |
| Jackson | `jackson-annotations` has no patch number (since 2.20) |
| SLF4J / Logback | Logging |
| Dropwizard Metrics | |
| Guava | |
| zsmartsystems ZigBee | |
| SQLite4Java | Agent embedded DB |
| JUnit 4 | |
| EasyMock | Primary test mocking |
| Mockito | Alternative test mocking (`mockito-inline`) |
| Cucumber 6 | BDD driver tests |
| Handlebars | Code gen templates |
| ANTLR 4 | IRP parser |

### Dependency Overrides

```bash
# Override Netty version at build time
./gradlew build -Pnetty_override_version=4.1.100.Final
```

---

## Code Generation Pipeline

The build runs multiple code generators before `compileJava`. All generated code lands in `src/generated/java/` and is excluded from version control.

### 1. Protocol Generation (IRP files)

**Source:** `common/arcus-protocol/src/main/irp/*.irp`
**Generator:** `common/arcus-protoc/` (ANTLR 4 parser)

Compiles Iris Protocol (IRP) definitions into Java message classes:

```
generateZWaveZigbeeSource
  ├── generateZigbeeZclSource    (zcl-messages.irp)
  ├── generateZigbeeZdpSource    (zdp-messages.irp, depends on ZCL)
  ├── generateZigbeeAmeSource    (ame-messages.irp, depends on ZDP)
  ├── generateZigbeeMessageSource (zb-protocol-messages.irp, depends on AME)
  └── generateZWaveMessageSource  (zwave-messages.irp, depends on ZigBee)
```

Order matters — each step may reference types from the previous.

### 2. Capability Generation (XML definitions)

**Source:** `common/arcus-model/src/main/resources/capability/`, `service/`, `type/`
**Generator:** `common/arcus-model/capability-generator/`

Reads capability XML and produces:
- Java capability interfaces with attribute constants
- Platform message/event classes (`platform-messages`)
- Client model classes (`platform-client`, published as `platform-client-all.jar` shadow JAR)

### 3. IPCD Protocol Generation

**Source:** `common/arcus-protocol/src/main/resources/definition/ipcd/`
**Generator:** `common/protocol-generator/` (JAXB/XJC + Handlebars)

XML schema → JAXB Java bindings for the IP-connected device protocol.

### 4. Groovy Driver Bindings

**Source:** Generated protocol classes
**Generator:** Part of `arcus-protoc`

Produces Groovy DSL binding stubs (`groovy-bindings/`) that driver authors use in `.driver` files.

### 5. Driver Compilation

**Source:** `platform/arcus-containers/driver-services/src/main/resources/*.driver`
**Generator:** `common/arcus-drivers/reflex-generator/` (Shadow JAR)

Compiles `.driver` files into bytecode and reflex databases:

```
compileDrivers
  ├── generateDriversReflexDB    (ReflexGenerator with Groovy compiler)
  └── generateDriversJar         (package compiled classes)
```

The reflex generator uses `groovy.dump.bytecode=true` to produce class files from driver scripts.

### 6. Client Code Generation (arcus-captools)

**Source:** Capability XML definitions
**Generators:** HTML, JavaScript/Backbone, Swift, Objective-C

See [tools.md](tools.md#arcus-captools) for details.

---

## Docker Build System

### Infrastructure (Khakis)

The `:khakis` Gradle tasks build and run the infrastructure through the scripts in `khakis/bin/`; [khakis.md](khakis.md) has the details:

```bash
# Build infrastructure images (base Java, ZooKeeper, Kafka, Cassandra)
./gradlew :khakis:distDocker

# Build the images, start the infrastructure, then apply the schemas
./gradlew :khakis:startPlatform

# Stop infrastructure
./gradlew :khakis:stopPlatform
```

### Infrastructure Containers

| Container | Base | Key Ports |
|-----------|------|-----------|
| `arcus/java` | Temurin JRE matching the build JDK, default 21 (Debian Trixie); `arcus/java:jdk11` is a JDK 11 variant | — (base image) |
| `arcus/zookeeper` | arcus/java | 2181, 2888, 3888 |
| `arcus/kafka` | arcus/java:jdk11 (Kafka 2.8) | 9092 |
| `arcus/cassandra` | arcus/java:jdk11 (Cassandra 4.0) | 9042, 7000, 7001, 7199 |

### Service Containers

Each service in `platform/arcus-containers/` that applies `container.gradle` gets Docker tasks:

```bash
# Build and run a specific service
./gradlew :platform:arcus-containers:driver-services:distDocker
./gradlew :platform:arcus-containers:driver-services:startService

# Or run directly (foreground)
./gradlew :platform:arcus-containers:driver-services:runDocker
```

Docker images are tagged as `arcus/{service-name}:{major}.{minor}.{patch}`.

### Registry Publishing

```bash
# Tag for registry (DOCKER_PREFIX_OVERRIDE is read from the environment)
DOCKER_PREFIX_OVERRIDE=ghcr.io/myorg ./gradlew tagDocker

# Push to registry (pushDocker tags first, so set the same variables)
DOCKER_PREFIX_OVERRIDE=ghcr.io/myorg ./gradlew pushDocker
```

---

## Agent Distribution

### Build

The agent targets **Java 11** (`--release 11` in `agent/build.gradle`), the JDK the hub OS ships. Any JDK that runs Gradle can build it:

```bash
./gradlew :agent:arcus-agent:arcus-agent-hub-v2:distTar
```

### Building with Closed-Source Controller Jars

The original Iris hub firmware included closed-source controller jars for ZigBee, Z-Wave, Sercomm cameras, Hue, and 4G. These are not part of the open-source repository but can be extracted from a working hub and included in the build.

1. **Extract jars from a hub** — Copy the `iris2-*-controller-*.jar` files from a running hub's `/data/agent/libs/` directory.

2. **Build with external jars:**

```bash
./gradlew :agent:arcus-agent:arcus-agent-hub-v2:distTar \
  -Pexternal_jars_dir=/path/to/extracted/hub/libs
```

This includes the iris2 jars that `agent/arcus-agent/hub-v2/build.gradle` lists in the distribution and excludes the open-source stub replacements (`arcus-zigbee-controller`, `arcus-zw-controller`). Other jars in the directory, such as the camera controller, are ignored.

### Netty 4.0/4.1 Compatibility

The iris2 jars were compiled against Netty 4.0. The open-source agent uses Netty 4.1. Several compatibility shims bridge this gap:

- **`agent/gradle/netty-compat.gradle`** — ASM build-time patching of `netty-buffer` to restore `ByteBufProcessor` bridge methods removed in 4.1
- **`UartEpollChannel`** — Backward-compat constructor accepting `Socket` (4.0) in addition to `LinuxSocket` (4.1)
- **`UartOioChannel`** — Added `isInputShutdown()`/`shutdownInput()` required by Netty 4.1
- **`com.netflix.governator.annotations.WarmUp`** — Stub annotation so `IrisLifecycleManager` can discover `@WarmUp` methods on iris2 classes (which reference Governator, not the Arcus replacement)

### ARM32 Native Libraries

The hub runs on ARM32 (ARMv7) hardware. Two Netty native libraries are cross-compiled for this platform:

- **epoll** — Netty transport for efficient I/O (packaged as a jar in `libs/`)
- **tcnative** — Netty SSL via BoringSSL (packaged as a `.so` in `lib/`)

Pre-built binaries are checked into the repo. Rebuild them after changing `netty_override_version` or `tcnative_override_version` in `agent/gradle.properties`, and commit the result with the new version:

```bash
./gradlew :agent:arcus-hal:arcus-hal-hub-v2:buildNettyArm32

# Without Docker cache (clean rebuild):
./gradlew :agent:arcus-hal:arcus-hal-hub-v2:buildNettyArm32 -Pno_docker_cache
```

This requires Docker. The task:
1. Cross-compiles tcnative at `tcnative_override_version`, the BoringSSL commit that version is released with, and the Netty JNI libraries, in a Debian container
2. Packages the epoll `.so` into `libs/netty-transport-native-epoll-{version}-linux-arm_32.jar`
3. Copies the tcnative `.so` to `agent/arcus-hal/hub-v2/src/dist/main/lib/`

The Dockerfiles are in `agent/arcus-hal/hub-v2/docker/`:
- `Dockerfile.netty-arm32` — BoringSSL static build (self-contained, no system OpenSSL dependency)
- `Dockerfile.netty-arm32-openssl` — Dynamic linking against system OpenSSL

**Note:** When building with `-Pexternal_jars_dir` (iris2 jars), the ARM32 epoll native jar is automatically excluded from the distribution. The iris2 zigbee controller's `EpollSerialTransport` is incompatible with Netty 4.1 epoll on UART file descriptors.

### Output Structure

`agent/arcus-agent/hub-v2/build/distributions/arcus-agent-hub-v2-{VERSION}.tar.gz` has no top-level directory; it unpacks straight into the agent directory:

```
├── bin/iris-agent     # Startup script
├── conf/              # logback.xml, sounds/, voice/, agent.version
├── libs/              # JAR dependencies (+ patched netty-buffer)
└── lib/               # Native libraries (.so files for tcnative, apr)
```

### Deploying to a Hub

1. Copy the tarball to the hub and extract it in `/data/agent/`
2. Restart the agent: `killall irisagentd; killall java`, then `/etc/init.d/irisagent`

### Simulated Mode

Run the agent locally without hub hardware:

```bash
cd agent
./run-agent.sh
```

`run-agent.sh` sets up a fake hub under `~/.hub-simulated` (`IRIS_AGENT_HUBV2_FAKE=true`), disables Z-Wave and ZigBee, and connects to `IRIS_GATEWAY_URI` (default `wss://localhost:8082/hub/1.0`; set it beforehand to use another hub bridge).

---

## CI/CD

### GitHub Actions (`.github/workflows/`)

**test.yml** — Runs on every branch push (not tags):
```yaml
- Test: matrix JDK 11 and 21 (Corretto), gradle/actions/setup-gradle, ./gradlew test --no-daemon
- Boot smoke test: khakis/smoke-test/run.sh --build (builds the images, starts every service)
- When a .driver, .feature or gradle/dependencies.gradle changes:
  driver Cucumber tests and the driver SetAttributes smoke test
```

**release.yml** — Triggered by version tags (`v*`), and optionally on a schedule or by hand (see [RELEASING.md](RELEASING.md)):
```yaml
1. Run the test suite (JDK 21)
2. Build JARs: ./gradlew jar
3. Build & push Docker images: bash khakis/bin/release.sh
   - Registry: GHCR (GitHub Container Registry)
   - Naming: arcus-{service-name}:{version} (REGISTRY_SEPARATOR is '-')
```

---

## Version Management

### Version Properties

`common/`, `platform/`, `khakis/` and `tools/` each have a `version.properties`; `agent/` keeps `version_major`/`version_minor`/`version_patch` in `agent/gradle.properties`. Releases are versioned by `platform/version.properties` and `khakis/version.properties`:

```properties
# Example: khakis/version.properties
major=2026
minor=2
patch=1
qualifier=
```

Computed version: `2026.2.1` when `HEAD` is exactly at a tag, otherwise `2026.2.1-SNAPSHOT` (`gradle/snapshot.gradle` sets the qualifier from git and ignores the one in the file)

Docker images strip the qualifier: `2026.2.1`

### Release Workflow

Releases are cut by pushing tags; see [RELEASING.md](RELEASING.md).

---

## Testing

### Unit Tests

```bash
./gradlew test                                    # All tests
./gradlew :common:arcus-common:test               # Single module
```

Test logging outputs: `STARTED`, `PASSED`, `FAILED`, `SKIPPED`

### Code Coverage (optional)

```bash
./gradlew test jacocoTestReport -Puse_jacoco=true
```

### Static Analysis (optional)

```bash
./gradlew build -Peyeris_owasp=true   # adds the OWASP dependency check
```

SpotBugs is applied to every subproject with `ignoreFailures = true`, with or without this property.

---

## Hub Deployment

`gradle/deploy.gradle` adds a `deploy` task to the `:agent` project for SSH-based deployment to physical hubs:

```bash
./gradlew :agent:deploy \
  -Phub=10.0.0.4 \
  -Ppw='kz58!~Eb.RZ?+bqb'
```

Without `-Ppw` it uses `scp`/`ssh` with your installed key. It is meant to upload the distribution archive, clear the old agent, unpack, and reboot the hub, but it looks for the archive at the Iris-era path `agent/arcus-hal/hub-v2/build/distribution/iris-agent-hub-v2-{VERSION}.tar.gz`, which the current build doesn't produce (`distTar` writes `agent/arcus-agent/hub-v2/build/distributions/arcus-agent-hub-v2-{VERSION}.tar.gz`). Until that is fixed, deploy by hand as in [Deploying to a Hub](#deploying-to-a-hub).

---

## Build Properties Reference

| Property | Description | Default |
|----------|-------------|---------|
| `use_maven_local` | Use local Maven repository | `false` |
| `use_jacoco` | Enable code coverage | `false` |
| `eyeris_owasp` | Enable OWASP dependency checking | unset |
| `netty_override_version` | Override Netty version | platform: `gradle/dependencies.gradle`; agent: set in `agent/gradle.properties` |
| `tcnative_override_version` | Override Tomcat Native version | platform: `gradle/dependencies.gradle`; agent: set in `agent/gradle.properties` |
| `cpus`, `mem`, `instances` | Docker resource allocation | — |
| `exposePort` | Ports to expose on Docker container | — |
| `hub` | Hub IP for `:agent:deploy` | — |
| `pw` | Hub SSH password for `:agent:deploy` | — |

| Environment Variable | Description |
|---------------------|-------------|
| `CI` | Set on CI; `khakis/bin/common.sh` then adds `--pull` to infrastructure image builds whose base isn't an `arcus/*` image |
| `LOCAL_PROPS_HOME` | Directory for environment-specific `.properties` files |
| `DOCKER_PREFIX_OVERRIDE` | Docker registry prefix |
| `REGISTRY_NAME` | Docker registry hostname |
| `REGISTRY_SEPARATOR` | Registry path separator (`/` by default, `-` in CI). The old spelling `REGISTRY_SEPERATOR` makes `khakis/bin/tag.sh` and `push.sh` exit with an error |
