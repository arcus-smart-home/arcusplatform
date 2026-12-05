# Releasing Arcus

## Version Properties

`platform/version.properties` and `khakis/version.properties` hold the release version in `major`, `minor`, `patch`, and `qualifier` fields, and are always changed together. Gradle tags the platform and infrastructure Docker images with `major.minor.patch`; the qualifier is set from git (`gradle/snapshot.gradle`): none when `HEAD` is exactly at a tag, `-SNAPSHOT` otherwise.

The version in these files is the one being worked toward, not the last one shipped. `common/` and `tools/` have their own `version.properties`, and the agent is versioned in `agent/gradle.properties`; releases don't change those.

## Release Workflow

### 1. Tag the release cycle

A release cycle is tagged from the same, unchanged `version.properties`: `v{version}-b1`, `-b2`, … for betas, `-rc1`, … for release candidates, then `v{version}` for the final release. For example, with `2026.2.1` in the files:

```
git tag v2026.2.1-b1
git push origin v2026.2.1-b1
```

Pushing a `v*` tag runs `.github/workflows/release.yml`, which runs the tests, builds the jars and runs `khakis/bin/release.sh` to build and push the infrastructure and service images to GHCR as `ghcr.io/<owner>/<repo>/arcus-<name>:<version>`. `release.sh` does nothing outside the repositories listed in it.

Image tags come from `version.properties`, not from the git tag, and drop the qualifier. Every tag in a cycle therefore publishes the same image tags (`v2026.2.1-b1`, `-rc1` and `v2026.2.1` all publish `2026.2.1`), and each one overwrites the images of the one before.

### 2. Bump the version

After the final tag, a "Bump release version to X" PR raises `major`/`minor`/`patch` in both files to the next version. Versions are `{year}.{month}.{patch}`: the patch goes up within a month, and the first release of a new month resets it to 0 (for example `2026.10.5` is followed by `2026.11.0`).

### Scheduled and manual releases

`release.yml` can also run every Monday at 09:17 UTC, if the repository variable `SCHEDULED_RELEASE` is set to `true`, and by manual dispatch (with an optional `force` input). Such a run:

- skips if the version in `khakis/version.properties` has no final tag yet, since a cycle is in progress (unless it has been 45 days or the run is forced)
- skips within 7 days of the newest final release (unless forced)
- otherwise builds only if there are commits since the last release tag, the `FROM` image of `khakis/arcus-java/Dockerfile` has a new digest since the last recorded build, 30 days have passed since that build, or the run is forced
- bumps the patch in both `version.properties` files (or resets to `{year}.{month}.0` in a new month, skipping any version already tagged), commits that as "Release v{version}", tags it, and pushes both together
- builds and pushes the images as for a tag push, then records the base image digest and build time in `.github/release-state.json`

## Building Docker Images

```
./khakis/bin/build.sh
```

Images are tagged as `latest`. To build with a versioned tag from `version.properties`:

```
./gradlew :khakis:distDocker
```

## Tagging and Pushing Docker Images

`./khakis/bin/tag.sh` and `./khakis/bin/push.sh` accept two environment variables:

* `REGISTRY_SEPARATOR` - Separator between image name segments. Use `/` for gcr, `-` for DockerHub.
* `REGISTRY_NAME` - Registry to push to, e.g. `gcr.io/YOURPROJECT` or a DockerHub account name.

Tag then push:

```
REGISTRY_SEPARATOR='/' REGISTRY_NAME=gcr.io/arcus-238802 ./khakis/bin/tag.sh
REGISTRY_SEPARATOR='/' REGISTRY_NAME=gcr.io/arcus-238802 ./khakis/bin/push.sh
```
