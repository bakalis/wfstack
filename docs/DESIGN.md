# wfstack — Design Spec

Nov 24, 2026 · @Dimitris

## How to use this doc

This is the build spec for **wfstack**, a Java 21 command-line tool. It reads one YAML file, resolves EAR artifacts from the local Maven repository or Nexus, groups services by WildFly and Java version, and runs one WildFly container per group with datasources and JMS configured.

**For the coding agent (Claude Code):**

- Build in the order given in *Milestones*. Do not start a milestone before the previous one meets its acceptance criteria.
- Sections marked **MISSING:** name facts nobody has supplied yet. Never invent a value for them. Implement the default stated next to the marker, make it configurable, and add a `TODO(MISSING-<id>)` comment that points to the matching entry in *Missing information*.
- Library versions are deliberately not pinned in this doc. At project start, pin each dependency to the latest stable release on Maven Central and record it in the parent POM (**MISSING-01**).
- Keep the generated files (Dockerfiles, CLI scripts, compose file) human-readable. Users will debug them by hand.
- The tool must behave the same on Windows, macOS (Intel and Apple Silicon) and Linux (x86-64 and arm64). See *Cross-platform requirements*.
- Suggested first step: copy this doc into the repository as `docs/DESIGN.md`, and create a short `CLAUDE.md` that points to it and lists the build and test commands.

## Status

On 23 December 2026, milestones 0 to 6 are built and work with three sample services on an Apple Silicon Mac. None is formally accepted yet: that needs the real EARs, Linux, Windows and CI.

| # | Built | Still to confirm |
| --- | --- | --- |
| 0 | Project skeleton, formatting, CI workflow | CI has never run: the project is not in a git repository yet |
| 1 | `inspect`; checked on public EARs | A report on the real EARs that the user confirms |
| 2 | `validate`, `resolve`, lock file, mirrors, plain HTTP | The real config and Nexus; the same lock file on two machines |
| 3 | `generate`, `up`, `down`, `status` | The oldest real service, and real x86-64 Linux; x86-64 ran only under emulation |
| 4 | `plan`, all checks, all three WildFly ranges, XA datasources, official images | The real config; the integration tests on Linux |
| 5 | `redeploy`, `logs`, `up --dev`, port check, admin console, app image | The manual smoke test on Windows and on a Mac, with an image built by CI |
| 6 | Components of type container, component addresses, system properties per service | A database or other component that the real services need |

- **Tests:** 283 unit tests pass. A separate integration test sends a message through ActiveMQ's resource adapter on WildFly 10, 23 and 42, and reaches all three through the proxy. Two others start real WildFly 10, 26 and 42 servers with PostgreSQL. They also cover environment variables, an external network, volumes and a database component.
- **Samples:** billing (WildFly 10, Java 8), orders (26, Java 11) and shipping (33, Java 17) run together with a PostgreSQL component, each with its own database connection and queue.
- **Next:** the user wants a shared broker and room for other kinds, such as Kafka. Components are built; the two brokers are planned in *Shared Artemis broker* and *Kafka broker*.
- **Biggest open risk:** no real service has run yet. Running `inspect` and `validate` on the real EARs comes before milestone 7.

## Differences from this spec

Where the code and the sections below disagree, the code and this table are right. The full list is in the *Implementation log* of `docs/DESIGN.md`.

| Area | Built as | Why |
| --- | --- | --- |
| Debug port | Passed to `standalone.sh --debug`, published on 127.0.0.1 only | `jboss-cli.sh` also reads `JAVA_OPTS`, so health checks would want the same port |
| Self-built base image | Docker unpacks WildFly in a separate build stage | `tar` fails when x86-64 is emulated on Apple Silicon |
| `redeploy` | Undeploys the old EAR first, so the service is briefly down | An old marker file could be mistaken for the new result |
| `up --dev` | Always starts fresh containers | The EARs are not in the image |
| JMS entries in CLI scripts | Always written as a list | WildFly 10 rejects a single quoted name |
| Deployment scanner | Checks every second, not every five | `redeploy` took 8 seconds instead of 15 |
| Nexus login over plain HTTP | Needs `nexus.allowInsecureHttp: true` | The password travels unencrypted |
| `--offline` | Needs `--locked` if a service has no version | “Latest” can only come from Nexus |
| Integration tests | Plain `docker` commands, not Testcontainers | One dependency less |
| User in the self-built image | jboss has id 1000, as in the official images | With different ids, WildFly 10 could not write to a volume shared with newer servers |

## Overview

wfstack turns one config file into a running set of WildFly containers, one per distinct WildFly + Java combination, each with its services deployed and its datasources and JMS destinations configured.

**Goals**

1. Declare in one YAML file which services to deploy, at which version, on which WildFly and Java version, with which datasources and JMS destinations.
2. Resolve every EAR the same way every time: a pinned version comes from the local Maven repository first, then Nexus. No version means the highest release in Nexus.
3. Start as many WildFly containers as the config needs. Services that share a runtime share one container and one WildFly instance.
4. Support WildFly 10 (Java 8) up to current WildFly releases (Java 21).
5. Run on Windows (Docker Desktop with WSL 2), macOS (Intel and Apple Silicon) and Linux (x86-64 and arm64).
6. Make every run reproducible through a lock file.

**Non-goals (for now)**

- Kubernetes, Helm or any production deployment. The output is a Docker Compose stack for development and test.
- Building the EARs. wfstack only consumes artifacts that already exist.
- Managing database schemas or test data.
- Domain mode or WildFly clustering.

**Glossary**

| Term | Meaning |
| --- | --- |
| Service | One deployable EAR, identified by Maven groupId and artifactId |
| Runtime | A named WildFly version + Java version (+ server profile) defined in the config |
| Container | One WildFly instance running one runtime and every service assigned to it |
| Range | A group of WildFly versions that share configuration syntax: `legacy` (10–13), `ee8` (14–26), `jakarta` (27+) |
| Lock file | `wildfly-stack.lock`, which records exactly what was resolved and deployed |
| Self-built image | A WildFly image the tool builds from `eclipse-temurin` plus a WildFly tarball, used when no suitable official image exists |

## Decisions

These are settled. Change them only with the user's agreement.

| Area | Decision |
| --- | --- |
| Language | Java 21, built with Maven, distributed as a `jpackage` app image per OS plus a plain executable JAR |
| Config | One YAML file (`wildfly-stack.yaml`), validated against a JSON Schema shipped in the tool |
| Pinned version | Local Maven repository first, then Nexus |
| No version | Highest release in Nexus, computed from `maven-metadata.xml` `<versions>` with Maven version ordering. The `<release>` field is ignored. SNAPSHOTs are never chosen automatically. |
| After choosing a version | Use the local copy if it exists, otherwise download from Nexus |
| Reproducibility | Lock file with version, source and sha256 per artifact; `up --locked` deploys exactly the lock file |
| Placement | One container per runtime; all services on a runtime share one WildFly instance |
| Images | Official `quay.io/wildfly/wildfly:<ver>-jdk<n>` when the tag exists for the host's CPU architecture; otherwise self-built from `eclipse-temurin:<java>-jdk` plus the WildFly tarball |
| CPU architecture | Native on every host. A runtime may opt into `linux/amd64` emulation only when an EAR contains x86-only native libraries. |
| Server configuration | jboss-cli scripts run with `embed-server` while the image is built; one template set per range |
| Datasources | Declared per service; JDBC drivers resolved from Maven coordinates like EARs |
| JMS | Declared per service; embedded Artemis by default; a shared Artemis broker is planned as a component |
| Orchestration | Generated `docker-compose.yml`, run with `docker compose` |
| Secrets | Never written to files or images. The config refers to environment variables; WildFly reads them at runtime through `${env.X}` expressions. |
| Admin console | Optional, on a port set in the config, reachable only from the developer’s own computer |

## Architecture

wfstack is a straight pipeline of eight stages. Each stage takes the previous stage's output as immutable records and is one package in the code, so commands simply stop at different points.

*Diagram: One config file becomes one WildFly container per runtime (wfstack pipeline · 8 stages, inputs left, outputs right)*

Inputs\
Pipeline stages\
Outputs\
Load + validate · YAML, schema, env references\
Resolve artifacts · pinned: local first, else Nexus\
Inspect EARs · bytecode, JMS, JNDI, natives\
Check compatibility · C1 to C13; errors stop the run\
Plan containers · one per runtime, plus ports\
Generate files · templates per WildFly range\
Build images · official or self-built base\
Start + health-check · compose up, CLI checks\
wildfly-stack.yaml · services, runtimes, drivers\
\~/.m2, then Nexus · EARs and JDBC drivers\
Base images · quay.io/wildfly, temurin\
wildfly-stack.lock · version, source, sha256\
Inspect report · table or --json\
.wfstack/build/ · Dockerfiles, CLI, compose\
WildFly containers · one per runtime

`validate` stops after the checks, `plan` after planning, `generate` after writing files; `up` runs every stage.

**Data passed between stages**

| From → to | Type | Contents |
| --- | --- | --- |
| Load → Resolve | `StackConfig` | Parsed, schema-valid config with env references still unresolved |
| Resolve → Inspect | `ResolvedStack` | Config + one `ResolvedArtifact` (coordinates, file path, source, sha256) per service and driver |
| Inspect → Check | `List<EarReport>` | One report per EAR (see *EAR inspection*) |
| Check → Plan | `List<Finding>` | Errors and warnings; any error stops here |
| Plan → Generate | `StackPlan` | One `ContainerPlan` per runtime |
| Generate → Build | `BuildLayout` | Paths of the build folder, every Dockerfile and the compose file, plus image tags |
| Build → Start | image tags | Built or already present images |
| Start → user | `StackStatus` | Per container and service: health, deployment status, datasource tests, URLs |

## Commands

The tool is one executable, `wfstack`, built with picocli. Every command takes `-f, --file <path>` (default `./wildfly-stack.yaml`) and `--work-dir <path>` (default `./.wfstack`).

