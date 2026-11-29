## Model Manager

Model Manager applies the Arcus Cassandra schema. Each schema is a set of XML changelogs starting from `changelogs/changelog-master.xml`. Model Manager records what it has applied in the keyspace (`changeset` and `versionhistory` tables), checks that applied changesets haven't changed, runs only the ones that are missing, then loads the localization strings in `resourcebundles/`. It runs CQL directly against Cassandra; it doesn't generate a schema file.

| Schema | Keyspace (default) | Changelogs |
|--------|--------------------|------------|
| `platform` | `dev` | `src/main/resources/changelogs/` |
| `history` | `history` | `src/dist/history-resources/changelogs/` |

## Running it locally

The keyspaces have to exist first. `khakis/bin/start.sh` creates them (`dev`, `support` and `history`) when it provisions the Cassandra container.

```bash
./gradlew :platform:arcus-modelmanager:run-platform
./gradlew :platform:arcus-modelmanager:run-history
```

Each task installs Model Manager, points `modelmanager.home` at that schema's directory, sets `modelmanager.schema`, and passes `-c src/dist/conf/arcus-modelmanager.properties`. That file sets `modelmanager.auto=true`, so pending changes are applied without asking; with `modelmanager.auto=false` Model Manager lists them and waits for `Y` on the console. Use these two tasks rather than `run`: it runs both, then starts another copy without `modelmanager.home`, which fails to start.

Both connect to `cassandra.eyeris` by default. To use another host, put `cassandra.contactPoints=<host>` (and `cassandra.history.contactPoints=<host>` for history) in `$LOCAL_PROPS_HOME/arcus-modelmanager.properties`; the tasks pass that file's entries to Model Manager.
