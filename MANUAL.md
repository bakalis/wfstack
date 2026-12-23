# wfstack manual

For installing and a first run, see [README.md](README.md).

- [How it works](#how-it-works)
- [Daily work](#daily-work)
- [Commands](#commands)
- [The config file](#the-config-file)
- [Secrets and the .env file](#secrets-and-the-env-file)
- [Where artifacts come from](#where-artifacts-come-from)
- [Ports, addresses and the admin console](#ports-addresses-and-the-admin-console)
- [One address for all services](#one-address-for-all-services)
- [Networks and volumes](#networks-and-volumes)
- [Server modules](#server-modules)
- [Resource adapters and external JMS](#resource-adapters-and-external-jms)
- [Components: databases and other containers](#components-databases-and-other-containers)
- [Checks](#checks)
- [Troubleshooting](#troubleshooting)
- [Files that wfstack writes](#files-that-wfstack-writes)

## How it works

- A **service** is one EAR or WAR.
- A **runtime** is a WildFly version with a Java version. Each runtime that has services becomes one
  container named `wf-<runtime>`, and its services share that server.

`up` finds the EARs and drivers, checks them, writes Docker files into `.wfstack/build/`, builds the
images, starts the containers, and waits until WildFly and all deployments are ready.

For WildFly 26 and later the official image is used, if there is one for your computer's processor.
Otherwise wfstack builds an image from the WildFly download and Eclipse Temurin.

## Daily work

**Try a change to one application**

    mvn install                  # in the application's project
    wfstack redeploy orders      # in the folder of wildfly-stack.yaml

The service must use the version you just built, for example `version: 2.5.0-SNAPSHOT`. A service
without a version, or with `version: latest`, always means the latest release in Nexus. The application is down for a moment while
it is replaced. For any other change, such as a new datasource, run `wfstack up` again; it only
replaces the containers that changed.

**Debug**

    wfstack up --dev

This starts new containers with a debug port each. The ports are printed at the end: 8787 for the
first container, then 8788 and so on. Attach your IDE to `localhost` with that port. A plain
`wfstack up` closes the ports again.

**Give a colleague the same versions**

`up`, `generate` and `resolve` write `wildfly-stack.lock`. Commit it. Your colleague then runs:

    wfstack up --locked

This deploys exactly the recorded files, and fails if one of them has changed.

**Work without a network**

    wfstack --offline up --locked

This works if everything was downloaded and built before.

## Commands

All commands read `wildfly-stack.yaml` in the current folder, unless `inspect` is given files.

| Option | Meaning |
| --- | --- |
| `-f`, `--file` | Another config file. For `logs`, only `--file` works |
| `--work-dir` | Folder for generated files and downloads; default `.wfstack` |
| `--offline` | Use the local repository and earlier downloads only |
| `--verbose` | Print every external command and web request |
| `--no-color` | Plain output |

Use a separate `--work-dir` for each config file if you keep several in one folder.

| Command | Notes |
| --- | --- |
| `inspect [file or service...]` | Without arguments: every service in the config. `--json` prints everything it found. "Built at runtime" means that the application puts names together itself, so the lists cannot be complete |
| `validate` | Applications that are not on this computer yet are skipped |
| `resolve` | Downloads and updates the lock file |
| `plan` | Shows images, ports, datasources and memory. Starts nothing |
| `generate` | Writes `.wfstack/build/`, including a `docker-compose.yml` you can run yourself |
| `up` | `--dev`: debug ports. `--locked`: only what the lock file lists. `--no-build`: fail if an image is missing |
| `status` | Tests the datasources too |
| `logs <name>` | Of a service, component, container or the `proxy`. `-f` keeps printing. Services on one runtime share a log |
| `redeploy <service>` | Replaces the EAR or WAR only. `--locked` is available too |
| `down` | `--volumes` also deletes the stack's volumes and the data in them |

`status`, `logs` and `down` use the last `up` or `generate`, so they work even if the config has an
error by now.

**Exit codes**

| Code | Meaning |
| --- | --- |
| 0 | Fine. For `up` and `status`, a datasource that cannot connect is only a warning |
| 1 | Failed, or wrong usage |
| 2 | Only from `validate`: warnings but no errors |
| 3 | From `up` and `status`: a server, deployment or component is not healthy |

## The config file

Unknown keys are errors, and problems are reported with their line. Names of runtimes, drivers,
services, networks and volumes use lowercase letters, digits and hyphens.

### Complete example

```yaml
version: 1                               # format of this file, always 1

nexus:
  repositories:                          # searched in this order
    - https://nexus.example.com/repository/maven-public/
    - { id: corp, url: 'https://nexus.example.com/repository/corp/' }
  credentials:
    fromSettingsXml: nexus               # or env: { user: NEXUS_USER, password: NEXUS_PASS }
  excludeVersions: ['.*-RC\d+']          # never picked as the latest release

localRepository: auto
startupTimeout: 300                      # seconds

ports: { http: 8080, management: 9990, debug: 8787 }

managementConsole:
  enabled: true
  user: ${env:WF_ADMIN_USER}
  password: ${env:WF_ADMIN_PASS}

environment:
  APP_STAGE: dev

networks:
  backend:
  company: { external: true, name: company-dev }

volumes:
  orders-data:

runtimes:
  wf10-j8:
    wildfly: 10.1.0.Final
    java: 8
  wf33-j17:
    wildfly: 33.0.2.Final
    java: 17
    javaOpts: '-Xmx1g'
    memoryLimit: 1536m
    environment: { TZ: Europe/Athens }
    networks: [company]
    volumes:
      - orders-data:/srv/orders
      - ./config/orders:/srv/config:ro
    cli:
      - /system-property=app.region:add(value=eu)

drivers:
  oracle:
    gav: com.oracle.database.jdbc:ojdbc11:23.5.0.24.07
    overrides: { java8: 'com.oracle.database.jdbc:ojdbc8:23.5.0.24.07' }
    module: com.oracle
    class: oracle.jdbc.OracleDriver
    xaClass: oracle.jdbc.xa.client.OracleXADataSource

services:
  - name: orders
    artifact: com.acme:orders-ear
    version: 2.4.1
    runtime: wf33-j17
    environment: { ORDERS_API_KEY: '${env:ORDERS_API_KEY}' }
    datasources:
      - name: OrdersDS
        jndi: java:jboss/datasources/OrdersDS
        driver: oracle
        url: jdbc:oracle:thin:@//host.docker.internal:1521/ORDERS
        user: ${env:ORDERS_DB_USER}
        password: ${env:ORDERS_DB_PASS}
        xa: true
        pool: { min: 5, max: 30 }
    jms:
      queues:
        - { name: OrdersQueue, jndi: ['java:/jms/queue/OrdersQueue'] }
      topics:
        - { name: OrderEvents, jndi: ['java:/jms/topic/OrderEvents'] }
  - name: billing
    artifact: com.acme:billing-ear
    runtime: wf10-j8
```

`version`, `runtimes` and `services` are required. Everything else is optional.

### Whole stack

| Key | Default | Meaning |
| --- | --- | --- |
| `nexus.repositories` | none | URLs, or `{ id, url }` so that a mirror in `settings.xml` can refer to it. Needed if a service has no version |
| `nexus.credentials` | none | A `<server>` id from `~/.m2/settings.xml`, or the names of two environment variables |
| `nexus.allowInsecureHttp` | `false` | Allows sending the login over plain `http://` |
| `nexus.excludeVersions` | none | Regular expressions for versions that never count as the latest |
| `localRepository` | `auto` | `auto` takes it from `settings.xml`, else `~/.m2/repository` |
| `startupTimeout` | `300` | Seconds to wait for the servers |
| `ports` | 8080, 9990, 8787 | Ports of the first container |
| `proxy` | none | See [One address for all services](#one-address-for-all-services) |
| `managementConsole` | off | The admin console and its login |
| `environment` | none | Variables for every container |
| `networks`, `volumes` | none | See [Networks and volumes](#networks-and-volumes) |
| `modules`, `resourceAdapters` | none | See [Server modules](#server-modules) and [Resource adapters](#resource-adapters-and-external-jms) |
| `datasourceTemplates` | none | See [Datasource templates](#datasource-templates) |
| `components` | none | See [Components](#components-databases-and-other-containers) |
| `messaging.mode` | `embedded` | The only mode so far; `broker` is planned |
| `wildflyDistribution` | public download | Another source for WildFly: `url: https://.../wildfly-{version}.tar.gz` or `gav: group:artifact:{version}:tar.gz` |

### Runtimes

| Key | Default | Meaning |
| --- | --- | --- |
| `wildfly` | required | Full version, such as `33.0.2.Final` |
| `java` | required | 8, 11, 17 or 21 |
| `profile` | `standalone.xml` | Becomes `standalone-full.xml` if a service has queues or topics, or the runtime has resource adapters |
| `javaOpts` | none | Added to WildFly's own options |
| `memoryLimit` | see right | Such as `1536m` or `2g`. Default: `-Xmx` plus 512 MB, or 1536 MB without `-Xmx` |
| `platform` | `auto` | `linux/amd64` runs x86-64 on an ARM computer, which is slower |
| `image` | chosen for you | Your own base image. It must be laid out like the official WildFly image |
| `environment`, `networks`, `volumes` | none | For this container |
| `modules`, `resourceAdapters` | none | Lists of keys from the top-level `modules` and `resourceAdapters` |
| `cli` | none | `jboss-cli` lines for everything that wfstack has no setting for |

Which Java versions fit which WildFly:

| WildFly | Java | API |
| --- | --- | --- |
| 10–13 | 8 | `javax` |
| 14–25 | 8, 11 | `javax` |
| 26 | 8, 11, 17 | `javax` |
| 27–29 | 11, 17 | `jakarta` |
| 30–34 | 11, 17, 21 | `jakarta` |
| 35 and later | 17, 21 | `jakarta` |

The table was checked against the release notes for WildFly 10, 26, 33 and 35. The other limits are
approximate.

### Drivers

The key under `drivers` becomes the driver's name in WildFly. Do not use `h2` as the key or
`com.h2database.h2` as the module: WildFly has those already, and building the image would fail.

| Key | Meaning |
| --- | --- |
| `gav` | `group:artifact:version` of the driver JAR |
| `module` | Name of the WildFly module to create |
| `class` | Driver class |
| `xaClass` | Needed for datasources with `xa: true` |
| `overrides` | Another JAR for a Java version: `java8`, `java11`, `java17` or `java21` |
| `xaUrlProperty` | Property that takes the URL of an XA datasource; default `URL` |
| `validConnectionChecker`, `exceptionSorter` | Preset for PostgreSQL, Oracle and MySQL. For SQL Server, only the checker is preset |

### Services

| Key | Meaning |
| --- | --- |
| `name` | Used in commands and tables |
| `artifact` | `group:artifact`, or `group:artifact:classifier` |
| `type` | `ear` (default) or `war` |
| `fileName` | Name of the file in WildFly. Default: the EAR's own name, or `<artifactId>.war` |
| `version` | Leave out, or write `latest`, for the latest release in Nexus. Snapshots must be written out |
| `runtime` | One of the runtimes |
| `datasources` | `name`, `jndi`, `driver` and `url` are required; `user`, `password`, `xa`, `pool` and `template` are optional |
| `jms` | `queues` and `topics`, each with a `name` and a list of `jndi` names |
| `environment` | Variables this service needs |
| `systemProperties` | Java system properties, such as `orders.mode: test`. Services on one runtime share them |
| `cli` | `jboss-cli` lines, run after those of the runtime |

Services on one runtime may declare the same datasource or queue, if the settings are the same.

A WAR without its own context root gets one from its file name: `shop.war` is served at `/shop`, and
`ROOT.war` at `/`.

### Datasource templates

Write settings that many datasources share once:

    datasourceTemplates:
      main:
        driver: postgres
        jndi: java:/jdbc/{name}
        url: jdbc:postgresql://db.example.com/app?ApplicationName={name}
        pool: { min: 0, max: 10 }
    services:
      - name: orders
        ...
        datasources:
          - { name: OrdersDS, template: main, user: '${env:DB_USER}', password: '${env:DB_PASS}' }
          - { name: StockDS, template: main, pool: { max: 3 } }

`{name}` in `jndi` and `url` becomes the datasource's name. Settings on the datasource itself win.

### Environment variables

`environment` can stand at the top, on a runtime and on a service. The value on the service wins, then
the one on the runtime. All services of a runtime see all of its variables, because they share one
server. Two services with different values for one name are therefore an error.

Not allowed are `JAVA_OPTS` (use `javaOpts`) and names that wfstack sets itself, such as `JBOSS_HOME`
and `WFSTACK_...`.

## Secrets and the .env file

Write `${env:NAME}` instead of any value, or as part of one. The value comes from your shell, or from
a file named `.env` next to the config. The shell wins.

    ORDERS_DB_USER=orders
    ORDERS_DB_PASS='pa$$ word#1'

Put values with `$`, `"`, `#` or spaces in single quotes.

- The logins of datasources and of the admin console must be written this way, or `up` refuses to
  start.
- Logins, datasource URLs, `properties` of resource adapters, `environment`, `systemProperties`, `cli`, `javaOpts`, `volumes`, and the
  `command` and `ready` of components are not written into generated files or images. The running
  container does have them, so anyone who may use Docker on your computer can read them.
- All other values are filled in by wfstack and may appear in generated files, so do not put secrets
  there. This is meant for settings such as `version: ${env:ORDERS_VERSION}`.
- Keep `.env` out of git.

## Where artifacts come from

1. The local Maven repository, if the file is there.
2. Earlier downloads in `.wfstack/cache/`.
3. The Nexus repositories, in the order of the config.

wfstack never writes to your Maven repository. Downloads are compared with their checksum. Mirrors and
encrypted passwords (Maven 3) in `~/.m2/settings.xml` work as they do in Maven.

The latest release is the highest version number in all repositories. Snapshots and `excludeVersions`
do not count.

## Ports, addresses and the admin console

Containers are sorted by name. The first gets the ports from `ports`, the next ones count up:

| Container | HTTP | Admin console | Debugger, with `--dev` |
| --- | --- | --- | --- |
| `wf-wf10-j8` | 8080 | 9990 | 8787 |
| `wf-wf33-j17` | 8081 | 9991 | 8788 |

A new runtime can therefore move the ports of others. `status` always shows the current addresses.

- **HTTP ports** can be reached from your network, if your firewall allows it.
- **Admin and debug ports** can be reached only from your own computer.
- **Admin console:** `http://localhost:9990/console`, with the login from `managementConsole`. Changes
  made there are lost when the container is replaced; put lasting ones in the config.
- **From a container to your computer:** use `host.docker.internal`, not `localhost`. This matters
  most for database URLs.
- **From one container to another:** use its name and WildFly's own port, such as
  `http://wf-wf33-j17:8080/orders`.

## One address for all services

    proxy:
      port: 8000

This starts an nginx that sends each request to the right WildFly by its path. If `orders` has the
context root `/orders`, it is at `http://localhost:8000/orders`, whichever runtime it is on. `plan` and
`status` list all addresses.

- Paths come from `application.xml`, `jboss-web.xml`, WAR names, and `META-INF/jboss-webservices.xml` in
  EJB JARs. A path that web services get in another way, such as `@WebContext`, is not found yet.
- The ports of the WildFly servers stay open too. Admin consoles and remote EJB calls do not go
  through the proxy.
- No two services may have the same context root then, also not on different runtimes (check C15).
- After a `redeploy` that changes a context root, the proxy uses the new path at once.
- `image` chooses another nginx image, for example from your own registry. The default is
  `nginx:1.30-alpine`.
- There is no HTTPS. The settings are in `.wfstack/build/proxy/nginx.conf`; changes there are
  overwritten.

## Networks and volumes

**Networks.** All containers of a stack can always reach each other. Declare a network to connect them
to something else, such as a database or a broker from another Compose project:

- `backend:` makes a new network, which `down` removes.
- `company: { external: true, name: company-dev }` uses one that exists. wfstack never removes it.
- Every container joins all declared networks, unless its runtime has its own `networks` list.
- Containers of other projects should use the full container name, such as
  `wfstack-myfolder-wf-wf33-j17`. `docker ps` shows it.

**Volumes** are set per runtime, as `source:/folder/in/container`. Add `:ro` for read-only.

- **A named volume** must also be listed under `volumes` at the top. It keeps its data after `down`;
  `down --volumes` deletes it. With `external: true` it must exist, and is never deleted.
- **A path** starts with `./`, `/`, `~/` or a drive letter, and must exist. `./` is the config file's
  folder. On Linux, the user with id 1000 needs write permission if the server writes there.
- **WildFly's own folders:** you cannot mount over `deployments` or `configuration`, because your files
  would hide the generated ones.
- **Server data**, such as messages waiting in a queue, is in `/opt/jboss/wildfly/standalone/data`.
  Without a volume there, it is lost when the container is replaced.

## Components: databases and other containers

wfstack can start other containers before WildFly, for example a database:

```yaml
components:
  orders-db:
    type: container
    image: postgres:17-alpine
    port: 5432
    publish: ['15432:5432']
    environment:
      POSTGRES_DB: orders
      POSTGRES_USER: ${env:ORDERS_DB_USER}
      POSTGRES_PASSWORD: ${env:ORDERS_DB_PASS}
    volumes:
      - orders-db:/var/lib/postgresql/data
    ready: [pg_isready, -h, localhost]

volumes:
  orders-db:
```

Use its address in a datasource, instead of writing it out:

```yaml
url: jdbc:postgresql://${component:orders-db.address}/orders
```

| Key | Meaning |
| --- | --- |
| `type` | `container`, the only type so far |
| `image` | Required. Any Docker image |
| `port` | The port that the applications use. Needed for `.address` and `.port` |
| `publish` | `'your port:container port'`, to reach it from your own computer only, for example with a database tool |
| `environment` | Variables for this container. Those at the top of the file are for WildFly only |
| `volumes` | As for runtimes. Paths and named volumes both work |
| `ready` | A command that succeeds once the component can be used. WildFly waits for it, up to `startupTimeout` |
| `command` | Replaces the image's own command |
| `memoryLimit` | Such as `512m` |
| `platform` | `linux/amd64`, for images that do not exist for ARM |

- **Addresses:** `${component:orders-db.address}` is `orders-db:5432`. `.host` and `.port` give one part.
  They work anywhere in the config, also under `systemProperties` and `environment`.
- **Data** is lost with `down`, unless you give the component a named volume.
- **Tables and test data:** the `postgres` image runs the scripts it finds in one folder, if the
  database is new: `volumes: ['./sql:/docker-entrypoint-initdb.d:ro']`. Many database images do the same.
- **Commands** in `ready` run without a shell. For variables or `&&`, write `[sh, -c, '...']`.
- **Between components** there is no order: they all start at the same time.

## Server modules

For JARs that applications expect in the server and name in `jboss-deployment-structure.xml`:

    modules:
      acme-login:
        name: com.acme.login                    # com.acme.login:2 for slot 2
        jars: [com.acme:login:1.4, ./lib/login-extra.jar]
        dependencies: [javax.api, org.slf4j]    # other modules these JARs need
    runtimes:
      wf10: { wildfly: 10.1.0.Final, java: 8, modules: [acme-login] }

A JAR is `group:artifact:version`, optionally with `:classifier`, or a path that starts with `./`, `../`,
`/`, `~/` or a drive letter. Relative paths start at the config file's folder.

## Resource adapters and external JMS

A resource adapter (RAR) connects WildFly to another system, such as IBM MQ or ActiveMQ:

    resourceAdapters:
      mq:
        artifact: com.acme.mq:mq-jmsra:9.3      # or ./lib/mq.rar
        fileName: mq.jmsra.rar
        defaultForBeans: true
        properties: { traceEnabled: false }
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
    runtimes:
      wf10: { wildfly: 10.1.0.Final, java: 8, resourceAdapters: [mq] }

| Key | Default | Meaning |
| --- | --- | --- |
| `artifact` | required | `group:artifact:version`, optionally with `:classifier`, or a path |
| `fileName` | `<artifactId>.rar`, or the file's own name | Must be the name that applications use: `deployment.mq.jmsra.rar` needs `mq.jmsra.rar` |
| `transactionSupport` | what the RAR says | `NoTransaction`, `LocalTransaction` or `XATransaction` |
| `defaultForBeans` | `false` | Message-driven beans that name no adapter use this one. One per runtime |
| `properties` | none | Settings of the adapter itself. The names are in the RAR's documentation |
| `connectionFactories`, `adminObjects` | none | What applications look up: `name`, `jndi`, `class`, `properties`, and `pool` for factories |

- The classes above are made up; take the real ones from the documentation of your RAR.
- The broker can be an existing one, or a [component](#components-databases-and-other-containers) with
  `${component:NAME.address}` in the properties.
- With `defaultForBeans`, message-driven beans without `@ResourceAdapter` no longer read from WildFly's
  own queues.
- Property values are read when WildFly starts and are not written into generated files, if they use
  `${env:NAME}`.
- This was tested with ActiveMQ on WildFly 10, 23 and 42. IBM MQ itself has not been tried.

## Checks

Errors stop `up`. Warnings do not.

| Code | Problem | What to do |
| --- | --- | --- |
| C1 | WildFly does not run on this Java version | Choose a version from the table under [Runtimes](#runtimes) |
| C2 | The EAR needs a newer Java | Use a runtime with that Java, or build the EAR for an older one |
| C3 | `javax` code on a `jakarta` server, or the reverse | `javax` needs WildFly 26 or older, `jakarta` 27 or later |
| C4 | Two services on one runtime use the same context root | Move one to a second runtime |
| C7 | Warning: the EAR looks up a name the config does not declare | Declare the datasource or queue |
| C8 | Warning: the EAR brings a datasource or queue that the config declares too | Remove one of them |
| C9 | The EAR has native libraries for x86-64 only (a warning in `validate`) | Set `platform: linux/amd64` |
| C10 | A message is sent on one runtime and read on another (a warning if this is only a guess) | Put both services on one runtime; a shared broker is planned |
| C11 | A JDBC driver, module JAR or RAR needs a newer Java | For a driver, add an entry under `overrides`; otherwise use an older version |
| C12 | Warning: a database URL points to `localhost` | Use `host.docker.internal` |
| C13 | Warning: the containers may need more memory than Docker has | Lower the limits, or give Docker more |
| C14 | Warning: an application depends on a module, RAR or deployment that its runtime does not have | Declare it under `modules` or `resourceAdapters` |
| C15 | Two services on different runtimes use the same context root, and there is a `proxy` | Change one context root, or remove `proxy` |

Conflicting datasources, queues or variables on one runtime are reported without a code.

## Troubleshooting

| Message or problem | What to do |
| --- | --- |
| "Docker does not answer; is it running?" | Start Docker |
| "environment variable X is not set" | Set it in the shell or in `.env` next to the config |
| "no .ear file for ..." | Nexus lists versions without that file. wfstack uses the next lower one; if none has it, check `artifact` and `type` |
| "environment variable X is empty" | A login is empty. Set it in the shell or in `.env` |
| The proxy answers "No service has this path" | The path is not below a context root. `wfstack status` lists them |
| The proxy answers 502 | That WildFly is not running or still starting |
| "Port 8080 ... is already in use" | Stop the program it names, or change `ports` |
| "dependency failed to start ... is unhealthy" | The `ready` command of a component did not succeed in time. See `wfstack logs <component>` |
| "The external network ... does not exist" | Start the project that owns it, or run the command in the message |
| "Nothing has been started from ..." | Run `up` first, in the same folder and with the same `--work-dir` |
| An EAR is not found | The message lists where wfstack looked. `plan` prints the local repository in use. On Windows, WSL has another one |
| A deployment is `FAILED` | `wfstack logs <service>` |
| A datasource shows `FAIL` | The reason is below the table. Often the URL uses `localhost`, or the database accepts no outside connections |
| Startup takes too long | Raise `startupTimeout`. Containers marked as emulated by `plan` are much slower |
| WildFly cannot be downloaded | Set `wildflyDistribution` to a copy on your Nexus |
| WildFly 10–25 cannot write to a shared volume | Its base image may be older than this fix. Run `docker rmi` on the `wfstack/wildfly-base` image, then `up` |

For more detail, add `--verbose`.

## Files that wfstack writes

| File | Commit it? | Content |
| --- | --- | --- |
| `wildfly-stack.lock` | Yes | The exact versions and checksums; named after the config file |
| `.wfstack/build/` | No | Generated Docker files. Rewritten on every run, so do not edit them |
| `.wfstack/cache/` | No | Downloads. Can be deleted at any time |

The Docker images start with `wfstack/`. `down` keeps them, so the next `up` is fast. List them with
`docker images 'wfstack/*'`.