| Command | Pipeline stages | Output | Exit code |
| --- | --- | --- | --- |
| `inspect [<ear-file or service>...]` | Resolve (if a service name is given), inspect | Table per EAR; `--json` writes machine-readable output | 0, or 1 on read errors |
| `validate` | Load, validate, compatibility checks (no downloads; uses cached EARs if present) | List of errors and warnings | 0 clean, 2 warnings only, 1 errors |
| `resolve` | Load, resolve | Downloads into the cache; writes `wildfly-stack.lock` | 0 or 1 |
| `plan` | Load, resolve, inspect, check, plan | Container table: runtime, image, services, ports, datasources, JMS, memory total. Writes nothing to Docker. | 0 or 1 |
| `generate` | Everything up to file generation | Writes `.wfstack/build/` (Dockerfiles, CLI scripts, compose file) | 0 or 1 |
| `up [--locked] [--dev] [--no-build]` | Full pipeline, then build, start, health checks | Status table | 0 healthy, 3 started but unhealthy, 1 failed |
| `down [--volumes]` | `docker compose down` |  | 0 or 1 |
| `status` | Health and deployment checks on running containers | Status table | 0 or 3 |
| `logs <service or container> [-f]` | `docker compose logs` | Log stream |  |
| `redeploy <service>` | Re-resolve one service, replace its EAR in the running container | Status line | 0 or 1 |

**Global options:** `--verbose` (print every external command and HTTP request), `--no-color`, `--offline` (local repository and cache only; fail if Nexus would be needed).

**Rules:**

- Every command that calls Docker prints the exact command line with `--verbose`, so users can rerun it by hand.
- Error messages name the config file, line and column when the problem comes from the config.

## Configuration file

One YAML file, `wildfly-stack.yaml`, describes the whole stack. The schema lives in the tool at `src/main/resources/schema/wildfly-stack.schema.json` and is applied before anything else runs.

**Full example**

```yaml
version: 1                                   # config format version

nexus:
  repositories:                              # full base URLs, searched in order
    - https://nexus.example.com/repository/maven-public/
  credentials:
    fromSettingsXml: nexus                   # <server><id> in settings.xml
    # or: env: { user: NEXUS_USER, password: NEXUS_PASS }
  excludeVersions: ['.*-RC\d+', '.*-M\d+']   # regexes, applied when picking latest

localRepository: auto                        # auto = settings.xml <localRepository>, else ~/.m2/repository

ports:
  http: 8080                                 # first container; next ones count up
  management: 9990
  debug: 8787                                # only used with --dev

managementConsole:                           # optional; leave out for no admin user
  enabled: true
  user: ${env:WF_ADMIN_USER}
  password: ${env:WF_ADMIN_PASS}

messaging:
  mode: embedded                             # embedded | broker

runtimes:
  wf10-j8:  { wildfly: 10.1.0.Final, java: 8 }
  wf26-j11: { wildfly: 26.1.3.Final, java: 11 }
  wf33-j17: { wildfly: 33.0.2.Final, java: 17, profile: standalone-full.xml }
  # optional per runtime: image: <custom image>, platform: auto | linux/amd64,
  #                       javaOpts: '-Xmx1g', memoryLimit: 1536m, cli: [ ...raw CLI lines... ],
  #                       environment, networks, volumes: see Container planning

drivers:
  postgres:
    gav: org.postgresql:postgresql:42.7.4
    module: org.postgresql
    class: org.postgresql.Driver
    xaClass: org.postgresql.xa.PGXADataSource
  oracle:
    gav: com.oracle.database.jdbc:ojdbc11:23.5.0.24.07
    overrides: { java8: com.oracle.database.jdbc:ojdbc8:23.5.0.24.07 }
    module: com.oracle
    class: oracle.jdbc.OracleDriver
    xaClass: oracle.jdbc.xa.client.OracleXADataSource

services:
  - name: orders
    artifact: com.acme:orders-ear            # groupId:artifactId[:classifier]; type is always ear
    version: 2.4.1                           # optional
    runtime: wf33-j17
    datasources:
      - name: OrdersDS
        jndi: java:jboss/datasources/OrdersDS
        driver: postgres
        url: jdbc:postgresql://host.docker.internal:5432/orders
        user: ${env:ORDERS_DB_USER}
        password: ${env:ORDERS_DB_PASS}
        pool: { min: 5, max: 30 }
        xa: false
    jms:
      queues:
        - name: OrdersQueue
          jndi: [java:/jms/queue/OrdersQueue, java:jboss/exported/jms/queue/OrdersQueue]
      topics:
        - name: OrderEvents
          jndi: [java:/jms/topic/OrderEvents]
    cli:                                     # escape hatch: raw jboss-cli lines for this service
      - /system-property=orders.mode:add(value=test)

  - name: billing
    artifact: com.acme:billing-ear
    runtime: wf10-j8
    datasources:
      - { name: BillingDS, jndi: java:/jdbc/BillingDS, driver: oracle,
          url: 'jdbc:oracle:thin:@//ora-dev:1521/BILL',
          user: '${env:BILLING_DB_USER}', password: '${env:BILLING_DB_PASS}' }
```

**Field rules**

| Field | Required | Rule |
| --- | --- | --- |
| `version` | yes | Must be `1` |
| `nexus.repositories` | yes, unless every service is pinned and present locally | Absolute http(s) URLs ending in `/` (add it if missing) |
| `runtimes.<name>.wildfly` | yes | Must match `\d+\.\d+\.\d+\.Final` |
| `runtimes.<name>.java` | yes | One of 8, 11, 17, 21 (extendable list in code) |
| `runtimes.<name>.profile` | no | Default `standalone.xml`; forced to `standalone-full.xml` if any service on the runtime declares JMS, or the runtime has resource adapters |
| `services[].name` | yes | Unique; lowercase letters, digits and hyphens (used in container and file names) |
| `services[].artifact` | yes | `groupId:artifactId` or `groupId:artifactId:classifier` |
| `services[].version` | no | Omitted or `latest` = latest release from Nexus |
| `services[].runtime` | yes | Must name a key in `runtimes` |
| `datasources[].driver` | yes | Must name a key in `drivers` |
| `datasources[].jndi` | yes | Must start with `java:` |
| Any value |  | `${env:NAME}` is a reference to an environment variable; see *Environment variables in values* |

**Environment variables in values**

`${env:NAME}` works in every value, but not in keys. Who reads the value decides what happens to it:

| Read by | Values | What happens |
| --- | --- | --- |
| WildFly or Docker Compose, when the containers start | `environment`, `systemProperties`, `cli`, `javaOpts`, `volumes` of runtimes and components, `command` and `ready` of components, `url`, `user` and `password` of datasources and their templates, `properties` of resource adapters, the admin console's login | The reference stays, so the value never gets into a generated file |
| wfstack | All others, such as versions, images, ports and repositories | Filled in once while loading, before the schema check. The value may appear in generated files and in the lock file |

- Numbers and yes/no settings are converted, so `java: ${env:JAVA}` works.
- A variable that is not set, or that is empty where wfstack reads it, is an error at the line of the reference.
- The list of the first kind is in `EnvironmentReferences`. A new setting that may hold a secret must be added there.

**Modules, resource adapters, WAR files and datasource templates**

```yaml
modules:                                   # server modules, for the runtimes that list them
  acme-login:
    name: com.acme.login                   # what EARs depend on; com.acme.login:2 for slot 2
    jars: [com.acme:login:1.4, ./lib/login-extra.jar]
    dependencies: [javax.api, org.picketbox]

resourceAdapters:
  mq:
    artifact: com.acme.mq:mq-jmsra:9.3     # or ./lib/mq.rar
    fileName: mq.jmsra.rar                 # deployed under exactly this name; default <artifactId>.rar
    transactionSupport: XATransaction      # optional: NoTransaction, LocalTransaction
    defaultForBeans: true                  # message-driven beans that name no adapter use this one
    properties: { traceEnabled: false }    # of the adapter itself
    connectionFactories:
      - name: OrdersCF
        jndi: java:/jms/OrdersCF
        class: com.acme.mq.ManagedConnectionFactoryImpl
        properties: { hostName: mq.example.com, port: 1414, password: '${env:MQ_PASS}' }
        pool: { min: 0, max: 20 }
    adminObjects:
      - name: OrdersQueue
        jndi: java:/jms/queue/Orders
        class: com.acme.mq.QueueProxy
        properties: { baseQueueName: ORDERS.IN }

datasourceTemplates:
  main:                                    # any setting of a datasource except name
    driver: postgres
    jndi: java:/jdbc/{name}                # {name} becomes the datasource's name, here and in url
    url: jdbc:postgresql://db.example.com/app?ApplicationName={name}
    pool: { min: 0, max: 10 }

runtimes:
  wf10-j8: { wildfly: 10.1.0.Final, java: 8, modules: [acme-login], resourceAdapters: [mq] }

services:
  - name: shop
    artifact: com.acme:shop
    type: war                              # default ear
    fileName: shop.war                     # optional; default <artifactId>.war
    runtime: wf10-j8
    datasources:
      - { name: ShopDS, template: main, user: '${env:SHOP_USER}', password: '${env:SHOP_PASS}' }
```

- **JARs and RARs** are Maven coordinates (`group:artifact:version[:classifier]`) or a path that starts with `./`, `../`, `/`, `~/` or a drive letter. Both are in the lock file.
- **Modules** are written as `module.xml` plus JARs below WildFly's `modules` folder, not with `module add`, so they can be read and compared in the build folder.
- **Resource adapters** belong to the server, so all services of a runtime share them. They are part of the image, also with `up --dev`. Property values may hold secrets and are read when WildFly starts.
- **External JMS** (IBM MQ, ActiveMQ) is a resource adapter: connection factories to send with, admin objects for the queues, and `defaultForBeans` or `@ResourceAdapter` for message-driven beans. The broker is an existing one, or a component of type `container`.
- **WAR files** get a name without the version, because WildFly derives the context root from it. An EAR keeps its versioned file name unless `fileName` is set.
- **Templates** are merged before the schema check. A datasource's own settings win, also within `pool`. C5 compares the merged result.

**Proxy**

```yaml
proxy:
  port: 8000                    # on this computer
  image: nginx:1.30-alpine      # optional; this is the default
```

- An nginx container sends each request to the container that has the service, by context root. The path is passed on unchanged.
- The routes come from the EAR reports, so there is nothing else to configure. The WildFly ports stay published.
- The name `proxy` cannot be used for a component or service then.

**Validation errors (fail the run)**

- Unknown keys anywhere (catches typos).
- A service refers to a runtime or driver that does not exist.
- An `${env:NAME}` reference whose variable is not set in the shell or in a `.env` file next to the config.
- Two services on the same runtime declare the same JNDI name (datasource or JMS) with different settings.
- A password or user given as a literal string instead of `${env:...}`. This is a warning in `validate` and an error in `up`, so secrets never end up in generated files.

