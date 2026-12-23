package com.bakalis.wfstack.cli;

import static com.bakalis.wfstack.inspect.TestEars.archive;
import static org.assertj.core.api.Assertions.assertThat;

import com.bakalis.wfstack.util.Console;
import com.bakalis.wfstack.util.ProcessRunner;
import com.bakalis.wfstack.util.SystemProcessRunner;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine.Help.Ansi;

/**
 * Starts one real WildFly per template range. Needs Docker and an internet connection, so it only
 * runs when asked for: mvn test -Dtest=StackIT
 */
class StackIT {
  private static final String ORACLE_URL =
      "jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS=(PROTOCOL=TCP)(HOST=ora)(PORT=1521))"
          + "(CONNECT_DATA=(SERVICE_NAME=BILL)))";
  private static final Map<String, String> RUNTIMES =
      Map.of(
          "legacy", "{ wildfly: 10.1.0.Final, java: 8, javaOpts: '-Xmx512m' }",
          "ee8", "{ wildfly: 26.1.3.Final, java: 11, javaOpts: '-Xmx512m' }",
          "jakarta", "{ wildfly: 42.0.0.Final, java: 21, javaOpts: '-Xmx512m' }");

  /** A JSP needs no javax or jakarta import, so one EAR fits every WildFly. */
  private static final String PAGE =
      """
      <%@ page import="javax.naming.InitialContext, javax.sql.DataSource, java.sql.Connection" %><%
      InitialContext context = new InitialContext();
      for (String name : new String[] {"Plain", "Xa", "Own"}) {
        DataSource ds = (DataSource) context.lookup("java:jboss/datasources/" + name);
        try (Connection connection = ds.getConnection()) {
          out.print(name + "=" + connection.isValid(5) + " ");
        }
      }
      java.nio.file.Path data = java.nio.file.Paths.get("/srv/data/starts");
      java.nio.file.Files.write(data, new byte[] {'x'},
          java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
      out.print("env=" + System.getenv("IT_MODE") + " writes=" + java.nio.file.Files.size(data)
          + " file=" + new String(java.nio.file.Files.readAllBytes(
              java.nio.file.Paths.get("/srv/repo/note.txt"))) + " ");
      out.print("db=" + System.getProperty("it.db") + " ");
      out.print("secret=" + System.getProperty("it.secret") + System.getProperty("it.user") + " ");
      out.print("queue=" + (context.lookup("java:/jms/queue/It") != null));
      %>\
      """;

  // Kept between runs because of the large WildFly download.
  private static final Path WORK = Path.of("target/it");

  @TempDir Path folder;
  private final ProcessRunner docker =
      new SystemProcessRunner(
          new Console(new PrintWriter(System.out), new PrintWriter(System.err), Ansi.OFF, false));
  private final String database = "wfstack-it-" + UUID.randomUUID();
  private final String network = database + "-net";
  private static final String PASSWORD = "p$w\"d";
  private String config;

  private String docker(String... arguments) {
    var command = new ArrayList<>(List.of("docker"));
    command.addAll(List.of(arguments));
    var result = docker.run(command, folder);
    assertThat(result.exitCode()).as(result.stderr()).isZero();
    return result.stdout().strip();
  }

  private String wfstack(int expectedExitCode, String... command) {
    var arguments = new ArrayList<>(List.of(command));
    arguments.addAll(List.of("-f", config, "--work-dir", WORK.toString()));
    var out = new StringWriter();
    int exitCode =
        WfstackCommand.commandLine(Map.of(), folder, console -> docker)
            .setOut(new PrintWriter(out))
            .setErr(new PrintWriter(out))
            .execute(arguments.toArray(String[]::new));
    assertThat(exitCode).as(out.toString()).isEqualTo(expectedExitCode);
    return out.toString();
  }

  private static HttpResponse<String> get(String path) throws Exception {
    try (var http = HttpClient.newHttpClient()) {
      var request = HttpRequest.newBuilder(URI.create("http://localhost:" + path)).build();
      return http.send(request, BodyHandlers.ofString());
    }
  }

