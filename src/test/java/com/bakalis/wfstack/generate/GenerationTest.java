package com.bakalis.wfstack.generate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bakalis.wfstack.compat.CompatMatrix;
import com.bakalis.wfstack.compat.CompatibilityChecker;
import com.bakalis.wfstack.compat.Finding;
import com.bakalis.wfstack.config.ConfigLoader;
import com.bakalis.wfstack.config.LoadedConfig;
import com.bakalis.wfstack.config.StackConfig.Runtime;
import com.bakalis.wfstack.docker.BaseImageSelector;
import com.bakalis.wfstack.docker.ProcessDockerCli;
import com.bakalis.wfstack.inspect.EarInspector;
import com.bakalis.wfstack.inspect.EarReport;
import com.bakalis.wfstack.inspect.TestEars;
import com.bakalis.wfstack.plan.ContainerPlan;
import com.bakalis.wfstack.plan.Planner;
import com.bakalis.wfstack.plan.StackPlan;
import com.bakalis.wfstack.resolve.StackResolver;
import com.bakalis.wfstack.util.Console;
import com.bakalis.wfstack.util.ProcessRunner;
import com.bakalis.wfstack.util.WfstackException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import picocli.CommandLine.Help.Ansi;

/** From a config file through checks and planning to the generated files. */
class GenerationTest {
  private static final Map<String, String> SHELL =
      Map.of(
          "DB_USER",
          "user-value",
          "DB_PASS",
          "secret-value",
          "HOST",
          "host-value",
          "ADMIN_USER",
          "console-value",
          "ADMIN_PASS",
          "admin-value");
  private static final Path GOLDEN = Path.of("src/test/resources/golden");

  @TempDir Path folder;
  private String config;
  private StackResolver resolver;
  private String platforms = "arm64";
  private int registryCalls;

  /** A registry that has every image it is asked for, for the given platforms. */
  private final ProcessRunner docker =
      new ProcessRunner() {
        @Override
        public Result run(List<String> command, Path workingDirectory) {
          registryCalls++;
          if (platforms == null) {
            return new Result(1, "", "no such host");
          }
          String entries =
              Stream.of(platforms.split(","))
                  .map(p -> "{'platform':{'os':'linux','architecture':'" + p + "'}}")
                  .collect(Collectors.joining(","));
          return new Result(0, ("{'manifests':[" + entries + "]}").replace('\'', '"'), "");
        }

        @Override
        public int runVisibly(List<String> command, Path workingDirectory) {
          throw new UnsupportedOperationException();
        }
      };

  @BeforeEach
  void setUp() throws Exception {
    config = Files.readString(GOLDEN.resolve("wildfly-stack.yaml"));
    ear("orders", TestEars.javaClass(8, "a/A", TestEars.field("javax/ejb/X")));
    ear("billing", TestEars.javaClass(8, "a/A"));
    inRepository("org/pg", "pg", "1.0", "jar", "driver".getBytes());
    inRepository("org/wildfly", "wildfly-dist", "10.1.0.Final", "tar.gz", "server".getBytes());
  }

  private void ear(String name, byte[] classFile) throws Exception {
    var war = TestEars.archive().file("WEB-INF/classes/a/A.class", classFile);
    byte[] ear = TestEars.archive().nested(name + ".war", war).bytes();
    // Entry times would change the image names.
    inRepository("com/acme", name + "-ear", "1.0", "ear", ear);
  }

  private void inRepository(String group, String name, String version, String type, byte[] content)
      throws Exception {
    Path directory = folder.resolve("stack/repo").resolve(group).resolve(name).resolve(version);
    Files.createDirectories(directory);
    Files.write(directory.resolve(name + "-" + version + "." + type), content);
  }

  private LoadedConfig load() throws Exception {
    Path file = folder.resolve("stack/wildfly-stack.yaml");
    var loaded = new ConfigLoader(SHELL).loadForGeneration(Files.writeString(file, config));
    assertThat(loaded.findings()).isEmpty();
    resolver = new StackResolver(loaded, folder.resolve("work"), true, folder, Map.of(), console());
    return loaded;
  }

