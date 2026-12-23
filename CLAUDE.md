# wfstack

Java 21 CLI that turns one YAML file into a running set of WildFly containers.
The build spec is `docs/DESIGN.md`. Read the relevant section before changing a stage.

## Commands

- Build, format check and all tests: `mvn verify`
- One test class: `mvn test -Dtest=EarInspectorTest`
- Fix formatting: `mvn spotless:apply`
- App image for this OS: `mvn package && packaging/build-app-image.sh` (needs `jpackage` from a JDK 21+)
- Integration test (needs Docker; starts WildFly 10, 26 and 42): `mvn test -Dtest=StackIT`
- External JMS test (needs Docker and Maven Central): `mvn test -Dtest=ExternalJmsIT`
- Run: `java -jar target/wfstack-0.1.0-SNAPSHOT-all.jar --help`

## Rules

- Build milestones strictly in order; each must meet its "Done when" before the next starts.
- Never invent a value for a `MISSING-xx` fact. Use the default in the design, keep it
  configurable, and leave a `TODO(MISSING-xx)` comment.
- Never load or execute classes from an EAR. EAR content is untrusted data.
- External processes go through `ProcessRunner`. User-facing failures are `WfstackException`.

## Status

- Milestone 0: done locally; CI has not run on the three OSes yet.
- Milestone 1: done and tested; the user has not yet confirmed a report on the real EARs.
- Milestone 2: done and tested against WireMock and `samples/`. Started before milestone 1 was
  confirmed, with the user's agreement (2026-12-22). Not yet run on the real config and Nexus.
- `samples/` has three deployable EARs (Java 8, 11, 17) and a script that publishes them to a
  Nexus-like folder; see `samples/README.md`.
- Milestone 3: done with the billing sample (WildFly 10 / Java 8) on Apple Silicon, natively and as
  linux/amd64 under emulation. Not yet run with the oldest real service or on a real x86-64 Linux.
- Admin console (`managementConsole`): done, moved forward from milestone 5 at the user's request.
- Milestone 4: done with `samples/` (WildFly 10, 26, 33) and `StackIT` (10, 26, 42) on Apple Silicon.
  Started before milestone 3 was confirmed on real services, with the user's agreement (2026-12-22).
  Not yet run on the real config or on Linux.
- Milestone 5: done; `docs/SMOKE-TEST.md` run by script on Apple Silicon with a locally built app
  image. Not yet done by hand, on Windows, or with an image from CI.
- `environment`, `networks` and `volumes` in the config: done (2026-12-23), tested with `StackIT`.
- Milestone 6 (components of type `container`): done 2026-12-23, tested with `StackIT` and `samples/`
  on Apple Silicon.
- Server modules, resource adapters (external JMS), WAR services, datasource templates and check C14:
  done 2026-12-23, tested with `ExternalJmsIT` (ActiveMQ on WildFly 10, 23, 42) on Apple Silicon. Not
  tried with IBM MQ.
- `proxy` (nginx, routes by context root): done 2026-12-23, tested with `ExternalJmsIT` on Apple Silicon.
- Milestones 7 and 8 (shared Artemis broker, Kafka) are planned in `docs/DESIGN.md`. The user wants
  them, but start only when the user says so.

## Tips

- After an intended template change, rewrite the golden files and review the diff:
  `mvn test -Dtest=GenerationTest -DargLine=-Dgolden.update=true`
- After changing `templates/base`, remove the old base images (`docker rmi wfstack/wildfly-base:...`);
  their tag does not depend on the template.