**MISSING-02:** Whether any services need configuration that this format does not cover (security domains, mail sessions, JNDI bindings, logging, global modules). Resource adapters and modules have settings of their own. Until known, the per-service and per-runtime `cli:` lists are the escape hatch.

## Artifact resolution

A pinned version comes from the local repository if the file exists there, otherwise from Nexus. An unpinned version is the highest release Nexus knows about, then fetched the same way. EARs, JDBC drivers and (optionally) WildFly tarballs all go through this one resolver.

**Algorithm**

```text
resolve(groupId, artifactId, classifier?, extension, version?):
  if version is null:
      if --locked: version = lockfile entry, else fail "not in lock file"
      else:        version = latestRelease(groupId, artifactId)          # Nexus only
  file = localRepo / groupPath / artifactId / version / artifactId-version[-classifier].extension
  if exists(file): return (file, source=local)
  if --offline: fail "not in local repository and --offline is set"
  for repo in nexus.repositories:
      if version ends with -SNAPSHOT: fileName = snapshotFileName(repo, ...)   # see below
      download repo/groupPath/artifactId/version/fileName into the cache
      verify against the .sha1 next to it (fail if it does not match; warn if no .sha1 exists)
      return (cachedFile, source=nexus:<repo>)
  fail "not found in local repository or any Nexus repository" (list the URLs tried)
```

**Latest release**

1. For each repository, fetch `<repo>/<groupPath>/<artifactId>/maven-metadata.xml`. A 404 means "not in this repository".
2. Collect every `<versioning><versions><version>`, across all repositories.
3. Drop versions ending in `-SNAPSHOT` and versions matching `nexus.excludeVersions`.
4. Sort with `org.apache.maven.artifact.versioning.ComparableVersion` and take the highest that has the file. A version without one is skipped with a warning that names it, up to ten times.
5. If `<release>` differs from the result, print both in `plan` output. Nexus sets `<release>` to whatever was deployed last, so a hotfix of an old line deployed after a newer release would otherwise win.

**Pinned SNAPSHOT versions**

- Local: look for `<artifactId>-<version>.ear` in the `-SNAPSHOT` folder, as `mvn install` writes it.
- Nexus: read `<repo>/<groupPath>/<artifactId>/<version>/maven-metadata.xml`, pick the `<snapshotVersion>` with matching extension and classifier, and download `<artifactId>-<value>.ear`.

**Local repository path**

- `localRepository: auto` (the default): read `<localRepository>` from `~/.m2/settings.xml`, else use `~/.m2/repository`. `~` is the user's home folder as Java reports it (`user.home`), which is `%USERPROFILE%` on Windows.
- `plan` prints the path in use. On Windows this matters because the Windows and WSL home folders are different repositories.

**Nexus credentials**

- `fromSettingsXml: <id>`: read `<servers><server>` with that id from `~/.m2/settings.xml`. Encrypted passwords are decrypted using `~/.m2/settings-security.xml`, as Maven 3 does.
- `env:`: read user and password from the named environment variables.
- Send them as HTTP basic auth over HTTPS, or over plain HTTP if the config allows it. Never log them, even with `--verbose`.

**Cache**

Downloads go to `.wfstack/cache/<groupPath>/<artifactId>/<version>/` and are reused on later runs after a checksum check. wfstack never writes into the user's `~/.m2`.

**Lock file** (`wildfly-stack.lock`, JSON, sorted keys so diffs are clean)

```json
{
  "formatVersion": 1,
  "generatedAt": "2026-11-24T22:40:00Z",
  "artifacts": {
    "orders": {
      "coordinates": "com.acme:orders-ear:ear:2.4.1",
      "requestedVersion": "2.4.1",
      "source": "local",
      "sha256": "9f2c..."
    },
    "billing": {
      "coordinates": "com.acme:billing-ear:ear:3.0.7",
      "requestedVersion": null,
      "source": "nexus:https://nexus.example.com/repository/maven-public/",
      "sha256": "41ab..."
    },
    "driver:postgres": { "coordinates": "org.postgresql:postgresql:jar:42.7.4", "source": "nexus:...", "sha256": "..." }
  }
}
```

`up --locked` uses the lock file's versions and fails if a file's sha256 no longer matches. This also catches a local SNAPSHOT that was rebuilt.

**Implementation notes**

- Use `java.net.http.HttpClient` with redirects followed and a 30-second timeout per request, and honour the standard `HTTPS_PROXY`/`https.proxyHost` settings.
- Parse `settings.xml` with `maven-settings-builder` and decrypt passwords with `plexus-sec-dispatcher`.
- Maven Resolver is not needed for these rules. Bring it in only if MISSING-03 turns out to require mirror handling.

**MISSING-03 (answered):** `<mirrors>` in `~/.m2/settings.xml` are honoured with Maven’s `mirrorOf` rules, and Maven 3 encrypted passwords are supported.

**MISSING-04:** The real Nexus base URL and repository name(s), and whether one group repository contains both releases and snapshots.

## EAR inspection

The inspector opens each EAR, including nested WARs, EJB JARs and `lib/` JARs, and produces an `EarReport` that the compatibility checks, the planner and the `inspect` command all use. It is milestone 1 because its output on the real EARs answers most of the open questions in this doc.

**What it detects**

| Finding | How | Used for |
| --- | --- | --- |
| Highest bytecode version | Read the class-file major version of every `.class` (52 = Java 8, 55 = 11, 61 = 17, 65 = 21); report the max and which archive it is in | Check against runtime Java version |
| EE namespace | References to `javax/ejb`, `javax/persistence`, `javax/servlet`, `javax/jms`, `javax/inject` vs the `jakarta/...` equivalents, from constant pools | Check against WildFly range |
| Context roots | `META-INF/application.xml` `<context-root>`; for WARs without one, the WAR file name without `.war`; for web services in an EJB JAR, `<context-root>` in its `META-INF/jboss-webservices.xml` | Clash detection in a shared container; status URLs |
| JMS destinations consumed | `@MessageDriven` activation config (`destination`, `destinationLookup`, `destinationType`); `ejb-jar.xml` and `jboss-ejb3.xml` MDB entries | JMS declaration check; cross-container messaging detection |
| JMS destinations produced | `@Resource(lookup=...)` / `@Resource(mappedName=...)` on fields of type `javax/jakarta.jms.Queue` or `Topic`; `<resource-env-ref>` and `<message-destination-ref>` in descriptors; string constants starting with `java:/jms/` or `java:jboss/exported/jms/` (reported as "possible") | Same |
| Bundled JMS or datasource definitions | Files matching `*-jms.xml` and `*-ds.xml`; `@DataSourceDefinition`; `<data-source>` in `application.xml` / `web.xml` | Warn about duplicates with config-declared resources |
| Datasource lookups | `@Resource(lookup=...)` of type `DataSource`; `persistence.xml` `<jta-data-source>` / `<non-jta-data-source>` | Check every looked-up JNDI name is declared in the config |
| Remote EJB lookups | String constants starting with `ejb:`, and `jboss-ejb-client.xml` / `jboss-ejb-client.properties` | Detect service-to-service EJB calls (MISSING-06) |
| Security domains | `jboss-web.xml` / `jboss-app.xml` `<security-domain>`, `jboss-ejb3.xml` security entries, `@SecurityDomain` | Report for MISSING-02 |
| Native libraries | Entries ending in `.so`, `.dylib`, `.dll`, `.jnilib`; for `.so`, read the ELF header `e_machine` field (62 = x86-64, 183 = AArch64) | CPU architecture check |
| Module dependencies | `jboss-deployment-structure.xml` `<module name=...>` entries and `Dependencies:` in manifests, unless optional | C14 |
| Resource adapters | `@ResourceAdapter` and `<resource-adapter-name>` in `jboss-ejb3.xml` of message-driven beans | C14; C7 and C10 leave their destinations out |
| Names built at runtime | String constants such as `java:/jdbc/` that are only the start of a name, or have variable parts | Reported, because the lists of names are not complete then |
| Other JNDI names | Complete `java:/...` string constants | Reported as possible lookups |

**Output**

```text
SERVICE  BYTECODE  NAMESPACE  CONTEXT ROOTS     JMS (consumes / produces)        DATASOURCES          NATIVE              ARM64
orders   Java 17   jakarta    /orders, /api     OrdersQueue / OrderEvents        OrdersDS             -                   native
billing  Java 8    javax      /billing          - / BillingQueue                 BillingDS, AuditDS   -                   native
legacy   Java 8    javax      /legacy           - / -                            LegacyDS             netty-epoll x86_64  emulation needed
```

`--json` writes the full `EarReport` list, so the user can paste it back to the agent or into the open questions.

**Implementation notes**

- Open archives with `FileSystems.newFileSystem(path)` (zip filesystem). For nested archives, copy the entry to a temp file and open that, or stream it with `ZipInputStream`.
- Use ClassGraph for annotation and constant-pool scanning (`overrideClasspath` with the extracted archives, `enableAnnotationInfo()`, `enableFieldInfo()`), or ASM `ClassReader` if ClassGraph cannot handle nested archives cleanly. Both work without loading classes.
- Never load or execute classes from an EAR. Treat EAR content as untrusted data.
- Parse XML descriptors with namespace-aware StAX, and disable external entities (XXE).

## Compatibility rules

All checks run in `validate`, `plan` and `up`, before any image is built. Errors stop the run; warnings are printed and the run continues.

**WildFly ranges and Java versions**

Keep this table as data in `src/main/resources/compat-matrix.yaml`, not in code, so it can be corrected without a rebuild.

| Range | WildFly | EE level | Namespace | Java versions accepted | CLI template set |
| --- | --- | --- | --- | --- | --- |
| `legacy` | 10–13 | Java EE 7 | `javax` | 8 | `legacy` |
| `ee8` | 14–26 | Java EE 8 | `javax` | 8, 11 (26: also 17) | `ee8` |
| `jakarta` | 27–34 | Jakarta EE 10 | `jakarta` | 11, 17, 21 (21 from 30) | `jakarta` |
| `jakarta` | 35+ | Jakarta EE 10/11 | `jakarta` | 17, 21 | `jakarta` |

**MISSING-05:** The Java support per WildFly version above is approximate. Before milestone 3, check it against the WildFly release notes for each version actually listed in the config, and correct the YAML file.

**Checks**