  private static Console console() {
    var out = new PrintWriter(new StringWriter());
    return new Console(out, out, Ansi.OFF, false);
  }

  private Map<String, EarReport> reports() {
    var reports = new TreeMap<String, EarReport>();
    var stack = resolver.resolveAll(null);
    for (var service : stack.config().services()) {
      var artifact = stack.services().get(service.name());
      String deployedAs = service.deployedAs(artifact.fileName());
      reports.put(
          service.name(), new EarInspector().inspect(service.name(), artifact.file(), deployedAs));
    }
    return reports;
  }

  private StackPlan plan() throws Exception {
    return plan(false);
  }

  private StackPlan plan(boolean dev) throws Exception {
    var planner = new Planner(CompatMatrix.load());
    var loaded = load();
    planner.requireSupported(loaded.config());
    return planner.plan(
        loaded, resolver.resolveAll(null), reports(), "linux/arm64", images(false), dev);
  }

  private BaseImageSelector images(boolean offline) {
    return new BaseImageSelector(
        new ProcessDockerCli(docker), "linux/arm64", folder.resolve("work"), offline, console());
  }

  private BuildLayout generate() throws Exception {
    return new BuildFolderWriter(folder.resolve("work")).write(plan(), resolver::resolveWildfly);
  }

  private void replace(String find, String replacement) {
    assertThat(config).contains(find);
    config = config.replace(find, replacement);
  }

  // --- golden files ---

  /** Run with -Dgolden.update=true to rewrite the expected files after an intended change. */
  @ParameterizedTest
  @CsvSource({
    "base-10.1.0.Final-jdk8/Dockerfile, base.Dockerfile",
    "wf-old/Dockerfile, container.Dockerfile",
    "wf-old/configure.cli, configure.cli",
    "wf-old/deploy.sh, deploy.sh",
    "docker-compose.yml, docker-compose.yml"
  })
  void generatesTheExpectedFiles(String generated, String golden) throws Exception {
    Path build = generate().composeFile().getParent();

    // Image names depend on zip entry times, so they are not part of the comparison.
    String actual =
        Files.readString(build.resolve(generated)).replaceAll("(wf-old:)[0-9a-f]{12}", "$1HASH");
    if (Boolean.getBoolean("golden.update")) {
      Files.writeString(GOLDEN.resolve(golden), actual);
    }
    assertThat(actual).isEqualTo(Files.readString(GOLDEN.resolve(golden)));
    assertThat(actual).doesNotContain("\r");
  }

  @ParameterizedTest
  @CsvSource({"26.1.3.Final, 11, configure-ee8.cli", "33.0.2.Final, 17, configure-jakarta.cli"})
  void generatesTheScriptOfEachRange(String wildfly, String java, String golden) throws Exception {
    replace("10.1.0.Final, java: 8", wildfly + ", java: " + java);
    Path build = generate().composeFile().getParent();

    String actual = Files.readString(build.resolve("wf-old/configure.cli"));
    if (Boolean.getBoolean("golden.update")) {
      Files.writeString(GOLDEN.resolve(golden), actual);
    }
    assertThat(actual).isEqualTo(Files.readString(GOLDEN.resolve(golden)));
  }

  @Test
  void writesNoSecretAnywhere() throws Exception {
    Path build = generate().composeFile().getParent();

    try (var files = Files.walk(build)) {
      for (Path file : files.filter(Files::isRegularFile).toList()) {
        assertThat(new String(Files.readAllBytes(file), "ISO-8859-1"))
            .doesNotContain(
                "secret-value", "user-value", "host-value", "admin-value", "console-value");
      }
    }
  }

  @Test
  void copiesArtifactsAndReadsThePlanBack() throws Exception {
    var writer = new BuildFolderWriter(folder.resolve("work"));
    var layout = generate();
    Path build = layout.composeFile().getParent();

    assertThat(build.resolve("wf-old/deployments/orders-ear-1.0.ear")).exists();
    assertThat(build.resolve("wf-old/drivers/pg-1.0.jar")).hasContent("driver");
    assertThat(build.resolve("base-10.1.0.Final-jdk8/wildfly-10.1.0.Final.tar.gz"))
        .hasContent("server");
    assertThat(writer.readPlan("wfstack-stack")).isEqualTo(layout.plan());
    assertThatThrownBy(() -> writer.readPlan("wfstack-other"))
        .hasMessageContaining("belongs to wfstack-stack");
  }

