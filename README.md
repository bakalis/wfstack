# wfstack

Run a set of WildFly applications on your own computer from one YAML file.

You list your EARs, the WildFly and Java version each one needs, and their datasources and queues.
wfstack fetches the EARs from your local Maven repository or Nexus, checks that they fit their
servers, and starts one Docker container per WildFly and Java version.

```yaml
# wildfly-stack.yaml
version: 1
nexus:
  repositories:
    - https://nexus.example.com/repository/maven-public/
runtimes:
  wf10-j8:  { wildfly: 10.1.0.Final, java: 8 }
  wf33-j17: { wildfly: 33.0.2.Final, java: 17 }
drivers:
  postgres:
    gav: org.postgresql:postgresql:42.7.4
    module: org.postgresql
    class: org.postgresql.Driver
services:
  - name: orders
    artifact: com.acme:orders-ear
    version: 2.4.1
    runtime: wf33-j17
    datasources:
      - name: OrdersDS
        jndi: java:jboss/datasources/OrdersDS
        driver: postgres
        url: jdbc:postgresql://host.docker.internal:5432/orders
        user: ${env:ORDERS_DB_USER}
        password: ${env:ORDERS_DB_PASS}
  - name: billing
    artifact: com.acme:billing-ear       # no version: the latest release in Nexus
    runtime: wf10-j8
```

## What it does

- Runs WildFly 10 and later side by side, on Java 8, 11, 17 or 21.
- Sets up datasources (also XA), JDBC drivers, queues and topics.
- Finds problems before anything starts, such as an EAR built for a newer Java, `javax` code on a
  `jakarta` server, or a missing datasource.
- Replaces a single EAR in a running server, and opens debug ports.
- Records exact versions in a lock file, so a colleague can start the same stack.
- Starts what the applications need besides WildFly, such as a PostgreSQL container.
- Adds environment variables, shared networks, volumes and the WildFly admin console if you want them.

## Requirements

- Docker with Compose, running. wfstack has been tested with Docker on an Apple Silicon Mac.
- Java 21 or newer, to run the JAR. The app image brings its own Java.
- Maven, to build wfstack.

## Build

    mvn verify
    java -jar target/wfstack-0.1.0-SNAPSHOT-all.jar --help

For a program that needs no Java, build an app image for your own system (needs a JDK 21 or newer):

    packaging/build-app-image.sh       # after mvn verify

The program is inside the result:

| System | Program |
| --- | --- |
| macOS | `target/app-image/wfstack.app/Contents/MacOS/wfstack` |
| Linux | `target/app-image/wfstack/bin/wfstack` |
| Windows | `target\app-image\wfstack\wfstack.exe` |

On macOS, `wfstack.app` itself is a folder: running it gives "permission denied", and it has no window
to open.

The rest of this page writes `wfstack` for the program or the JAR. An alias helps, set from this
folder. Use one of these:

    alias wfstack="$PWD/target/app-image/wfstack.app/Contents/MacOS/wfstack"
    alias wfstack="java -jar $PWD/target/wfstack-0.1.0-SNAPSHOT-all.jar"

## First steps

1. See what your EARs need. This works without a config file:

       wfstack inspect path/to/orders.ear

2. Write `wildfly-stack.yaml`, starting from the example above.
3. Put the passwords in a file named `.env` next to it, and keep that file out of git:

       ORDERS_DB_USER=orders
       ORDERS_DB_PASS='secret'

4. Check, start, look, stop:

       wfstack validate
       wfstack up
       wfstack status
       wfstack down

`up` ends with a table of every service, its state and its URL. The first run takes longer, because
it downloads WildFly and builds the images.

No EARs at hand? [`samples/`](samples/README.md) has three small ones to try.

## Commands

| Command | What it does |
| --- | --- |
| `inspect` | Shows what EAR files need from the server |
| `validate` | Checks the config without downloading anything |
| `resolve` | Downloads all artifacts and writes the lock file |
| `plan` | Shows which containers would run |
| `generate` | Writes the Docker files without starting anything |
| `up` | Builds and starts the stack |
| `status` | Shows the health of the running containers |
| `logs` | Shows a server's log |
| `redeploy` | Replaces one service's EAR in its running server |
| `down` | Stops and removes the containers |

## Status

Version 0.1.0-SNAPSHOT, meant for development machines and not for production. It works with the
samples on an Apple Silicon Mac. It has not been tried yet with real applications, on Windows, or on
an x86-64 or Linux machine. The CI workflow has never run.

Each server has its own message broker, so messages do not travel between containers. A shared
Artemis broker and Kafka are planned.

## More

- [MANUAL.md](MANUAL.md): every setting and command, and what to do when something fails
- [samples/README.md](samples/README.md): the sample applications
- [docs/DESIGN.md](docs/DESIGN.md): how it works inside, and the plan
- [docs/SMOKE-TEST.md](docs/SMOKE-TEST.md): what to try before a release

Integration tests need Docker and start real servers: `mvn test -Dtest=StackIT`.