| # | Check | Level |
| --- | --- | --- |
| C1 | Runtime Java version not accepted by its WildFly version (matrix above) | Error |
| C2 | EAR bytecode version higher than the runtime's Java version | Error |
| C3 | EAR uses `javax` EE APIs on the `jakarta` range, or `jakarta` APIs on `legacy`/`ee8` | Error |
| C4 | Two services in one container share a context root | Error |
| C5 | Two services in one container declare the same JNDI name with different settings | Error |
| C6 | Same queue or topic name declared with different JNDI entries in one container | Error |
| C7 | Datasource or JMS JNDI name looked up by an EAR but not declared in the config (or bundled in the EAR) | Warning |
| C8 | Resource declared in the config and also bundled in the EAR (`*-ds.xml`, `*-jms.xml`) | Warning |
| C9 | EAR has x86-only native libraries and the host is arm64, and the runtime is not set to `platform: linux/amd64` | Warning on `validate`, error on `up` |
| C10 | A queue is produced in one container and consumed in another while `messaging.mode: embedded` | Error, with the message "set messaging.mode: broker" |
| C11 | Bytecode of a JDBC driver, module JAR or RAR higher than the runtime's Java version (for example ojdbc11 on Java 8) | Error; for a driver with the message "add an overrides.java8 entry" |
| C12 | JDBC URL host is `localhost` or `127.0.0.1` | Warning: inside a container this is the container itself; suggest `host.docker.internal` |
| C14 | An EAR depends on a module, a RAR or another deployment that its runtime does not have. Not checked for a runtime with its own `image` | Warning |
| C15 | Two services on different runtimes have the same context root, and `proxy` is set | Error |
| C13 | Sum of container memory limits above 80% of Docker's total memory (`docker info`) | Warning |

## Container planning

The planner turns the validated config plus the EAR reports into a `StackPlan`: one `ContainerPlan` per runtime that has at least one service. Runtimes with no services are ignored.

**Per container**

| Property | Rule |
| --- | --- |
| Name | `wf-<runtime name>`, e.g. `wf-wf33-j17` |
| Services | Every service whose `runtime` is this runtime, sorted by name |
| Profile | Runtime's `profile`, forced to `standalone-full.xml` if any of its services declares JMS, it has resource adapters, or `messaging.mode` is `broker` |
| Image | See *Image generation* |
| Platform | `auto` = host architecture; `linux/amd64` only if the runtime sets it |
| Datasources | Union of its services' datasources; identical definitions merged, conflicts fail (C5) |
| JDBC drivers | Every driver used by those datasources, with Java-version overrides applied |
| JMS | Union of queues and topics; identical merged, conflicts fail (C6) |
| Extra CLI | Runtime `cli:` lines first, then each service's `cli:` lines in service-name order |
| Environment | Every `${env:NAME}` referenced by its datasources and CLI lines, the variables under `environment`, and `JAVA_OPTS` |
| Memory | `memoryLimit` if set, else `-Xmx` from `javaOpts` + 512 MB, else 1536 MB |

**Ports**

- Containers are sorted by name and numbered 0, 1, 2 and so on, so ports stay stable between runs while the config is unchanged.
- Container *i* publishes HTTP on `ports.http + i`, management on `ports.management + i`, and (with `--dev`) debug on `ports.debug + i`.
- Before `up`, the tool checks each host port is free by binding a `ServerSocket` to it. If one is taken, it fails and names the process if possible, rather than silently moving the port.
- Inside the container, ports stay at WildFly's defaults (8080, 9990, 8787).

**Admin console**

- Switched on with `managementConsole: { enabled: true, user: ${env:WF_ADMIN_USER}, password: ${env:WF_ADMIN_PASS} }`.
- Each container’s console is at `http://localhost:<ports.management + i>/console`. `plan`, `up` and `status` print the addresses.
- The port is published on 127.0.0.1 only.
- The user is created when the container starts, so no password ends up in an image. Anyone who can run `docker inspect` can still read it.

**Container-to-container access**

All containers join one compose network named `wfstack`. Each container is reachable by its container name (for example `wf-wf33-j17:8080`). This is what REST or remote-EJB calls between services must use (MISSING-06).

**Environment, networks and volumes**

All three are optional. Changing variables, networks or a mounted path does not rebuild an image.

```yaml
environment:                       # every container
  APP_STAGE: dev
networks:
  backend:                         # created by up, removed by down
  company: { external: true, name: company-dev }   # exists already
volumes:
  orders-data:                     # kept by down, deleted by down --volumes
runtimes:
  wf33-j17:
    wildfly: 33.0.2.Final
    java: 17
    environment: { TZ: Europe/Athens }
    networks: [company]            # leave out to join every declared network
    volumes:
      - orders-data:/srv/orders
      - ./config/orders:/srv/config:ro
services:
  - name: orders
    environment: { ORDERS_API_KEY: '${env:ORDERS_API_KEY}' }
```

- **Environment:** a service’s value wins over its runtime’s, which wins over the stack’s. Services on one runtime share one server, so different values for the same name are an error.
- **Names that are refused:** `JAVA_OPTS` (use `javaOpts`), variables that wfstack sets itself, and a name that a datasource or `cli:` line already reads with another value.
- **Secrets:** a literal value under a name such as `..._PASSWORD` or `..._TOKEN` gives a warning. `plan` prints names, never values.
- **Networks:** containers always join the stack’s own network as well. Other projects on a shared network should use the full container name, such as `wfstack-<project>-wf-wf33-j17`, because short names can clash between stacks.
- **Volumes:** `source:/target`, with `:ro` for read-only. A source starting with `./`, `/`, `~/` or a drive letter is a path, and must exist; relative paths start at the config file’s folder. Any other source must be declared under `volumes`.
- **Protected folders:** mounting over WildFly’s `deployments` or `configuration` folder is an error, because it would hide generated files.
- **External networks and volumes** must exist before `up`, which otherwise prints the command that creates them. wfstack never removes them.

## Image generation

Each container gets its own image, built locally from a generated build folder. Official WildFly images are used when they exist for the host's CPU architecture; otherwise the tool builds a WildFly base image itself from Eclipse Temurin.

**Choosing the base image**

1. If the runtime sets `image:`, use it as is. It must use the same layout as the official image (below).
2. Else, if WildFly major version is 26 or higher, try `quay.io/wildfly/wildfly:<version>-jdk<java>`. Run `docker buildx imagetools inspect --raw <image>` and check its platform list includes the target platform. Cache the answer in `.wfstack/cache/image-platforms.json` for 24 hours.
3. Else (older WildFly, missing tag, or missing architecture): build the self-built base image `wfstack/wildfly-base:<version>-jdk<java>` once, and reuse it from the local Docker image cache.

**Common image layout** (official and self-built alike, so every later template works with both)

- `JBOSS_HOME=/opt/jboss/wildfly`, owned by user and group `jboss`, and the server runs as `jboss`.
- Deployments in `$JBOSS_HOME/standalone/deployments/`.
- Ports 8080 and 9990 exposed.

**Self-built base image** (template `base/Dockerfile.peb`)

```dockerfile
FROM eclipse-temurin:{{ java }}-jdk
ENV JBOSS_HOME=/opt/jboss/wildfly
RUN groupadd -r jboss && useradd -r -g jboss -m -d /opt/jboss jboss
COPY wildfly-{{ version }}.tar.gz /tmp/
RUN tar xzf /tmp/wildfly-{{ version }}.tar.gz -C /opt/jboss \
 && mv /opt/jboss/wildfly-{{ version }} $JBOSS_HOME \
 && rm /tmp/wildfly-{{ version }}.tar.gz \
 && chown -R jboss:jboss /opt/jboss
USER jboss
EXPOSE 8080 9990
CMD ["/opt/jboss/wildfly/bin/standalone.sh", "-b", "0.0.0.0", "-bmanagement", "0.0.0.0"]
```

The tool downloads the WildFly tarball itself and places it in the build folder, so the image build needs no internet access and produces the same result every time.

- Default download URL template: `https://github.com/wildfly/wildfly/releases/download/{version}/wildfly-{version}.tar.gz` for WildFly 25 and later, `https://download.jboss.org/wildfly/{version}/wildfly-{version}.tar.gz` for older versions. Both are configurable.
- Optional: `wildflyDistribution: { gav: org.wildfly:wildfly-dist:{version}:tar.gz }` in the config, so it resolves from Nexus like any other artifact.

**MISSING-07:** Whether developer and CI machines can reach github.com and download.jboss.org, or whether WildFly distributions must come from Nexus. Default: try the public URLs.

**Per-container image** (template `container/Dockerfile.peb`; build folder `.wfstack/build/<container>/`)

```dockerfile
FROM {{ baseImage }}
USER root
COPY --chown=jboss:jboss drivers/ /tmp/wfstack/drivers/
COPY --chown=jboss:jboss configure.cli /tmp/wfstack/configure.cli
USER jboss
RUN $JBOSS_HOME/bin/jboss-cli.sh --file=/tmp/wfstack/configure.cli \
 && rm -rf $JBOSS_HOME/standalone/configuration/standalone_xml_history \
           $JBOSS_HOME/standalone/data $JBOSS_HOME/standalone/log $JBOSS_HOME/standalone/tmp
COPY --chown=jboss:jboss deployments/ $JBOSS_HOME/standalone/deployments/
CMD ["/opt/jboss/wildfly/bin/standalone.sh", "-b", "0.0.0.0", "-bmanagement", "0.0.0.0", "-c", "{{ profile }}"]
```

- Driver JARs stay in `/tmp/wfstack/drivers/` after the CLI step only if `module add` copies them; the template must not delete them before the CLI script has run. Verify on all three ranges in milestone 4.
- In `--dev` mode the `COPY deployments/` line is left out; EARs are copied in with `docker cp` after start (see *Orchestration*).
- In `--dev` mode the start script passes `--debug *:8787` to `standalone.sh`. On Java 8 the address is written as `8787`, without `*:`.

**Image tags and rebuilds**

Tag each per-container image `wfstack/<container>:<hash>`, where `<hash>` is the first 12 hex digits of a SHA-256 over: base image name and digest, the rendered Dockerfile, the rendered CLI script, and every driver and EAR sha256. If an image with that tag exists, skip the build.

## Server configuration (jboss-cli)

Each container's server configuration is one generated `configure.cli` script, run offline with `embed-server` during the image build. One template set exists per range (`legacy`, `ee8`, `jakarta`); they differ only where WildFly differs.

**Script structure** (template `cli/<range>/configure.cli.peb`)