  @Test
  void imageNameChangesOnlyWithTheContent() throws Exception {
    String first = generate().images().get("wf-old");
    assertThat(generate().images()).containsEntry("wf-old", first);

    // The compose file changes, the image does not.
    replace("java: 8,", "java: 8, memoryLimit: 2g,");
    assertThat(generate().images()).containsEntry("wf-old", first);

    inRepository("org/pg", "pg", "1.0", "jar", "rebuilt".getBytes());
    assertThat(generate().images().get("wf-old")).isNotEqualTo(first);
  }

  @Test
  void neverEmptiesAFolderItDidNotCreate() throws Exception {
    Path precious = Files.createDirectories(folder.resolve("work/build")).resolve("precious.txt");
    Files.writeString(precious, "keep");

    assertThatThrownBy(this::generate).hasMessageContaining("was not created by wfstack");
    assertThat(precious).hasContent("keep");
  }

  @Test
  void devModeLeavesEarsOutAndPublishesADebugPort() throws Exception {
    var writer = new BuildFolderWriter(folder.resolve("work"));
    var first = writer.write(plan(true), resolver::resolveWildfly);
    Path build = first.composeFile().getParent();

    assertThat(build.resolve("wf-old/deployments")).isEmptyDirectory();
    assertThat(build.resolve("wf-old/Dockerfile"))
        .content()
        .doesNotContain("COPY --chown=jboss:jboss deployments/");
    // Java 8 does not understand *:8787.
    assertThat(first.composeFile())
        .content()
        .contains("\"127.0.0.1:8787:8787\"]", "\"WFSTACK_DEBUG\": \"8787\"");

    ear("orders", TestEars.javaClass(8, "a/Changed"));
    assertThat(writer.write(plan(true), resolver::resolveWildfly).images())
        .isEqualTo(first.images());
  }

  @Test
  void writesVariablesNetworksAndVolumes() throws Exception {
    String before = generate().images().get("wf-old");
    replace(
        "runtimes:\n",
        """
        environment: { MODE: 'a$b "c"', KEY: "x-${env:HOST}" }
        networks: { backend: , shared: { external: true, name: Team_Net } }
        volumes: { data: , unused: { external: true } }
        runtimes:
        """);
    assertThat(generate().images()).containsEntry("wf-old", before);
    replace("java: 8,", "java: 8, volumes: ['data:/srv/data', './repo:/srv/repo:ro'],");

    var layout = generate();

    assertThat(layout.composeFile())
        .content()
        .contains(
            "  \"backend\": { external: false }\n",
            "  \"shared\": { name: \"Team_Net\", external: true }\n",
            "volumes:\n  \"data\": { external: false }\nservices:",
            "networks: [wfstack, \"backend\", \"shared\"]",
            "\"KEY\": \"x-${HOST}\"",
            "\"MODE\": \"a$$b \\\"c\\\"\"",
            "- { type: volume, source: \"data\", target: \"/srv/data\", read_only: false }",
            "target: \"/srv/repo\", read_only: true }")
        .contains(folder.resolve("stack/repo").toString().replace("\\", "\\\\"))
        .doesNotContain("unused");
    assertThat(layout.composeFile().resolveSibling("wf-old/Dockerfile"))
        .content()
        .contains("install -d -o jboss -g jboss /srv/data")
        .doesNotContain("/srv/repo");
    assertThat(new BuildFolderWriter(folder.resolve("work")).readPlan("wfstack-stack"))
        .isEqualTo(layout.plan());
  }

