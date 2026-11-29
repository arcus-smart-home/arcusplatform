# Client Bridge

The client bridge is the entry point for the web and mobile apps and Oculus. Clients log in over HTTP, then open a WebSocket to send requests to the platform and receive its events. It also serves REST endpoints for things such as the product catalog, invitations, password reset and passkeys. The protocol is described in [docs/client-bridge-protocol.md](../../../docs/client-bridge-protocol.md).

The main class is `com.iris.client.server.ClientServer`.

## Configuration

Defaults are in `src/dist/conf/client-bridge.properties` (port 8081, WebSocket path, cookie name, and so on). Any property can be overridden with an environment variable named after it, with underscores for dots: `CORS_ORIGINS` sets `cors.origins`. Upper-case names only match all-lower-case keys, so keep the case for mixed-case ones (`cassandra_contactPoints`). In the Docker image the file is at `/client-bridge-<version>/conf/client-bridge.properties`.

## Building and running

The client bridge needs ZooKeeper, Kafka and Cassandra with the schemas applied. By default it looks for them at the khakis containers' host names (`cassandra.eyeris`, `kafka.eyeris`, `kafkaops.eyeris`). See [docs/khakis.md](../../../docs/khakis.md):

```
./khakis/bin/build.sh
./khakis/bin/start.sh
./gradlew :platform:arcus-modelmanager:run-platform :platform:arcus-modelmanager:run-history
```

Then run it from Gradle:

```
./gradlew :platform:arcus-containers:client-bridge:run
```

or build the `arcus/client-bridge` Docker image:

```
./gradlew :platform:arcus-containers:client-bridge:distDocker
```

The unit tests don't need any of the services running:

```
./gradlew :platform:arcus-containers:client-bridge:test
```
