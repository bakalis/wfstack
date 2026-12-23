package com.bakalis.wfstack.cli;

import static com.bakalis.wfstack.inspect.TestEars.archive;
import static com.bakalis.wfstack.inspect.TestEars.javaClass;
import static com.bakalis.wfstack.inspect.TestEars.stringConstant;
import static org.assertj.core.api.Assertions.assertThat;

import com.bakalis.wfstack.util.ProcessRunner;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WfstackCommandTest {
  @TempDir Path folder;
  private final StringWriter out = new StringWriter();
  private final StringWriter err = new StringWriter();
  private final Map<String, String> shell = new HashMap<>();
  private String ear;
  private final List<String> commands = new ArrayList<>();
  private final List<String> captured = new ArrayList<>();
  private String deploymentStatus = "OK";
  private String deployFailure;

  /** Docker as the commands see it: no image exists yet, and WildFly answers at once. */
  private final ProcessRunner docker =
      new ProcessRunner() {
        @Override
        public Result run(List<String> command, Path workingDirectory) {
          String line = String.join(" ", command);
          captured.add(portable(line));
          if (line.contains("wfstack-deploy.sh")) {
            return new Result(deployFailure == null ? 0 : 1, "", deployFailure);
          }
          if (line.contains("MemTotal")) {
            return new Result(0, "1073741824\n", "");
          }
          if (line.startsWith("docker info")) {
            return new Result(0, "aarch64\n", "");
          }
          if (line.startsWith("docker image inspect")) {
            return new Result(1, "", "No such image");
          }
          if (line.contains("inspect missing-")) {
            return new Result(1, "", "not found");
          }
          if (line.contains(" ps ")) {
            String state = "{'Service':'wf-wf10','State':'running','Health':'healthy'}";
            return new Result(0, state.replace('\'', '"'), "");
          }
          String result = line.contains("server-state") ? "running" : deploymentStatus;
          return new Result(
              0, "{\"outcome\" => \"success\", \"result\" => \"" + result + "\"}", "");
        }

        @Override
        public int runVisibly(List<String> command, Path workingDirectory) {
          commands.add(portable(String.join(" ", command)));
          return 0;
        }
      };

  /** The same text on every OS and in every temporary folder. */
  private String portable(String line) {
    return line.replace(folder.toString(), "DIR").replace('\\', '/');
  }

  @BeforeEach
  void writeEar() {
    ear =
        archive()
            .nested(
                "shop.war",
                archive()
                    .file(
                        "WEB-INF/classes/a/A.class",
                        javaClass(17, "a/A", stringConstant("java:/jms/queue/Q"))))
            .writeTo(folder.resolve("orders.ear"))
            .toString();
  }

  private int run(String... args) {
    return WfstackCommand.commandLine(shell, folder, console -> docker)
        .setOut(new PrintWriter(out))
        .setErr(new PrintWriter(err))
        .execute(args);
  }

  @Test
  void helpListsEveryCommand() {
    assertThat(run("--help")).isZero();
    assertThat(out.toString())
        .contains(
            "inspect",
            "validate",
            "resolve",
            "plan",
            "generate",
            "up",
            "down",
            "status",
            "logs",
            "redeploy");
  }

  @Test
  void badUsageDoesNotUseTheExitCodeForWarnings() {
    assertThat(run("validate", "--nope")).isEqualTo(1);
    assertThat(err.toString()).contains("--nope");
  }

  @Test
  void inspectPrintsATable() {
    assertThat(run("inspect", ear)).isZero();
    assertThat(out.toString())
        .contains(
            "SERVICE", "orders", "Java 17", "/shop", "java:/jms/queue/Q (possible)", "native");
  }

  @Test
  void inspectPrintsJson() throws Exception {
    assertThat(run("inspect", "--json", ear)).isZero();
    var report = new ObjectMapper().readTree(out.toString()).get(0);
    assertThat(report.at("/name").asText()).isEqualTo("orders");
    assertThat(report.at("/highestBytecode/javaVersion").asInt()).isEqualTo(17);
    assertThat(report.at("/contextRoots/0/path").asText()).isEqualTo("/shop");
  }

  @Test
  void inspectReportsGoodFilesEvenWhenOneIsMissing() {
    assertThat(run("inspect", "missing.ear", ear)).isEqualTo(1);
    assertThat(err.toString()).contains("No such file: missing.ear");
    assertThat(out.toString()).contains("Java 17");
  }

  // --- commands that read the config ---

  private String config(String serviceVersion, String password) throws Exception {
    Path local = Files.createDirectories(folder.resolve("repo/com/acme/orders-ear/1.10"));
    Files.copy(Path.of(ear), local.resolve("orders-ear-1.10.ear"));
    return Files.writeString(
            folder.resolve("stack.yaml"),
            """
            version: 1
            localRepository: repo
            runtimes: { wf33: { wildfly: 33.0.2.Final, java: 17 }, more: { wildfly: 33.0.2.Final, java: 17 } }
            drivers: { pg: { gav: "org.pg:pg:1.0", module: org.pg, class: org.pg.Driver } }
            services:
              - name: orders
                artifact: com.acme:orders-ear
                version: %s
                runtime: wf33
              - name: other
                artifact: com.acme:orders-ear
                version: "1.10"
                runtime: more
            managementConsole: { enabled: true, user: "${env:ADMIN}", password: "%s" }
            """
                .formatted(serviceVersion, password))
        .toString();
  }

  @Test
  void validateExitCodeTellsCleanWarningsAndErrorsApart() throws Exception {
    String file = config("1.10", "${env:SECRET}");
    assertThat(run("validate", "-f", file)).isEqualTo(1);
    assertThat(err.toString()).contains("stack.yaml:14:", "ADMIN is not set", "SECRET is not set");

    shell.putAll(Map.of("ADMIN", "a", "SECRET", "b"));
    assertThat(run("validate", "-f", file)).isZero();

    Files.writeString(Path.of(file), Files.readString(Path.of(file)).replace("${env:SECRET}", "x"));
    assertThat(run("validate", "-f", file)).isEqualTo(2);
  }

  @Test
  void resolveWritesALockFileOnceAndInspectFindsServicesByName() throws Exception {
    shell.putAll(Map.of("ADMIN", "a", "SECRET", "b"));
    // Unquoted 1.10 must stay 1.10 and not become the number 1.1.
    String file = config("1.10", "${env:SECRET}");
    String work = folder.resolve("work").toString();

    assertThat(run("resolve", "-f", file, "--work-dir", work)).isZero();
    assertThat(out.toString()).contains("orders", "1.10", "local", "stack.lock (updated)");
    String lock = Files.readString(folder.resolve("stack.lock"));
    assertThat(lock).contains("\"requestedVersion\" : \"1.10\"").doesNotContain("\r");

    assertThat(run("resolve", "-f", file, "--work-dir", work)).isZero();
    assertThat(out.toString()).contains("stack.lock (unchanged)");
    assertThat(folder.resolve("stack.lock")).hasContent(lock);

    assertThat(run("inspect", "orders", "-f", file, "--work-dir", work)).isZero();
    assertThat(out.toString()).contains("/shop").containsPattern("(?m)^orders +Java 17");
    assertThat(run("inspect", "nope", "-f", file, "--work-dir", work)).isEqualTo(1);
    assertThat(err.toString()).contains("No service named 'nope'");
  }

  @Test
  void aVersionMayComeFromAVariable() throws Exception {
    shell.putAll(Map.of("ADMIN", "a", "SECRET", "b", "ORDERS_VERSION", "1.10"));
    String file = config("${env:ORDERS_VERSION}", "${env:SECRET}");

    assertThat(run("resolve", "-f", file, "--work-dir", folder.toString())).isZero();
    assertThat(Files.readString(folder.resolve("stack.lock")))
        .contains("\"requestedVersion\" : \"1.10\"")
        .doesNotContain("${env:");
  }

  @Test
  void resolveReportsEveryMissingArtifact() throws Exception {
    shell.putAll(Map.of("ADMIN", "a", "SECRET", "b"));
    String file = config("9.9", "${env:SECRET}");
    Files.writeString(
        Path.of(file), Files.readString(Path.of(file)).replace("\"1.10\"", "\"8.8\""));

    assertThat(run("resolve", "-f", file, "--work-dir", folder.toString())).isEqualTo(1);
    assertThat(err.toString()).contains("orders-ear-9.9.ear", "orders-ear-8.8.ear");
    assertThat(folder.resolve("stack.lock")).doesNotExist();
  }

  // --- up, status, down ---

  private static int freePort() throws Exception {
    try (var socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  private String[] onWildfly10(String command, String... options) throws Exception {
    Path file = folder.resolve("wildfly-stack.yaml");
    if (!Files.exists(file)) {
      for (String path :
          List.of(
              "com/acme/orders-ear/1.10/orders-ear-1.10.ear",
              "org/wildfly/wildfly-dist/10.1.0.Final/wildfly-dist-10.1.0.Final.tar.gz")) {
        Path target = folder.resolve("repo").resolve(path);
        Files.createDirectories(target.getParent());
        archive().file("a", "b").writeTo(target);
      }
      Files.writeString(
          file,
          """
          version: 1
          localRepository: repo
          ports: { http: %d, management: %d }
          runtimes: { wf10: { wildfly: 10.1.0.Final, java: 8 } }
          services:
            - { name: orders, artifact: 'com.acme:orders-ear', version: 1.10, runtime: wf10 }
          """
              .formatted(freePort(), freePort()));
    }
    var line = new ArrayList<>(List.of(command, "-f", file.toString()));
    line.addAll(List.of("--work-dir", folder.resolve("work").toString()));
    line.addAll(List.of(options));
    return line.toArray(String[]::new);
  }

  @Test
  void upBuildsStartsAndReports() throws Exception {
    assertThat(run(onWildfly10("up"))).isZero();

    String compose = "docker compose -f DIR/work/build/docker-compose.yml ";
    assertThat(commands)
        .containsExactly(
            "docker build --platform linux/arm64 -t wfstack/wildfly-base:10.1.0.Final-jdk8 "
                + "DIR/work/build/base-10.1.0.Final-jdk8",
            compose + "build wf-wf10",
            compose + "up -d --no-build --remove-orphans");
    assertThat(out.toString()).containsPattern("wf-wf10 +orders +1.10 +local +OK");
    assertThat(folder.resolve("wildfly-stack.lock")).exists();

    commands.clear();
    Files.writeString(folder.resolve(".env"), "A=b");
    assertThat(run(onWildfly10("down", "--volumes"))).isZero();
    assertThat(commands)
        .containsExactly(
            "docker compose --env-file DIR/.env -f DIR/work/build/docker-compose.yml down --volumes");

    commands.clear();
    assertThat(run(onWildfly10("down"))).isZero();
    assertThat(commands).hasSize(2);
    assertThat(commands.getFirst()).endsWith("rm --stop --force --volumes");
    assertThat(commands.getLast()).endsWith("docker-compose.yml down");
  }

  @Test
  void unhealthyDeploymentsHaveTheirOwnExitCode() throws Exception {
    deploymentStatus = "FAILED";

    assertThat(run(onWildfly10("up"))).isEqualTo(3);
    assertThat(run(onWildfly10("status"))).isEqualTo(3);
  }

  @Test
  void upNoBuildFailsWithoutAnImage() throws Exception {
    assertThat(run(onWildfly10("up", "--no-build"))).isEqualTo(1);
    assertThat(err.toString()).contains("no image yet for wf-wf10");
    assertThat(commands).isEmpty();
  }

  @Test
  void upLockedRejectsAChangedEar() throws Exception {
    assertThat(run(onWildfly10("generate"))).isZero();
    assertThat(run(onWildfly10("up", "--locked"))).isZero();

    archive()
        .file("a", "changed")
        .writeTo(folder.resolve("repo/com/acme/orders-ear/1.10/orders-ear-1.10.ear"));
    assertThat(run(onWildfly10("up", "--locked"))).isEqualTo(1);
    assertThat(err.toString()).contains("differs from the lock file");
  }

  @Test
  void planShowsTheContainersAndStartsNothing() throws Exception {
    assertThat(run(onWildfly10("plan"))).isZero();

    assertThat(out.toString())
        .contains("WildFly 10.1.0.Final", "Java 8", "(built here)", "orders 1.10", "http ")
        .contains("Memory in total: 1536 MB", "Local repository: ");
    assertThat(err.toString()).contains("[C13] the containers may use 1536 MB");
    assertThat(commands).isEmpty();
    assertThat(folder.resolve("work/build")).doesNotExist();
    assertThat(folder.resolve("wildfly-stack.lock")).doesNotExist();
  }

  @Test
  void statusNeedsAStartedStack() throws Exception {
    assertThat(run(onWildfly10("status"))).isEqualTo(1);
    assertThat(err.toString()).contains("Nothing has been started");
  }

  @Test
  void upNamesThePortThatIsTaken() throws Exception {
    run(onWildfly10("generate"));
    Path file = folder.resolve("wildfly-stack.yaml");
    try (var socket = new ServerSocket(0)) {
      int port = socket.getLocalPort();
      Files.writeString(file, Files.readString(file).replaceAll("http: \\d+", "http: " + port));
      assertThat(run(onWildfly10("up"))).isEqualTo(1);
      assertThat(err.toString()).contains("Port " + port + " for wf-wf10 is already in use");
      assertThat(commands).isEmpty();
    }
  }

  @Test
  void componentsArePartOfTheStack() throws Exception {
    String[] up = onWildfly10("up");
    Path file = folder.resolve("wildfly-stack.yaml");
    int port = freePort();
    Files.writeString(
        file,
        Files.readString(file)
            + "components: { db: { type: container, image: 'my/db:1', publish: ['%d:1'] } }\n"
                .formatted(port));

    assertThat(run(onWildfly10("plan"))).isZero();
    assertThat(out.toString()).contains("Component db: my/db:1, localhost:" + port);

    // The fake Docker does not list the component.
    assertThat(run(up)).isEqualTo(3);
    assertThat(out.toString()).contains("Component db: not created, localhost:" + port);

    String work = folder.resolve("work").toString();
    assertThat(run("logs", "db", "--file", file.toString(), "--work-dir", work)).isZero();
    assertThat(commands.getLast()).endsWith("logs --no-log-prefix db");
    // One server can be changed while a component is down.
    assertThat(run(onWildfly10("redeploy", "orders"))).isZero();

    assertThat(run(onWildfly10("up", "--offline"))).isEqualTo(1);
    assertThat(err.toString()).contains("my/db:1 of db is not on this computer");
    try (var socket = new ServerSocket(port)) {
      assertThat(run(up)).isEqualTo(1);
      assertThat(err.toString()).contains("Port " + port + " for db is already in use");
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"network", "volume"})
  void upNamesAMissingExternalResource(String kind) throws Exception {
    String[] up = onWildfly10("up");
    Path file = folder.resolve("wildfly-stack.yaml");
    Files.writeString(
        file,
        Files.readString(file).replace("java: 8 }", "java: 8, volumes: ['r:/data'] }")
            + "networks: { r: { external: true, name: %s-net } }\n"
                .formatted(kind.equals("network") ? "missing" : "present")
            + "volumes: { r: { external: true, name: missing-vol } }\n");

    assertThat(run(up)).isEqualTo(1);

    assertThat(err.toString()).contains("docker " + kind + " create missing-");
    assertThat(commands).isEmpty();

    assertThat(run(onWildfly10("plan"))).isZero();
    assertThat(out.toString())
        .contains("Extra networks of wf-wf10: r", "Volume of wf-wf10: /data from r");
  }

  @Test
  void devModeStartsFreshContainersAndCopiesTheEars() throws Exception {
    assertThat(run(onWildfly10("up", "--dev"))).isZero();

    assertThat(commands).anyMatch(c -> c.endsWith("rm --stop --force wf-wf10"));
    assertThat(captured)
        .anyMatch(c ->
            c.endsWith("orders-ear-1.10.ear wf-wf10:/tmp/wfstack/incoming/orders-ear-1.10.ear"))
        .anyMatch(c -> c.endsWith("wfstack-deploy.sh 300 orders-ear-1.10.ear"));
    assertThat(out.toString()).contains("Debugger port of wf-wf10: 8787");
  }

  private void useVersion(String version) throws Exception {
    Path file = folder.resolve("repo/com/acme/orders-ear/" + version);
    Files.createDirectories(file);
    archive().file("a", version).writeTo(file.resolve("orders-ear-" + version + ".ear"));
    Path config = folder.resolve("wildfly-stack.yaml");
    Files.writeString(
        config, Files.readString(config).replaceAll("version: 1\\.\\d+", "version: " + version));
  }

  @Test
  void redeployReplacesTheOldVersionAndTheNextUpReplacesTheContainer() throws Exception {
    run(onWildfly10("up"));
    useVersion("1.11");
    commands.clear();

    assertThat(run(onWildfly10("redeploy", "orders"))).isZero();

    assertThat(captured)
        .anyMatch(c -> c.endsWith("deploy.sh 300 orders-ear-1.11.ear orders-ear-1.10.ear"));
    assertThat(out.toString()).containsPattern("wf-wf10 +orders +1.11 +local +OK");
    assertThat(folder.resolve("wildfly-stack.lock")).content().contains("1.11");
    assertThat(commands).isEmpty();
    // The status command shows the new version as well.
    out.getBuffer().setLength(0);
    run(onWildfly10("status"));
    assertThat(out.toString()).contains("1.11");

    run(onWildfly10("up"));
    assertThat(commands).anyMatch(c -> c.endsWith("rm --stop --force wf-wf10"));
    commands.clear();
    run(onWildfly10("up"));
    assertThat(commands).noneMatch(c -> c.contains(" rm "));
  }

  @Test
  void aFailedRedeployKeepsTheLockFile() throws Exception {
    run(onWildfly10("up"));
    useVersion("1.11");
    deployFailure = "missing datasource";

    assertThat(run(onWildfly10("redeploy", "orders"))).isEqualTo(1);
    assertThat(err.toString()).contains("orders was not deployed: missing datasource");
    assertThat(folder.resolve("wildfly-stack.lock")).content().doesNotContain("1.11");
  }

  @Test
  void redeployNeedsAStartedStackAndAKnownService() throws Exception {
    assertThat(run(onWildfly10("redeploy", "orders"))).isEqualTo(1);
    assertThat(err.toString()).contains("Nothing has been started");
    assertThat(run(onWildfly10("redeploy", "nope"))).isEqualTo(1);
    assertThat(err.toString()).contains("No service named 'nope'");
  }

  @Test
  void logsAcceptAServiceOrAContainer() throws Exception {
    run(onWildfly10("generate"));
    String file = folder.resolve("wildfly-stack.yaml").toString();
    String work = folder.resolve("work").toString();

    assertThat(run("logs", "orders", "-f", "--file", file, "--work-dir", work)).isZero();
    assertThat(run("logs", "wf-wf10", "--file", file, "--work-dir", work)).isZero();
    assertThat(commands.get(0)).endsWith("logs --no-log-prefix --follow wf-wf10");
    assertThat(commands.get(1)).endsWith("logs --no-log-prefix wf-wf10");
    assertThat(run("logs", "nope", "--file", file, "--work-dir", work)).isEqualTo(1);
    assertThat(err.toString()).contains("there is wf-wf10, orders");
  }

  @Test
  void theProxyFollowsTheContextRoots() throws Exception {
    String[] up = onWildfly10("up");
    Path file = folder.resolve("wildfly-stack.yaml");
    int port = freePort();
    Files.writeString(file, Files.readString(file) + "proxy: { port: %d }\n".formatted(port));

    assertThat(run(onWildfly10("plan"))).isZero();
    assertThat(out.toString()).contains("Proxy: nginx:1.30-alpine");
    // The fake Docker does not list the proxy.
    assertThat(run(up)).isEqualTo(3);
    assertThat(out.toString()).contains("Proxy: not created");
    String work = folder.resolve("work").toString();
    assertThat(run("logs", "proxy", "--file", file.toString(), "--work-dir", work)).isZero();
    assertThat(commands.getLast()).endsWith("logs --no-log-prefix proxy");

    useVersion("1.11");
    archive()
        .nested("new.war", archive().file("a", "a"))
        .writeTo(folder.resolve("repo/com/acme/orders-ear/1.11/orders-ear-1.11.ear"));
    assertThat(run(onWildfly10("redeploy", "orders"))).isZero();
    assertThat(captured)
        .anyMatch(c -> c.endsWith("proxy/nginx.conf proxy:/etc/nginx/nginx.conf"))
        .anyMatch(c -> c.endsWith("proxy nginx -s reload"));
    assertThat(folder.resolve("work/build/proxy/nginx.conf")).content().contains("\"/new/\"");
    run(up);
    assertThat(commands).anyMatch(c -> c.endsWith("rm --stop --force wf-wf10 proxy"));

    assertThat(run(onWildfly10("up", "--offline"))).isEqualTo(1);
    assertThat(err.toString()).contains("nginx:1.30-alpine of the proxy is not on this computer");
    try (var socket = new ServerSocket(port)) {
      assertThat(run(up)).isEqualTo(1);
      assertThat(err.toString()).contains("Port " + port + " for the proxy is already in use");
    }
  }
}