  @Test
  void writesComponentsAndSystemProperties() throws Exception {
    replace(
        "runtimes:\n",
        """
        volumes: { data: }
        startupTimeout: 12
        components:
          "no":
            type: container
            image: some/db:1
            platform: linux/amd64
            port: 5432
            publish: ['15432:5432']
            environment: { USER: "${env:DB_USER}", COST: a$b }
            volumes: ['data:/var/lib/db']
            command: [db, --name, "x y"]
            ready: [sh, -c, 'check "$USER"']
            memoryLimit: 1g
          mail: { type: container, image: some/mail:1 }
        runtimes:
        """);
    replace(
        "    cli:\n",
        "    systemProperties: { db.address: '${component:no.address}', u: '${env:DB_USER}' }\n    cli:\n");

    var layout = generate();

    assertThat(layout.composeFile())
        .content()
        .contains(
            """
              "no":
                image: "some/db:1"
                platform: linux/amd64
                container_name: wfstack-stack-no
                networks: [wfstack]
                ports:
                  - "127.0.0.1:15432:5432"
                environment:
                  "COST": "a$$b"
                  "USER": "${DB_USER}"
                volumes:
                  - { type: volume, source: "data", target: "/var/lib/db", read_only: false }
                command:
                  - "db"
                  - "--name"
                  - "x y"
                mem_limit: 1024m
                extra_hosts: ["host.docker.internal:host-gateway"]
                healthcheck:
                  test: ["CMD", "sh", "-c", "check \\"$$USER\\""]
                  interval: 5s
                  timeout: 10s
                  retries: 3
            """)
        .contains(
            "      \"mail\": { condition: service_started }\n"
                + "      \"no\": { condition: service_healthy }\n");
    assertThat(layout.composeFile().resolveSibling("wf-old/configure.cli"))
        .content()
        .contains(
            "/system-property=db.address:add(value=\"no:5432\")\n"
                + "/system-property=u:add(value=\"${env.DB_USER}\")\n");
    assertThat(layout.composeFile().resolveSibling("wf-old/Dockerfile"))
        .content()
        .contains("export DB_USER=\"${DB_USER:-set-at-start}\" && ");
    assertThat(CompatibilityChecker.checkMemory(layout.plan(), 1L << 31).getFirst().message())
        .contains("may use 2560 MB");
    assertThat(new BuildFolderWriter(folder.resolve("work")).readPlan("wfstack-stack"))
        .isEqualTo(layout.plan());
  }

  @Test
  void remembersModifiedContainersUntilCleared() throws Exception {
    var writer = new BuildFolderWriter(folder.resolve("work"));
    generate();
    writer.markModified("wf-b");
    writer.markModified("wf-a");
    writer.markModified("wf-b");
    generate();
    assertThat(writer.modifiedContainers()).containsExactly("wf-a", "wf-b");
    writer.clearModified();
    assertThat(writer.modifiedContainers()).isEmpty();
  }

  // --- planning ---

  @Test
  void mergesTheServicesOfOneRuntime() throws Exception {
    var plan = plan();

    assertThat(plan.projectName()).isEqualTo("wfstack-stack");
    ContainerPlan container = plan.containers().getFirst();
    assertThat(plan.containers()).hasSize(1);
    assertThat(container.services())
        .extracting(ContainerPlan.ServicePlan::name)
        .containsExactly("billing", "orders");
    assertThat(container.datasources()).hasSize(3);
    assertThat(container.drivers()).hasSize(1);
    assertThat(container.queues()).hasSize(1);
    assertThat(container.profile()).isEqualTo("standalone-full.xml");
    assertThat(container.cliLines().getFirst()).contains("runtime.line");
    assertThat(container.environment()).containsExactly("DB_PASS", "DB_USER", "HOST");
    assertThat(container.memoryMegabytes()).isEqualTo(1024 + 512);
  }

  @Test
  void numbersContainersByNameAndMarksForeignPlatforms() throws Exception {
    replace(
        "runtimes:",
        "runtimes:\n  another: { wildfly: 10.1.0.Final, java: 8, platform: linux/amd64 }");
    replace(
        "artifact: com.acme:orders-ear\n    version: 1.0\n    runtime: old",
        "artifact: com.acme:orders-ear\n    version: 1.0\n    runtime: another");

    assertThat(plan().containers())
        .extracting(ContainerPlan::name, ContainerPlan::httpPort, ContainerPlan::baseImage)
        .containsExactly(
            org.assertj.core.api.Assertions.tuple(
                "wf-another", 8080, "wfstack/wildfly-base:10.1.0.Final-jdk8-amd64"),
            org.assertj.core.api.Assertions.tuple(
                "wf-old", 8081, "wfstack/wildfly-base:10.1.0.Final-jdk8"));
  }