  private String serverLogs() {
    var logs = new StringBuilder();
    for (String server :
        docker("ps", "--filter", "name=-it-wf-", "--format", "{{.Names}}").split("\\s+")) {
      logs.append("--- ").append(server).append('\n');
      docker("logs", server)
          .lines()
          .filter(line -> line.contains("ERROR") || line.contains("Caused by"))
          .forEach(line -> logs.append(line).append('\n'));
    }
    return logs.toString();
  }

  private void writeEar(String page, String webXml) {
    var war = archive().file("index.jsp", page);
    if (!webXml.isEmpty()) {
      war.file("WEB-INF/web.xml", webXml);
    }
    archive().nested("it.war", war).writeTo(folder.resolve("repo/it/it-ear/1/it-ear-1.ear"));
  }

  private static String debuggerGreeting(int port) throws Exception {
    try (var socket = new Socket("localhost", port)) {
      socket.setSoTimeout(5000);
      socket.getOutputStream().write("JDWP-Handshake".getBytes(StandardCharsets.US_ASCII));
      return new String(socket.getInputStream().readNBytes(14), StandardCharsets.US_ASCII);
    }
  }

  private void writeStack() throws Exception {
    // Published on every address: on Linux, containers do not reach the loopback address.
    docker("network", "create", network);
    docker(
        "run",
        "-d",
        "--network",
        network,
        "--rm",
        "--name",
        database,
        "-p",
        "5432",
        "-e",
        "POSTGRES_USER=it",
        "-e",
        "POSTGRES_PASSWORD=" + PASSWORD,
        "postgres:17-alpine");
    String port = docker("port", database, "5432").lines().findFirst().orElseThrow();
    port = port.substring(port.lastIndexOf(':') + 1);
    // In .env and not in a map of variables, because docker compose has to see them too.
    Files.writeString(
        folder.resolve(".env"),
        """
        DB_USER=it
        DB_PASS='%s'
        ADMIN=admin
        ADMIN_PASS='a$b"c 1'
        """
            .formatted(PASSWORD));
    Path ear = folder.resolve("repo/it/it-ear/1/it-ear-1.ear");
    Files.createDirectories(ear.getParent());
    writeEar(PAGE, "");
    var text =
        new StringBuilder(
            """
            version: 1
            localRepository: repo
            nexus: { repositories: ['https://repo1.maven.org/maven2/'] }
            ports: { http: 18080, management: 19990, debug: 28787 }
            managementConsole: { enabled: true, user: '${env:ADMIN}', password: '${env:ADMIN_PASS}' }
            drivers:
              postgres:
                gav: org.postgresql:postgresql:42.7.4
                module: org.postgresql
                class: org.postgresql.Driver
                xaClass: org.postgresql.xa.PGXADataSource
            environment: { IT_MODE: 'a$b c' }
            networks:
              backend:
              shared: { external: true, name: %s }
            components:
              own-db:
                type: container
                image: postgres:17-alpine
                port: 5432
                environment: { POSTGRES_USER: '${env:DB_USER}', POSTGRES_PASSWORD: '${env:DB_PASS}' }
                ready: [pg_isready, -h, localhost]
            volumes:
              data:
              legacy:
              ee8:
              jakarta:
            runtimes:
            """
                .formatted(network));
    Files.writeString(folder.resolve("note.txt"), "note");
    RUNTIMES.forEach((name, runtime) ->
        text.append(
            "  "
                + name
                + ": "
                + runtime.replace(
                    " }",
                    ", volumes: [ 'data:/srv/data', '"
                        + name
                        + ":/opt/jboss/wildfly/standalone/data', './note.txt:/srv/repo/note.txt:ro' ] }")
                + "\n"));
    text.append("services:\n");
    for (String name : RUNTIMES.keySet()) {
      text.append(
          """
            - name: %1$s
              artifact: it:it-ear
              version: 1
              runtime: %1$s
              datasources:
                - name: Plain
                  jndi: java:jboss/datasources/Plain
                  driver: postgres
                  url: jdbc:postgresql://host.docker.internal:%2$s/it
                  user: ${env:DB_USER}
                  password: ${env:DB_PASS}
                - name: Xa
                  jndi: java:jboss/datasources/Xa
                  driver: postgres
                  url: jdbc:postgresql://%4$s/it
                  user: ${env:DB_USER}
                  password: ${env:DB_PASS}
                  xa: true
                - { name: Oracle, jndi: 'java:/jdbc/Oracle', driver: postgres, url: '%3$s' }
                - name: Own
                  jndi: java:jboss/datasources/Own
                  driver: postgres
                  url: jdbc:postgresql://${component:own-db.address}/it
                  user: ${env:DB_USER}
                  password: ${env:DB_PASS}
              systemProperties: { it.db: '${component:own-db.address}', it.secret: '${env:DB_PASS}' }
              cli: ['/system-property=it.user:add(value="${env:DB_USER}")']
              jms: { queues: [ { name: It, jndi: ['java:/jms/queue/It'] } ] }
          """
              .formatted(name, port, ORACLE_URL, database));
    }
    config = Files.writeString(folder.resolve("it.yaml"), text).toString();
  }