```text
embed-server --std-out=echo --server-config={{ profile }}

# 1. JDBC driver modules and drivers
module add --name={{ d.module }} --resources=/tmp/wfstack/drivers/{{ d.jarName }} --dependencies={{ moduleDeps }}
/subsystem=datasources/jdbc-driver={{ d.key }}:add(driver-name={{ d.key }},driver-module-name={{ d.module }},driver-class-name={{ d.class }}{% if d.xaClass %},driver-xa-datasource-class-name={{ d.xaClass }}{% endif %})

# 2. Datasources (non-XA)
data-source add --name={{ ds.name }} --jndi-name={{ ds.jndi | cli }} --driver-name={{ ds.driver }} \
  --connection-url={{ ds.url | cli }} --user-name={{ ds.user | cli }} --password={{ ds.password | cli }} \
  --min-pool-size={{ ds.pool.min }} --max-pool-size={{ ds.pool.max }} --enabled=true \
  {% if d.validConnectionChecker %}--validate-on-match=true --valid-connection-checker-class-name={{ d.validConnectionChecker }} --exception-sorter-class-name={{ d.exceptionSorter }}{% endif %}

# 2b. XA datasources: xa-data-source add with --xa-datasource-properties (URL property name per driver)

# 3. JMS (embedded mode)
jms-queue add --queue-address={{ q.name }} --entries={{ q.jndi | join(',') }}
jms-topic add --topic-address={{ t.name }} --entries={{ t.jndi | join(',') }}

# 4. Extra CLI lines (runtime first, then services by name)
{{ extraCli }}

stop-embedded-server
```

**Differences per range**

| Item | `legacy` (10–13) | `ee8` (14–26) | `jakarta` (27+) |
| --- | --- | --- | --- |
| Driver module dependencies | `javax.api,javax.transaction.api` | `javax.api,javax.transaction.api` | `javax.api,jakarta.transaction.api` |
| `module add` | Available | Available | Deprecated in newer releases but still works. Keep using it; log the warning. |
| Datasource password | `--password` | `--password` | `--password` (credential stores out of scope) |
| JMS commands | `jms-queue add` / `jms-topic add` | Same | Same |

**Secrets in CLI scripts**

Config values `${env:NAME}` are rendered into the script as the WildFly expression `${env.NAME}`, never as the value. WildFly reads the variable when the server starts, and compose passes it into the container. The default `jboss-cli.xml` does not resolve expressions in commands, so the literal expression is stored in `standalone*.xml`. Add a test that the stored XML contains `${env.` and no secret.

**Quoting (`cli` filter)**

JDBC URLs can contain characters that break CLI parsing: `=`, `,`, `(`, `)` and spaces, as in Oracle descriptor URLs like `jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS=(PROTOCOL=TCP)(HOST=ora)(PORT=1521))(CONNECT_DATA=(SERVICE_NAME=BILL)))`. The `cli` filter wraps every value in double quotes and escapes `\` and `"`. Unit-test it with that URL on all three ranges in milestone 4.

**Driver configuration additions** (optional keys under `drivers.<key>`)

- `validConnectionChecker` and `exceptionSorter` class names. Ship defaults for PostgreSQL, Oracle, SQL Server and MySQL in `src/main/resources/driver-defaults.yaml`.
- `xaUrlProperty`: the XA datasource property that takes the URL (`URL` for Oracle, `Url` for PostgreSQL).

**Shared broker mode** (`messaging.mode: broker`)

Not built; `messaging.mode: broker` is rejected with a message. The plan is in *Components* and *Shared Artemis broker*, where `messaging.broker` replaces this setting.

**MISSING-08:** `external-jms-queue` does not exist on WildFly 10, so that version needs a workaround. The spike in milestone 7 must prove it.

## Orchestration, health checks and status

The tool writes one `docker-compose.yml` to `.wfstack/build/` and drives it with the `docker compose` command. It never talks to the Docker API directly, so every step can be repeated by hand.

**Generated compose file** (template `compose/docker-compose.yml.peb`)

```yaml
name: wfstack-{{ stackName }}          # stackName = config file's folder name, sanitised
networks:
  wfstack: {}
services:
  wf-wf33-j17:
    image: wfstack/wf-wf33-j17:3fa91c0d22be
    build: { context: ./wf-wf33-j17 }
    platform: linux/arm64                # always written, set to the planned platform
    container_name: wfstack-wf-wf33-j17
    networks: [wfstack]
    ports: ["8080:8080", "127.0.0.1:9990:9990"]
    environment:
      JAVA_OPTS: "-Xmx1g"
      ORDERS_DB_USER: ${ORDERS_DB_USER}  # value taken from the shell or .env by compose
      ORDERS_DB_PASS: ${ORDERS_DB_PASS}
    mem_limit: 1536m
    extra_hosts: ["host.docker.internal:host-gateway"]
    healthcheck:
      test: ["CMD", "/opt/jboss/wildfly/bin/jboss-cli.sh", "-c", "--command=:read-attribute(name=server-state)"]
      interval: 10s
      timeout: 10s
      retries: 30
      start_period: 30s
```

- Environment values are never written into the compose file. Compose reads them from the shell, or from a `.env` file passed with `--env-file` if one exists next to the config.
- `extra_hosts` is needed on Linux and harmless on Docker Desktop.

**`up` sequence**

1. Run the pipeline through `generate`.
2. Check host ports are free (see *Container planning*).
3. `docker compose -f <file> build` for containers whose image tag does not exist yet.
4. `docker compose -f <file> up -d --remove-orphans`.
5. Wait for every container to report `healthy` (`docker compose ps --format json`), up to `startupTimeout` (default 300 s, configurable).
6. Run the deployment checks below and print the status table.

**Deployment checks** (run with `docker compose exec -T <container> /opt/jboss/wildfly/bin/jboss-cli.sh -c --command=...`)

| Check | CLI command | Pass when |
| --- | --- | --- |
| Server running | `:read-attribute(name=server-state)` | `running` |
| Each EAR deployed | `/deployment=<ear file name>:read-attribute(name=status)` | `OK` |
| Each datasource connects | `/subsystem=datasources/data-source=<name>:test-connection-in-pool` | outcome `success` |
| Each XA datasource connects | `/subsystem=datasources/xa-data-source=<name>:test-connection-in-pool` | outcome `success` |

Parse CLI output with `org.jboss:jboss-dmr` (`ModelNode.fromString`), which reads the output format of every WildFly version from 10 on. A failed datasource test is reported, not fatal: the database may simply be down.

**Status table**

```text
CONTAINER     SERVICE  VERSION  SOURCE  DEPLOYMENT  DATASOURCES               URL
wf-wf10-j8    billing  3.0.7    nexus   OK          BillingDS ok, AuditDS FAIL http://localhost:8080/billing
wf-wf33-j17   orders   2.4.1    local   OK          OrdersDS ok               http://localhost:8081/orders
```

**`redeploy <service>`**

1. Re-resolve the service (respecting `--locked`).
2. `docker cp` the EAR to `/tmp/wfstack/` in its container, then `docker compose exec` a `mv` into `deployments/`. Moving instead of copying keeps WildFly's deployment scanner from reading a half-written file.
3. Wait for `<ear>.deployed` or `<ear>.failed` to appear in `deployments/`, then run that service's deployment checks.
4. Update the lock file entry, and mark the container's image as out of date so the next `up` rebuilds it.

**`--dev` mode**

Same as `up`, but EARs are not baked into images. They are copied in with the `redeploy` steps after the containers are healthy, and the debug port is published. Folder mounts are avoided on purpose, because they are slow on Windows and macOS.

## Cross-platform requirements

The tool must behave the same on five host types: Windows with Docker Desktop (WSL 2 backend, Linux containers), macOS on Apple Silicon and Intel with Docker Desktop, and Linux on x86-64 and arm64 with Docker Engine. Everything below is a hard requirement with a test.

| # | Requirement | Implementation |
| --- | --- | --- |
| X1 | All paths built with `java.nio.file.Path`, never by joining strings with `/` | Code review rule; tests run on Windows CI |
| X2 | Paths inside containers are always POSIX (`/opt/jboss/...`) | Separate `ContainerPath` type or plain strings, never `Path` |
| X3 | Every generated file is written with `\n` line endings and UTF-8, regardless of host | One `GeneratedFileWriter` used everywhere; test asserts no `\r` |
| X4 | Templates are stored with LF in git | `.gitattributes`: `* text=auto eol=lf`, so golden files and Dockerfiles are covered too |
| X5 | No reliance on file permissions from the host | Dockerfiles set permissions explicitly (`chmod`, `--chown`) |
| X6 | Local repository found correctly on each OS | `user.home` + settings.xml; `plan` prints the path |
| X7 | Platform detected from Docker, not from the JVM | `docker info --format '{{.Architecture}}'` mapped to `linux/amd64` or `linux/arm64` |
| X8 | Port availability checked before `up` | Windows reserves port ranges for Hyper-V; failure message suggests `netsh interface ipv4 show excludedportrange protocol=tcp` |
| X9 | Memory check uses Docker's memory, not the host's | `docker info --format '{{.MemTotal}}'`; message mentions `.wslconfig` on Windows and Docker Desktop settings on macOS |
| X10 | No bind mounts of host folders into containers | Use `COPY` at build time and `docker cp` at run time |
| X11 | Long Windows paths work | Java handles them; keep the cache path short (`.wfstack/cache`) and test with a deep groupId |
| X12 | `docker` and `docker compose` found on PATH | Check at start; clear error naming Docker Desktop, Rancher Desktop or Podman Desktop |
| X13 | Colours and box-drawing characters degrade on old Windows consoles | picocli ANSI auto-detection; `--no-color`; plain ASCII tables |

**Apple Silicon and emulation**

- Default platform is the host's. A runtime gets `platform: linux/amd64` only when the user sets it, which they should do only after C9 fires.
- If a runtime runs under emulation, `plan` says so and suggests enabling "Use Rosetta for x86\_64/amd64 emulation" in Docker Desktop.

**Docker Desktop licensing:** Docker Desktop needs a paid subscription in larger companies. The tool only calls the `docker` command, so Rancher Desktop and Podman Desktop (with Docker compatibility enabled) are supported too. **MISSING-09:** which of these the team will use, so it can be included in the CI smoke tests.

## Project structure and tech stack

One Maven module, Java 21, groupId and package root `com.bakalis.wfstack`. Each pipeline stage is one package with a narrow interface, so stages can be tested alone and the agent can build them in milestone order.

**Source layout**