  @Test
  void saysThatTheBrokerIsNotBuiltYet() {
    replace("runtimes:", "messaging: { mode: broker }\nruntimes:");
    assertThatThrownBy(this::plan)
        .isInstanceOf(WfstackException.class)
        .hasMessageContaining("milestone 7");
  }

  @Test
  void rejectsTwoDriversWithOneModule() {
    replace("drivers:", "drivers:\n  pg2: { gav: 'org.pg:pg:1.0', module: org.pg, class: x.Y }");
    replace(
        "name: OrdersDS\n        jndi: java:jboss/datasources/OrdersDS\n        driver: pg",
        "name: OrdersDS\n        jndi: java:jboss/datasources/OrdersDS\n        driver: pg2");
    assertThatThrownBy(this::plan).hasMessageContaining("module org.pg twice");
  }

  // --- base images ---

  private static final String OFFICIAL = "quay.io/wildfly/wildfly:33.0.2.Final-jdk17";
  private static final Runtime WILDFLY_33 = runtime("33.0.2.Final", 17, null);

  private static Runtime runtime(String wildfly, int java, String image) {
    return new Runtime(
        wildfly, java, null, image, null, null, null, null, null, null, null, null, null);
  }

  @Test
  void prefersTheOfficialImageAndRemembersTheAnswer() {
    platforms = "amd64,arm64";
    var image = images(false).select(WILDFLY_33, "linux/arm64");

    assertThat(image.name()).isEqualTo(OFFICIAL);
    assertThat(image.selfBuilt()).isFalse();
    assertThat(image.digest()).startsWith("sha256:");
    assertThat(images(false).select(WILDFLY_33, "linux/arm64")).isEqualTo(image);
    assertThat(images(true).select(WILDFLY_33, "linux/arm64")).isEqualTo(image);
    assertThat(registryCalls).isEqualTo(1);
  }

  @Test
  void buildsTheImageWhenThereIsNoOfficialOne() {
    platforms = "amd64";
    assertThat(images(false).select(WILDFLY_33, "linux/arm64").name())
        .isEqualTo("wfstack/wildfly-base:33.0.2.Final-jdk17");
    assertThat(images(false).select(WILDFLY_33, "linux/amd64").name()).isEqualTo(OFFICIAL);
  }

  @Test
  void aFailedLookupIsNotRemembered() {
    platforms = null;
    assertThat(images(false).select(WILDFLY_33, "linux/arm64").selfBuilt()).isTrue();
    platforms = "arm64";
    assertThat(images(false).select(WILDFLY_33, "linux/arm64").name()).isEqualTo(OFFICIAL);
  }

  @Test
  void asksNoRegistryForOldVersionsOrConfiguredImages() {
    assertThat(images(false).select(runtime("10.1.0.Final", 8, null), "linux/arm64").selfBuilt())
        .isTrue();
    assertThat(images(false).select(runtime("33.0.2.Final", 17, "my/image:1"), "linux/arm64"))
        .isEqualTo(new Planner.BaseImage("my/image:1", false, null));
    assertThat(registryCalls).isZero();
  }

  // --- compatibility ---

  private List<Finding> findings() throws Exception {
    var loaded = load();
    var checker = new CompatibilityChecker(CompatMatrix.load());
    var findings = checker.checkConfig(loaded);
    findings.addAll(checker.checkEars(loaded, reports(), "linux/arm64", true));
    return findings;
  }

  @Test
  void acceptsAFittingStack() throws Exception {
    assertThat(findings()).isEmpty();
  }

  @Test
  void c1JavaVersionThatWildflyDoesNotAccept() throws Exception {
    replace("java: 8", "java: 17");
    assertThat(findings())
        .singleElement()
        .satisfies(f -> {
          assertThat(f.message()).contains("[C1]", "Java 17", "[8]");
          assertThat(f.location()).startsWith("wildfly-stack.yaml:5:");
        });
  }

