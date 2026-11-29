# Arcus Platform

Java IoT platform (Iris by Lowe's fork). Gradle 8.12, Java 11/17/21 (agent + common target Java 11), Groovy drivers.

## Repository Layout

- `agent/` — Hub agent (runs on Iris hub hardware)
- `common/` — Shared libraries, model definitions, protocol codegen
- `platform/` — Backend services (14 containers under `platform/arcus-containers/`) and their shared libraries
- `tools/` — Oculus desktop client, eye-kat, captools
- `khakis/` — Docker infrastructure (Kafka, Cassandra, ZooKeeper)
- `gradle/` — Shared build scripts (`dependencies.gradle` has all versions)
- `docs/` — Documentation (MkDocs site)

## Build Commands

```bash
./gradlew jar                                # Build all
./gradlew test                               # Run all tests
./gradlew :platform:arcus-lib:test           # Test one module
./khakis/bin/build.sh && ./khakis/bin/start.sh  # Build and start ZooKeeper, Kafka, Cassandra (docs/khakis.md)
./gradlew :platform:arcus-modelmanager:run-platform :platform:arcus-modelmanager:run-history  # Apply the schemas
```

Gradle must run on JDK 11, 17, or 21; on a newer JDK it fails with either the Arcus version error or `Unsupported class file major version`. On macOS, select one with `export JAVA_HOME=$(/usr/libexec/java_home -v 21)`.

## Coding Conventions

- **Java** — Gradle runs on 11, 17, or 21; platform targets the running JDK (`platform/build.gradle`). `common` and `agent` compile with `--release 11` because hubs run JDK 11, so code there must stay Java 11 compatible
- **3-space indentation** (no tabs)
- **SLF4J + Logback** for logging — never use System.out or log4j directly
- **JUnit 4** for tests, **EasyMock** for mocking, **Cucumber** for BDD
- Test classes: `FooTest.java` (not `TestFoo`)
- Drivers are written in **Groovy DSL** (`*.driver` files)

## Dependency Management

All versions in `gradle/dependencies.gradle` via `ext.libraries`. Reference as:

```groovy
dependencies {
    implementation libraries.cassandraDriver
    api project(':common:arcus-common')  // use api for inter-module deps
}
```

Never hardcode versions in subproject `build.gradle` files.

Key configuration scopes:
- `implementation` / `api` (not `compile`)
- `testImplementation` (not `testCompile`)
- `runtimeOnly` (not `runtime`)

## Architecture Notes

- **Message bus:** Kafka — services communicate via platform messages
- **Database:** Cassandra (no ORM, raw CQL via datastax driver)
- **DI:** Guice 6.0 with custom `IrisLifecycleManager`
- **Networking:** Netty for bridges (client-bridge, hub-bridge)
- **Auth:** Apache Shiro (SHA-256 passwords, Shiro wildcard permissions)
- **Serialization:** GSON through `com.iris.io.json.JSON` for anything sent or stored (Kafka messages, Cassandra columns, hub traffic). Its type adapters (`com.iris.gson`, `com.iris.io.json.gson`) define the wire format, so don't serialize those types another way. Jackson is only used directly by the Z-Wave model in `arcus-protocol` and by `BasicAuthClientRegistry` to read config files

## Key Patterns

- Capabilities are defined in XML (`common/arcus-model/src/main/resources/capability/`)
  and code-generated into Java classes. Don't edit generated files.
- Device drivers use a Groovy DSL — see `docs/driver-model.md`.
- Subsystems extend `BaseSubsystem` — see `docs/subsystems.md`.
- Platform request handlers implement `ContextualRequestMessageHandler<T>` and are bound into a Guice `Multibinder` set in the service's module; subsystems and some services use `@Request` methods instead.

## Detailed Docs

| Topic | File |
|-------|------|
| Platform services | `docs/platform-services.md` |
| Common libraries & codegen | `docs/common.md` |
| Driver DSL | `docs/driver-model.md` |
| Driver execution | `docs/driver-execution.md` |
| Reflex system | `docs/reflexes.md` |
| Hub agent | `docs/agent.md` |
| Build system | `docs/build.md` |
| Docker infra | `docs/khakis.md` |
| Hub bridge | `docs/hub-bridge.md` |
| Subsystems | `docs/subsystems.md` |
| Rules engine | `docs/rules.md` |
| Scheduler | `docs/scheduler.md` |
| Testing | `docs/testing.md` |
| Tools | `docs/tools.md` |