```text
wfstack/
  pom.xml
  .gitattributes                      # LF for templates and scripts (X4)
  CLAUDE.md                           # build/test commands, pointer to docs/DESIGN.md
  docs/DESIGN.md                      # this document
  src/main/java/com/bakalis/wfstack/
    cli/          WfstackCommand + one class per subcommand (picocli)
    config/       StackConfig records, ConfigLoader (YAML + schema + env references)
    resolve/      ArtifactResolver, LocalRepository, NexusClient, MavenMetadata, LockFile, SettingsReader
    inspect/      EarInspector, ClassScanner, DescriptorParser, ElfReader, EarReport
    compat/       CompatibilityChecker, CompatMatrix, Check (C1..C13), Finding
    plan/         Planner, StackPlan, ContainerPlan, PortAllocator
    generate/     Renderer (Pebble), CliEscaper, GeneratedFileWriter, BuildFolderWriter
    docker/       DockerCli (all docker/compose calls), ImagePlatformProbe, HealthChecker, DmrParser
    util/         ProcessRunner, Hashing, Console (tables, colour)
  src/main/resources/
    schema/wildfly-stack.schema.json
    compat-matrix.yaml
    driver-defaults.yaml
    templates/base/Dockerfile.peb
    templates/container/Dockerfile.peb
    templates/cli/{legacy,ee8,jakarta}/configure.cli.peb
    templates/compose/docker-compose.yml.peb
  src/test/java/...                   # mirrors main
  src/test/resources/ears/            # small generated test EARs (see Testing)
```

**Rules for the code**

- Model types are Java records and are immutable.
- All external processes go through `ProcessRunner` and all Docker calls through `DockerCli`. Both are interfaces with fakes for tests.
- All HTTP goes through `NexusClient`, so tests can point it at WireMock.
- No static mutable state. The command classes build the object graph by hand; no dependency-injection framework.
- Fail with a typed `WfstackException` carrying a user-facing message and exit code. Never print a stack trace unless `--verbose` is set.

**Dependencies** (pin each to the latest stable release at project start, MISSING-01)

| Purpose | Maven coordinates |
| --- | --- |
| Command line | `info.picocli:picocli` (+ `picocli-codegen` as annotation processor) |
| YAML and JSON | `com.fasterxml.jackson.core:jackson-databind`, `com.fasterxml.jackson.dataformat:jackson-dataformat-yaml` |
| Schema validation | `com.networknt:json-schema-validator` |
| Version ordering | `org.apache.maven:maven-artifact` (`ComparableVersion`) |
| settings.xml | `org.apache.maven:maven-settings-builder` |
| Password decryption | `org.codehaus.plexus:plexus-sec-dispatcher` (Maven 3 format) |
| Class scanning | `io.github.classgraph:classgraph`, with `org.ow2.asm:asm` as fallback |
| Templates | `io.pebbletemplates:pebble` |
| WildFly CLI output parsing | `org.jboss:jboss-dmr` |
| Logging | `org.slf4j:slf4j-api` + `org.slf4j:slf4j-simple` |
| HTTP, zip, hashing, XML (StAX) | JDK built-ins |
| Tests | `org.junit.jupiter:junit-jupiter`, `org.assertj:assertj-core`, `org.wiremock:wiremock`, `org.testcontainers:testcontainers` + `junit-jupiter` |

**Build and packaging**

- `maven-compiler-plugin` with `<release>21</release>`.
- `maven-shade-plugin` builds `wfstack-<version>-all.jar`, runnable with `java -jar` on any JDK 21+.
- `jpackage` (from JDK 21) runs in CI once per OS and architecture, producing an app image with its own Java runtime: Windows x64, macOS arm64, macOS x64, Linux x64, Linux arm64. Zip each and attach it to the release.
- Formatting: Spotless with google-java-format, enforced in CI.

**MISSING-11:** Where releases are published (GitHub Releases, Nexus raw repository, or an internal share) and whether macOS builds must be signed and notarised. Unsigned app images are blocked by Gatekeeper until the user allows them.

## Testing strategy

Unit tests cover every stage without Docker or network; integration tests start real WildFly containers on Linux CI runners. Real EARs are never committed: tests build small synthetic EARs on the fly.

**Test EAR factory** (`src/test/java/.../TestEars.java`)

Builds EARs in memory with `ZipOutputStream`, using ASM to generate classes with a chosen major version, `javax` or `jakarta` references, `@MessageDriven` annotations and `@Resource` lookups. Options: nested WAR or EJB JAR, `application.xml` with context roots, bundled `*-ds.xml`, and a fake `.so` with an x86-64 or AArch64 ELF header. For integration tests, also produce one deployable EAR per range: a WAR with a JSP or servlet that returns `ok` and looks up its datasource.

**Test levels**

| Level | Scope | Tools | Runs on |
| --- | --- | --- | --- |
| Unit | Config loading and schema errors with line numbers; env references; version ordering; metadata parsing; snapshot file names; checksum handling; every check C1–C13; planner merges and conflicts; port allocation; CLI escaping (including the Oracle descriptor URL); template output (golden files); DMR parsing of WildFly 10 and current output | JUnit 5, AssertJ | Every OS |
| Resolver | Local-first rule, latest-release rule with a misleading `<release>`, 404 handling across repositories, auth, offline mode | WireMock, temp folders as local repository | Every OS |
| Golden files | Rendered Dockerfiles, CLI scripts and compose file for a fixed config, compared to files in `src/test/resources/golden/` | JUnit 5 | Every OS (also proves LF endings on Windows) |
| Integration | `up` on one runtime per range (WildFly 10 / Java 8, 26 / Java 11, latest / Java 21), with a PostgreSQL container as the database and one queue; then deployment checks, `redeploy`, `down` | Testcontainers, the tool's own commands | Linux x86-64 and Linux arm64 |
| Smoke | Full `up` on a Windows Docker Desktop machine and an Apple Silicon Mac, from the released app image | Manual checklist in `docs/SMOKE-TEST.md` | Before each release |

**CI matrix**

- Linux x86-64 and Linux arm64: unit, resolver, golden files, integration.
- Windows and macOS: unit, resolver, golden files. Hosted Windows runners cannot run Linux containers, so the Windows end-to-end check is the manual smoke test.

**MISSING-12:** Which CI system is used (GitHub Actions, GitLab CI, Jenkins) and whether arm64 Linux runners are available there.

## Components

A component is anything that runs next to the WildFly servers, such as a broker or a database. The type `container` is built and runs any image; `artemis` and `kafka` are planned. Every kind plugs in at the same place, so adding Kafka does not touch the code for Artemis.

*Diagram: A component adds a container and tells each WildFly how to reach it (component types · container is built, artemis and kafka are planned)*

components: · one block per broker\
Component type · Checks its own settings · Plans its container · Configures each WildFly · Knows when it is healthy\
Its own container · Compose service, port\
WildFly containers · CLI lines, properties\
Commands · up, status, logs, down\
container · Any image, no code needed\
artemis · JMS between WildFly servers\
kafka · Topics between services

**Config**

```yaml
components:
  orders-db:
    type: container                          # any image; no wfstack code needed
    image: postgres:17-alpine
    port: 5432                               # what other containers use
    publish: ['15432:5432']                  # optional: this computer's port 15432
    environment:
      POSTGRES_USER: ${env:ORDERS_DB_USER}
      POSTGRES_PASSWORD: ${env:ORDERS_DB_PASS}
    volumes: ['orders-db:/var/lib/postgresql/data']
    ready: [pg_isready, -h, localhost]       # usable when this command succeeds
    # also: command, memoryLimit, platform

volumes: { orders-db: }

services:
  - name: orders
    systemProperties:                        # read by the application
      orders.db.host: ${component:orders-db.host}
    datasources:
      - name: OrdersDS
        url: jdbc:postgresql://${component:orders-db.address}/orders
        # jndi, driver, user and password as usual

# Planned for milestones 7 and 8:
#   jms:    { type: artemis, version: 2.57.0, user: ..., password: ... }
#   events: { type: kafka, version: 4.4.0, topics: [ { name: order-events, partitions: 3 } ] }
#   messaging: { broker: jms }               # replaces messaging.mode
```

**The extension point in the code**

```java
public interface ComponentType {
  Integer port(Component component);                 // for ${component:NAME.address}
  List<String> problems(Component component);
  ComponentPlan plan(String name, Component component, StackConfig config, Path configFile);
}
```

**Three levels of extending**

1. **YAML only:** `type: container` runs any image. This covers databases, mail catchers and mock servers.
2. **A new built-in type:** one class, its templates and its tests in this repository. This is for anything that needs WildFly configuration.
3. **Plug-in JARs from outside:** not planned. Loading other people’s code brings version and security questions, and the interface above keeps the option open.

**What the commands do with components**

| Part | Behaviour |
| --- | --- |
| `up` | Starts components first. WildFly starts when every `ready` command succeeds; without one, a started container counts as ready |
| `status` | One line per component. A component that is not running gives exit code 3 |
| `plan`, `logs` | Components included |
| `redeploy` | Works even while a component is down |
| `down` | Removes components and their nameless volumes; volumes from the config stay |
| Port and memory checks | Published ports, and memory limits where set |
| `--offline` | Fails early if a component’s image is not on the computer |
| `${component:NAME.address}` | Becomes `NAME:port` anywhere in the config; `.host` and `.port` give the parts |

Ports are published only on request, because a default such as 5432 is often taken on a developer’s computer. What a component adds to WildFly’s configuration is not part of the interface yet: milestone 7 adds it, once the spike shows what Artemis needs.

**Rules**

- Without `components:`, the generated files stay exactly as they are today. The golden-file tests prove it.
- Secrets follow the existing rule: `${env:NAME}` only, never in a file or an image.
- Component ports are published on 127.0.0.1 only.
- Component data is lost on `down`, unless the config names a volume.

* Two services on one server with different values for the same system property are an error.

## Shared Artemis broker

Planned, not built. One Artemis container carries the messages, so a service on WildFly 10 can send to one on WildFly 42. WildFly 26, 33 and 42 have what this needs; WildFly 10 needs a workaround that must be tried first.

This was read from the server images on 22 December 2026:

| WildFly | Artemis client | Can declare a queue on another broker (`external-jms-queue`) |
| --- | --- | --- |
| 10.1.0 | 1.1.0 | No |
| 26.1.3 | 2.19.1 | Yes |
| 33.0.2 | 2.35.0 | Yes |
| 42.0.0 | 2.57.0 | Yes |