  @Test
  void c2BytecodeNewerThanTheRuntime() throws Exception {
    ear("orders", TestEars.javaClass(11, "a/A"));
    assertThat(findings())
        .singleElement()
        .satisfies(f -> assertThat(f.message()).contains("[C2] orders needs Java 11", "a/A.class"));
  }

  @ParameterizedTest
  @CsvSource({
    "10.1.0.Final, 8, jakarta, true",
    "10.1.0.Final, 8, javax, false",
    "33.0.2.Final, 17, javax, true",
    "33.0.2.Final, 17, jakarta, false"
  })
  void c3NamespaceTheServerDoesNotHave(String wildfly, String java, String used, boolean error)
      throws Exception {
    replace("10.1.0.Final, java: 8", wildfly + ", java: " + java);
    ear("orders", TestEars.javaClass(8, "a/A", TestEars.field(used + "/servlet/Filter")));
    assertThat(findings().stream().map(Finding::message).filter(m -> m.contains("[C3] orders")))
        .hasSize(error ? 1 : 0);
  }

  // --- modules, resource adapters and WAR files ---

  private void withModuleAdapterAndWar() throws Exception {
    Files.createDirectories(folder.resolve("stack"));
    Files.writeString(folder.resolve("stack/extra.jar"), "extra");
    inRepository("com/acme", "login", "1.4", "jar", "login".getBytes());
    inRepository("com/acme", "mq", "9.3", "rar", "rar".getBytes());
    var war = TestEars.archive().file("WEB-INF/classes/a/A.class", TestEars.javaClass(8, "a/A"));
    inRepository("com/acme", "shop", "2.0", "war", war.bytes());
    replace("java: 8,", "java: 8, modules: [login], resourceAdapters: [mq],");
    config =
        """
        modules:
          login: { name: com.acme.login, jars: ['com.acme:login:1.4', ./extra.jar], dependencies: [javax.api, 'org.x:2'] }
        resourceAdapters:
          mq:
            artifact: com.acme:mq:9.3
            fileName: mq.jmsra.rar
            transactionSupport: XATransaction
            defaultForBeans: true
            properties: { url: 'tcp://${env:HOST}:1' }
            connectionFactories:
              - name: CF
                jndi: java:/jms/CF
                class: a.b.Factory
                properties: { password: "${env:DB_PASS}" }
                pool: { min: 1, max: 5 }
            adminObjects:
              - { name: Q, jndi: 'java:/jms/queue/Q', class: a.b.Queue, properties: { base: 'A"B' } }
        """
            + config
            + "  - { name: shop, type: war, artifact: 'com.acme:shop', version: 2.0, runtime: old }\n";
  }

  @Test
  void writesModulesAdaptersAndWars() throws Exception {
    withModuleAdapterAndWar();
    var layout = generate();
    Path container = layout.composeFile().resolveSibling("wf-old");

    assertThat(container.resolve("modules/com/acme/login/main/login-1.4.jar")).hasContent("login");
    assertThat(container.resolve("modules/com/acme/login/main/extra.jar")).hasContent("extra");
    assertThat(container.resolve("modules/com/acme/login/main/module.xml"))
        .content()
        .contains(
            "<module xmlns=\"urn:jboss:module:1.3\" name=\"com.acme.login\" slot=\"main\">",
            "<resource-root path=\"login-1.4.jar\"/>\n    <resource-root path=\"extra.jar\"/>",
            "<module name=\"javax.api\" slot=\"main\"/>\n    <module name=\"org.x\" slot=\"2\"/>");
    assertThat(container.resolve("adapters/mq.jmsra.rar")).hasContent("rar");
    assertThat(container.resolve("deployments/shop.war")).exists();
    assertThat(container.resolve("Dockerfile"))
        .content()
        .contains(
            "COPY --chown=jboss:jboss modules/ $JBOSS_HOME/modules/",
            "COPY --chown=jboss:jboss adapters/ $JBOSS_HOME/standalone/deployments/");
    String adapter = "/subsystem=resource-adapters/resource-adapter=mq.jmsra.rar";
    assertThat(container.resolve("configure.cli"))
        .content()
        .contains(
            adapter + ":add(archive=\"mq.jmsra.rar\",transaction-support=XATransaction)\n",
            adapter + "/config-properties=url:add(value=\"tcp://${env.HOST}:1\")\n",
            adapter
                + "/connection-definitions=CF:add(class-name=\"a.b.Factory\",jndi-name=\"java:/jms/CF\","
                + "enabled=true,use-java-context=true,min-pool-size=1,max-pool-size=5)\n",
            adapter
                + "/connection-definitions=CF/config-properties=password:add(value=\"${env.DB_PASS}\")\n",
            adapter + "/admin-objects=Q/config-properties=base:add(value=\"A\\\"B\")\n",
            "/subsystem=ejb3:write-attribute(name=default-resource-adapter-name,value=\"mq.jmsra.rar\")");
    var plan = layout.plan().containers().getFirst();
    assertThat(plan.profile()).isEqualTo("standalone-full.xml");
    assertThat(plan.services().getLast().contextRoots()).containsExactly("/shop");
    assertThat(new BuildFolderWriter(folder.resolve("work")).readPlan("wfstack-stack"))
        .isEqualTo(layout.plan());

    String image = layout.images().get("wf-old");
    Files.writeString(folder.resolve("stack/extra.jar"), "changed");
    assertThat(generate().images().get("wf-old")).isNotEqualTo(image);
  }