  @AfterEach
  void removeContainers() {
    if (config != null) {
      wfstack(0, "down", "--volumes");
    }
    docker("rm", "-f", "-v", database);
    docker("network", "rm", network);
  }

  @Test
  void startsEveryRange() throws Exception {
    writeStack();

    String table = wfstack(0, "up");

    for (String name : RUNTIMES.keySet()) {
      assertThat(table).containsPattern("wf-" + name + " +" + name + " +1 +local +OK");
      String server = docker("ps", "--filter", "name=-it-wf-" + name, "--format", "{{.Names}}");
      assertThat(
              docker(
                  "exec",
                  server,
                  "cat",
                  "/opt/jboss/wildfly/standalone/configuration/standalone-full.xml"))
          .contains(ORACLE_URL, "${env.DB_PASS}", "${env.DB_USER}")
          .doesNotContain("set-at-start", PASSWORD);
      assertThat(
              docker(
                  "exec",
                  server,
                  "cat",
                  "/opt/jboss/wildfly/standalone/configuration/mgmt-users.properties"))
          .containsPattern("(?m)^admin=");
    }
    checkPages(0);
    for (int i = 0; i < RUNTIMES.size(); i++) {
      assertThat(get(19990 + i + "/management").statusCode()).isEqualTo(401);
    }
    assertThat(wfstack(0, "status"))
        .contains("Plain ok", "Xa ok", "Own ok", "Oracle FAIL", "Component own-db: OK");

    // Volumes outlive the containers.
    wfstack(0, "down");
    wfstack(0, "up");
    checkPages(RUNTIMES.size());
  }

  /** Every page view adds one byte to a file in the volume that the servers share. */
  private void checkPages(int earlierWrites) throws Exception {
    for (int i = 0; i < RUNTIMES.size(); i++) {
      assertThat(get(18080 + i + "/it/").body().strip())
          .as(() -> serverLogs())
          .isEqualTo(
              "Plain=true Xa=true Own=true env=a$b c writes="
                  + (earlierWrites + i + 1)
                  + " file=note db=own-db:5432 secret="
                  + PASSWORD
                  + "it queue=true");
    }
  }

  @Test
  void replacesEarsInDevMode() throws Exception {
    writeStack();
    assertThat(wfstack(0, "up", "--dev")).contains("Debugger port of wf-ee8: 28787");
    for (int i = 0; i < RUNTIMES.size(); i++) {
      assertThat(get(18080 + i + "/it/").body().strip())
          .as(() -> serverLogs())
          .endsWith("queue=true");
      assertThat(debuggerGreeting(28787 + i)).isEqualTo("JDWP-Handshake");
    }

    writeEar("second", "");
    for (String name : RUNTIMES.keySet()) {
      wfstack(0, "redeploy", name);
    }
    for (int i = 0; i < RUNTIMES.size(); i++) {
      assertThat(get(18080 + i + "/it/").body().strip()).isEqualTo("second");
    }

    writeEar("broken", "<web-app>");
    assertThat(wfstack(1, "redeploy", "legacy")).contains("legacy was not deployed");
    assertThat(wfstack(3, "status")).contains("FAILED");
    writeEar("third", "");
    wfstack(0, "redeploy", "legacy");
    assertThat(get("18082/it/").body().strip()).isEqualTo("third");
  }
}