**Design**

- **Broker:** the [`apache/artemis`](https://hub.docker.com/r/apache/artemis/tags) image, 2.57.0, for x86-64 and arm64. The older `apache/activemq-artemis` image stops at 2.44.0.
- **Address prefixes:** 1.x clients need `anycastPrefix=jms.queue.;multicastPrefix=jms.topic.` on the broker’s acceptor, according to the [Artemis upgrade notes](https://artemis.apache.org/components/artemis/documentation/latest/versions.html). WildFly’s own remote destinations use the same prefixes unless [`enable-amq1-prefix`](https://docs.wildfly.org/33/Admin_Guide.html) is false.
- **Each WildFly:** a socket binding and `remote-connector` to the broker. A pooled connection factory on that connector takes over `java:/JmsXA` and `java:jboss/DefaultJMSConnectionFactory`, and message-driven beans use it by default.
- **Queues and topics:** declared under `jms:` exactly as today. With a broker, they are created there and bound in each WildFly with `external-jms-queue` or `external-jms-topic`.
- **WildFly 10:** the queue is declared locally only to get its JNDI name, while the connection factory points to the broker. This is an idea, not a tested result.
- **Check C10** then suggests adding a broker, and is silent when there is one.

**The spike must answer, before any wfstack code is written**

1. Do messages travel in both directions between WildFly 10 and WildFly 42?
2. Does a message-driven bean on WildFly 10 receive from the broker?
3. Does a transaction that covers the database and the broker commit and roll back correctly?
4. How is the acceptor setting passed to the official image without building our own?
5. What happens to an EAR that looks up `java:/ConnectionFactory`? That name stays on the embedded broker, so its messages would never leave the server. If this occurs in the real EARs, it needs a new check.

## Kafka broker

Planned, not built. Kafka is easier than Artemis for wfstack: WildFly needs no messaging configuration, only the broker’s address. The application brings its own Kafka client.

- **Broker:** one [`apache/kafka`](https://hub.docker.com/r/apache/kafka/tags) container, 4.4.0, for x86-64 and arm64. A single node is enough for development.
- **Two addresses:** `events:9092` for the WildFly containers, and a port on 127.0.0.1 for tools on the developer’s computer. Kafka tells clients which address to use, so both must be configured.
- **Topics:** created once the broker is healthy, before WildFly starts.
- **How a service finds it:** a system property or environment variable that the application already reads, set to `${component:events.address}`.
- **Old clients:** Kafka 4 accepts only clients from version 2.1 on ([Kafka upgrade notes](https://kafka.apache.org/40/getting-started/upgrade/)). A new check reads the client version from the EAR and warns before anything starts.
- **WildFly’s own Kafka support:** the reactive messaging modules are in the WildFly 26, 33 and 42 images, but not in WildFly 10. Switching them on is left to `cli:` lines at first.
- **No bridge to JMS:** Kafka and Artemis run side by side. Moving messages between them is the application’s job.

## Milestones

Nine milestones, built strictly in order. 0 to 6 are built (see Status), 7 and 8 are planned. Milestone 1 needs nothing but EAR files, so it can run against the real EARs early and settle most of the open questions before containers are built.

| # | Milestone | Deliverables | Done when |
| --- | --- | --- | --- |
| 0 | Skeleton | `pom.xml` with pinned dependencies, picocli entry point with all subcommands stubbed, `ProcessRunner`, `Console`, Spotless, `.gitattributes`, `CLAUDE.md`, CI running unit tests on Linux, Windows and macOS | `mvn verify` passes on all three OSes; `wfstack --help` lists every command |
| 1 | `inspect` | `inspect` package, `TestEars` factory, table and `--json` output | Every detection in *EAR inspection* has a unit test; running on the real EARs gives a report the user confirms is right |
| 2 | Config and resolver | Config loader, JSON Schema, env references, resolver, Nexus client, settings.xml reader, lock file, `validate` (without EAR checks) and `resolve` | WireMock tests for every rule in *Artifact resolution* pass; `resolve` on the real config produces the same lock file on two different machines |
| 3 | One container end to end | Compatibility checks C1–C3, planner for one runtime, templates for base image, container image, `legacy` CLI and compose; `generate`, `up`, `down`, `status` | The oldest real service (WildFly 10 / Java 8) deploys with its datasources on Linux x86-64 and on an Apple Silicon Mac, and `status` shows `OK` |
| 4 | Full stack | All checks C1–C13, merging and conflicts, port allocation, `ee8` and `jakarta` CLI templates, JMS, XA datasources, official image selection with platform probe, `plan` | `up` on the real config starts every container and every deployment is `OK`; integration tests for all three ranges pass on Linux x86-64 and arm64 |
| 5 | Daily use | `redeploy`, `--dev` (debug port, no baked EARs), `--locked`, `--offline`, memory and port checks, `logs`, `jpackage` builds, `docs/SMOKE-TEST.md` | Manual smoke test passes on Windows Docker Desktop and an Apple Silicon Mac using the released app image |
| 6 | Components | `components:` in the config, the `ComponentType` interface, `type: container`, `systemProperties`, `${component:...}` addresses | The samples’ PostgreSQL runs as a component, and `up`, `status`, `logs` and `down` include it; without `components:`, the generated files do not change |
| 7 | Shared Artemis broker | The spike first, with its answers added to this doc; then the artemis type, its CLI templates per range, and the new behaviour of C10 | A message sent by a service in one container is consumed by a service in another, in both directions between WildFly 10 and 42, also after a redeploy |
| 8 | Kafka broker | The kafka type, topic creation, the client version check, and a sample producer and consumer | Samples on two different WildFly versions exchange a message, and no Artemis or planner code had to change for it |

**Working rules for the agent**

- At the end of each milestone, update the *Missing information* section of `docs/DESIGN.md` with anything learned, and list remaining `TODO(MISSING-...)` markers.
- The user asked for the shared broker on 22 December 2026, so it no longer depends on C10 firing. Start milestones 7 and 8 only when the user says so.

## Missing information

Fourteen facts are still open; MISSING-01, 03, 10 and 17 are answered. None blocks milestones 0–2; each has a default the agent implements until the user answers. Items marked *inspect* will be answered by running milestone 1 on the real EARs.

| ID | Missing | Default until answered | Answered by | Needed by milestone |
| --- | --- | --- | --- | --- |
| MISSING-01 | Exact dependency versions | **Answered:** pinned in `pom.xml` on 22 December 2026 | Agent | 0 |
| MISSING-02 | Server configuration beyond datasources and JMS (security domains, mail, JNDI bindings, logging, global modules, resource adapters) | `cli:` escape hatch per runtime and service | Inspect + user | 4 |
| MISSING-03 | Whether `settings.xml` uses mirrors, and whether its passwords are encrypted | **Answered:** mirrors are honoured, and Maven 3 encryption is supported | User | 2 |
| MISSING-04 | Nexus base URL, repository names, Nexus 2 or 3, group repository with releases and snapshots | Placeholder URL in example config | User | 2 |
| MISSING-05 | Exact Java versions supported by each WildFly version in use | Checked for WildFly 10, 26, 33 and 35; the other rows of the editable matrix are approximate | Agent, from release notes | 3 |
| MISSING-06 | Whether services call each other (remote EJB or REST), and how their target URLs are configured | Shared compose network; no remote-EJB configuration generated | Inspect + user | 4 |
| MISSING-07 | Whether machines can download WildFly from github.com and download.jboss.org | Public URLs; Nexus `wildflyDistribution` option available | User | 3 |
| MISSING-08 | Detailed design of shared broker mode, especially on WildFly 10 | Design drafted in *Shared Artemis broker*; five questions left for the spike | Spike | 7 |
| MISSING-09 | Docker Desktop, Rancher Desktop or Podman Desktop | Docker Desktop | User | 5 |
| MISSING-10 | Maven groupId and Java package root for the tool | **Answered:** `com.bakalis.wfstack` | User | 0 |
| MISSING-11 | Release channel, and whether macOS builds must be signed and notarised | GitHub Releases, unsigned | User | 5 |
| MISSING-12 | CI system, and whether it has arm64 Linux runners | GitHub Actions | User | 0 |
| MISSING-13 | The real list of services, their runtimes, and the WildFly and Java version each needs | Example config only | User + inspect | 3 |
| MISSING-14 | Where the databases are (shared dev servers, the developer's machine, or containers wfstack should start), and which vendors (PostgreSQL, Oracle, SQL Server, other) | External databases reached via JDBC URL; no database containers | User | 3 |
| MISSING-15 | Whether any service uses JMS, and whether any uses an external broker (IBM MQ, an existing Artemis or ActiveMQ) | Embedded Artemis only | Inspect + user | 4 |
| MISSING-16 | Memory each service needs | `-Xmx` from `javaOpts`, else 1536 MB per container | User | 4 |
| MISSING-17 | Whether developers need the WildFly admin console (requires a management user) | **Answered: yes**, on the port set by `ports.management`; see *Admin console* under *Container planning* | User | 5 |
| MISSING-18 | Which services would use Kafka, with which client version, and how they read the broker’s address | Samples only | Inspect + user | 8 |

**Assumptions to confirm** (made in this design without explicit agreement)

- wfstack is a development and test tool, not a production deployment tool.
- A pinned version that exists locally is used even if Nexus has a different file for the same version.
- Downloads are cached in `.wfstack/cache` and never written into `~/.m2`.
- Containers are numbered by name for port assignment, and a port conflict fails the run instead of moving the port.

## Implementation log

Where the code settles or departs from the text above.

- **Dependencies (MISSING-01):** pinned in `pom.xml` on 2026-12-22. `plexus-sec-dispatcher` and `plexus-cipher` stay at 2.0, not latest, because later versions cannot decrypt Maven 3 passwords.
- **`logs`:** `-f` means `--follow`, so `--file` has no short form on this command only.
- **Exit codes:** bad command-line usage returns 1, because `validate` uses 2 for "warnings only".
- **Class scanning:** ASM only; ClassGraph is not used, because constant pools and nested archives are needed.
- **Bytecode:** `META-INF/versions/` and `module-info.class` are ignored, since older JVMs ignore them too.
- **Namespace:** reported separately for application code and bundled libraries. C3 should use the application value. Also counts `enterprise`, `faces` and `ws/rs`.
- **Context roots:** `jboss-web.xml` is used when `application.xml` names none, before falling back to the WAR name.
- **Native libraries:** emulation is needed only if a `.so` has an x86-64 build and no aarch64 build anywhere in the EAR.
- **JSON Schema:** `json-schema-validator` is pinned to 2.x, the line for Jackson 2.
- **Names:** runtime, driver and service names are lowercase letters, digits and hyphens, because they end up in image names.
- **Artifact versions** may be unquoted in YAML: `1.10` stays `1.10`.
- **Plain http:** works without a login. With one, `nexus.allowInsecureHttp: true` is required (except for localhost), because the password travels unencrypted.
- **Credentials** are never sent to the target of a redirect to another server.
- **Mirrors (MISSING-03):** `<mirrors>` in `~/.m2/settings.xml` are honoured with Maven's `mirrorOf` rules, including blocked mirrors. A repository can be written as `{ id: corp, url: ... }` so that mirrors can name it; a plain URL is matched by wildcards only. A mirror uses the `<server>` with its own id. The login from the config is used for a mirror only on the same server. Maven's global `conf/settings.xml` is not read.
- **Lock file source** is the mirror's URL when one is used.
- **Lock file:** left untouched when the artifacts are unchanged, so `generatedAt` causes no diffs. It is named after the config file. `source` still differs between machines if one has the artifact in its local repository.
- **Driver overrides** have their own lock entry, such as `driver:oracle:java8`. Unused drivers are not resolved.
- **`--offline`** uses the cache as well as the local repository, but fails for a service without a version.
- **Locked resolution** exists in `StackResolver`; `up --locked` will use it.
- **Java versions (MISSING-05):** checked against the release announcements for WildFly 10, 26 and 33, and for 35 dropping Java 11. The other rows of `compat-matrix.yaml` are approximate.
- **Base image:** Docker unpacks WildFly in a separate build stage. `tar` inside the image fails when x86-64 is emulated on Apple Silicon. Images for a platform other than the host's have a suffix such as `-amd64`.
- **WildFly checksum:** older releases have no `.sha1` next to the download, so Maven Central's checksum for `org.wildfly:wildfly-dist` is used; it is the same file. `wildflyDistribution` takes either `gav: group:artifact:{version}:tar.gz` or `url`.
- **JAVA_OPTS** replaces WildFly's defaults, so the generated value repeats the non-memory ones before `javaOpts`.
- **Names:** the compose project is `wfstack-<folder>`, plus the config's file name unless it is `wildfly-stack.yaml`. Container names start with the project name, so two stacks can use the same runtime name. Use one `--work-dir` per config.
- **`status` and `down`** read `build/plan.json` from the last run and do not need a valid config.
- **Build folder** is emptied on each run, but only if wfstack created it.
- **Exit code of `up`:** a failing datasource test alone still gives 0; a failed deployment gives 3.
- **Moved forward from milestone 4:** embedded queues and topics on WildFly 10-13, merging of services on one runtime, and port numbering. `up --locked` (milestone 5) also works.
- **Rejected with a message until built:** broker mode (milestone 7).
- **Admin console:** the user is created by `start.sh` when the container starts, so the image has no password. User and password must be `${env:NAME}` references. Anyone who can run `docker inspect` can read them, like the datasource passwords. The port is bound to 127.0.0.1.
- **Shutdown:** `LAUNCH_JBOSS_IN_BACKGROUND=true` lets WildFly receive the stop signal and shut down cleanly.
- **Official images:** looked up with `docker buildx imagetools inspect --raw` for WildFly 26 and later. The answer is kept for 24 hours in `<work-dir>/cache/image-platforms.json`. If the lookup fails, or the image lacks the platform, the image is built here. The digest goes into the image tag, but `FROM` names only the tag.
- **JMS entries** are written as a list, `--entries=["..."]`. WildFly 10 rejects a single quoted name.
- **CLI templates:** `ee8` and `jakarta` differ only in the transaction API module of the driver. The Oracle descriptor URL is stored correctly by WildFly 10, 26 and 42.
- **XA URL property:** `URL` is the default for every driver; it also works for PostgreSQL. `xaUrlProperty` overrides it.
- **C7** ignores names that are only string constants, `java:comp/` names and names with `${`. **C10** is an error for declared producers and a warning for string constants, and is silent if the producer's own container also consumes the queue.
- **Integration test** uses plain `docker` commands instead of Testcontainers, and one JSP that runs on every WildFly.
- **`.env` passwords:** put values with `$`, `"` or `#` in single quotes; wfstack and Docker Compose then read them the same way.

### Milestone 5

- **Debug port:** passed to `standalone.sh --debug` by `start.sh`, not through `JAVA_OPTS` as designed: `jboss-cli.sh` reads `JAVA_OPTS` too, so every health check would have wanted the same port. Published on 127.0.0.1 only, because a debugger can run any code.
- **`up --dev`** always starts fresh containers and then copies the EARs in. `redeploy` is the fast way to change one service.
- **`redeploy`** runs `deploy.sh` in the container as root, because copied files keep the host's owner and permissions. It undeploys the old EAR first, so an old marker file is never taken for the new result; the service is down in between. It replaces only the EAR: other config changes need `up`.
- **After `redeploy`,** the container is listed in `<work-dir>/redeployed.txt`, and the next `up` replaces it. `plan.json` is updated so `status` shows the new version. The lock file changes only on success, and not with `--locked`.
- **Deployment scanner:** checks every second instead of every five, which halved the time of `redeploy`.
- **Port check:** tries to connect and to bind, because macOS allows binding a port that another program has on one address. Ports held by this stack's own containers are fine.
- **`--offline`** needs `--locked` if a service has no version, because "latest" can only come from Nexus.
- **App image:** `packaging/build-app-image.sh`, about 135 MB. It is unsigned (MISSING-11). CI builds one per OS, but has not run yet.
- **CLI arguments:** names are quoted only when needed, because Java loses double quotes in arguments on Windows.

### Environment, networks and volumes (2026-12-23)

- **Values** under `environment` are kept as written, so `1.10` and `true` stay text.
- **User id:** the self-built base image gives `jboss` id 1000, like the official images. With another id, WildFly 10 could not write to a volume shared with newer servers. Remove base images built before this (`docker rmi wfstack/wildfly-base:...`).
- **New volumes** take their owner from the folder in the image, so the container's Dockerfile creates the target folder for `jboss` if it does not exist. Adding a volume therefore builds a new image.
- **Mounted paths** keep the owner and permissions they have on the host. On Linux, WildFly can write to them only if id 1000 may.
- **Keeping queued messages:** mount a volume on `/opt/jboss/wildfly/standalone/data`. The integration test restarts all three ranges with such a volume, but does not check messages.

### Milestone 6 (2026-12-23)

- **Ports:** a component's `port` is for other containers only; `publish` opens one on 127.0.0.1. The plan was to always publish it, but 5432 is often taken.
- **`${component:...}`** is replaced as text before the config is bound, so it works in every value.
- **Networks:** components join only the `wfstack` network, and the top-level `environment` does not reach them.
- **`ComponentType`** has no part for WildFly configuration yet. Milestone 7 adds it.
- **PostgreSQL's `ready`** is `pg_isready -h localhost`. Without `-h`, it succeeds during the first start, before the database accepts connections from outside.
- **`down`** first runs `docker compose rm --stop --force --volumes`, which removes only nameless volumes. The `postgres` image creates one on each start, and `down` alone leaves it behind.
- **Old `plan.json` files** have no components; they are read as an empty list.

### Environment variables in values (2026-12-23)

- **One place:** `EnvironmentReferences` checks and fills in every `${env:NAME}` before the schema check. Before, only repositories, `localRepository` and mounted paths did so, each on its own.
- **Order:** variables first, then the schema, then `${component:...}`. A bad value is therefore reported like one written in the file, with the variable's name and without the value.
- **When a value cannot be filled in,** the rules that link several parts of the config are not checked until it is fixed.

- **System properties in the build:** WildFly resolves a system property when it is added, also while the image is built, where the variables do not exist. The `RUN` line therefore sets those that `systemProperties` and `cli` use to `set-at-start`. The configuration stores only the reference, so the real value is read at startup.

### Modules, resource adapters, WAR files, templates (2026-12-23)

- **Profile:** a runtime with resource adapters gets `standalone-full.xml`. In `standalone.xml`, applications do not see the JMS API, so a message-driven bean fails to deploy even if its broker is elsewhere.
- **Modules** are plain folders with a `module.xml` (schema 1.3, which all supported versions read). Changing a JAR builds a new image, as with drivers.
- **RARs** are in the image next to the applications' folder, so `up --dev` and `redeploy` leave them alone. `status` prints them below the table, and a failed one makes the stack unhealthy.
- **C14** uses `stock-modules.txt`: the modules of one release of each major version from 10 to 42. `java.*` and `jdk.*` count as present from WildFly 14 on. It is a warning only, because feature packs and `cli` lines can add modules.
- **C7 and C10** skip message-driven beans that an adapter serves, because their destination is then a name at the broker.
- **Names built at runtime** are only reported by `inspect`. A warning in `validate` would be there on every run, with nothing to fix.
- **Latest release:** a missing file is skipped, but a failed download is still an error, so a Nexus problem cannot select an older version.
- **WAR names** have no version, so the context root is the same for each version. `plan.json` still calls the field `earName`.
- **Tested with ActiveMQ** (5.16 for `javax`, 6.1 for `jakarta`), in `ExternalJmsIT`. IBM MQ was not tried: its container needs a licence that the user must accept.

### Proxy (2026-12-23)

- **Image:** `wfstack/proxy:<hash>` is nginx plus the generated `nginx.conf`. A mounted file would fail on a remote Docker, and Compose does not notice when its content changes.
- **Names are looked up for each request** with Docker's name server, because `up` can give a WildFly container another address while the proxy keeps running.
- **`Host`** is passed on with the port, because WildFly builds redirects from it. The `Upgrade` header is passed on for WebSockets only: Java clients offer HTTP/2 with it, and newer WildFly versions then leave out the redirect from `/orders` to `/orders/`.
- **Web services in EJB JARs** have a context root without any WAR, in `jboss-webservices.xml`. The inspector reads it, so the proxy, C4 and C15 cover it. One that is set with `@WebContext`, or not set at all, is not found yet.
- **Context roots** come from the EARs, so they are quoted in `nginx.conf` and cannot add settings to it.
- **`redeploy`** copies the new `nginx.conf` in and reloads nginx if a context root changed. The next `up` replaces the container.
- **Not included:** HTTPS, routing by host name, routes to components.