  @Test
  void locksModulesAndAdapters() throws Exception {
    withModuleAdapterAndWar();
    load();
    var lock = StackResolver.lock(resolver.resolveAll(null));

    assertThat(lock.artifacts())
        .containsKeys("jar:./extra.jar", "jar:com.acme:login:1.4", "rar:com.acme:mq:9.3", "shop");
    assertThat(lock.artifacts().get("jar:./extra.jar").coordinates()).isEqualTo("./extra.jar");
    assertThat(resolver.resolveAll(lock).libraries()).hasSize(3);

    Files.writeString(folder.resolve("stack/extra.jar"), "changed");
    assertThatThrownBy(() -> resolver.resolveAll(lock))
        .hasMessageContaining("differs from the lock file");
  }

  // --- proxy ---

  @Test
  void generatesAProxyWithTheRoutesOfAllServices() throws Exception {
    assertThat(generate().composeFile()).content().doesNotContain("proxy");
    config = "proxy: { port: 8000, image: 'my/nginx:1' }\n" + config;
    var layout = generate();
    Path folder = layout.composeFile().resolveSibling("proxy");

    assertThat(folder.resolve("Dockerfile")).content().contains("FROM my/nginx:1\n");
    assertThat(layout.plan().routes()).isNotEmpty();
    for (var route : layout.plan().routes()) {
      String server = "      set $server " + route.container() + ":8080;\n";
      assertThat(folder.resolve("nginx.conf"))
          .content()
          .contains(
              "location = \"" + route.path() + "\" {\n" + server,
              "location \"" + route.path() + "/\" {\n" + server,
              "return 404");
    }
    assertThat(layout.composeFile())
        .content()
        .contains(
            "  proxy:\n    image: " + layout.images().get("proxy") + "\n",
            "    ports: [\"8000:8080\"]\n");
    assertThat(new BuildFolderWriter(this.folder.resolve("work")).readPlan("wfstack-stack"))
        .isEqualTo(layout.plan());
  }

  @Test
  void aContextRootCannotAddProxySettings() throws Exception {
    config = "proxy: { port: 8000 }\n" + config;
    var plan = generate().plan();
    var first = plan.containers().getFirst();
    var service = first.services().getFirst();
    var hostile =
        new ContainerPlan.ServicePlan(
            service.name(),
            service.version(),
            service.source(),
            service.earName(),
            service.file(),
            service.sha256(),
            List.of("/", "/a\" { return 200; } \\"));
    var changed = plan.withContainers(List.of(first.withServices(List.of(hostile))));

    assertThat(new BuildFolderWriter(folder.resolve("work")).updateProxy(changed))
        .content()
        .contains(
            "    location / {\n      set $server " + first.name(),
            "location = \"/a\\\" { return 200; } \\\\\" {\n")
        .doesNotContain("return 404");
  }
}
