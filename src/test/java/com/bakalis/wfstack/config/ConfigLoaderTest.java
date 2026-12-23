package com.bakalis.wfstack.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bakalis.wfstack.compat.Finding;
import com.bakalis.wfstack.util.WfstackException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ConfigLoaderTest {
  private static final Map<String, String> SHELL =
      Map.of("DB_USER", "u", "DB_PASS", "p", "NEXUS_USER", "n", "NEXUS_PASS", "s");

  private static final String VALID =
      """
      version: 1
      nexus:
        repositories:
          - https://nexus.example.com/maven-public
        credentials:
          env: { user: NEXUS_USER, password: NEXUS_PASS }
        excludeVersions: ['.*-RC\\d+']
      runtimes:
        wf33: { wildfly: 33.0.2.Final, java: 17 }
        wf10: { wildfly: 10.1.0.Final, java: 8, profile: standalone-full.xml }
      drivers:
        pg: { gav: 'org.postgresql:postgresql:42.7.4', module: org.postgresql, class: org.postgresql.Driver }
      services:
        - name: orders
          artifact: com.acme:orders-ear
          version: 2.4
          runtime: wf33
          datasources:
            - name: OrdersDS
              jndi: java:jboss/datasources/OrdersDS
              driver: pg
              url: jdbc:postgresql://db/orders
              user: ${env:DB_USER}
              password: ${env:DB_PASS}
              pool: { min: 5, max: 30 }
          jms:
            queues:
              - { name: Q, jndi: ['java:/q/A', 'java:/q/B'] }
        - name: billing
          artifact: com.acme:billing-ear:shaded
          runtime: wf33
      """;

  @TempDir Path folder;

  private LoadedConfig load(String yaml) throws Exception {
    return new ConfigLoader(SHELL).load(Files.writeString(folder.resolve("stack.yaml"), yaml));
  }

  private List<String> problems(String find, String replacement) throws Exception {
    assertThat(VALID).contains(find);
    return load(VALID.replace(find, replacement)).findings().stream()
        .map(Finding::toString)
        .toList();
  }

  @Test
  void readsAValidConfigAndFillsInDefaults() throws Exception {
    var loaded = load(VALID);

    assertThat(loaded.findings()).isEmpty();
    var config = loaded.config();
    assertThat(config.ports()).isEqualTo(new StackConfig.Ports(8080, 9990, 8787));
    assertThat(config.localRepository()).isEqualTo("auto");
    assertThat(config.runtimes().get("wf33").profile()).isEqualTo("standalone.xml");
    assertThat(config.managementConsole().enabled()).isFalse();
    assertThat(config.services().get(0).version()).isEqualTo("2.4");
    assertThat(config.services().get(0).datasources().get(0).password())
        .isEqualTo("${env:DB_PASS}");
    assertThat(config.services().get(1).version()).isNull();
    assertThat(loaded.lockFile()).hasFileName("stack.lock");
  }

  @Test
  void acceptsTheExampleFromTheDesign() throws Exception {
    String design = Files.readString(Path.of("docs/DESIGN.md"));
    int start = design.indexOf("version: 1 ");
    String example = design.substring(start, design.indexOf("```", start));

    var findings = load(example).findings();

    // Only the example's own environment variables are missing here.
    assertThat(findings).isNotEmpty().allMatch(f -> f.message().contains("is not set"));
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      quoteCharacter = '`',
      value = {
        "    runtime: wf33\\n    datasources | "
            + "    runtyme: wf33\\n    datasources | stack.yaml:17:5: services[0]: unknown key 'runtyme'",
        "version: 1\\n | version: 2\\n | stack.yaml:1:1: version: ",
        "java: 17 | java: 9 | stack.yaml:9:",
        "wildfly: 33.0.2.Final | wildfly: 33 | runtimes.wf33.wildfly",
        "jndi: java:jboss/datasources/OrdersDS | jndi: jdbc/OrdersDS | stack.yaml:20:",
        "driver: pg | driver: nope | stack.yaml:21:9: services[0].datasources[0].driver: no driver named 'nope'",
        "runtime: wf33\\n    datasources | runtime: nope\\n    datasources | no runtime named 'nope'",
        "name: billing | name: orders | service name 'orders' is used twice",
        "${env:DB_USER} | ${env:NOPE} | stack.yaml:23:9: services[0].datasources[0].user: environment variable NOPE is not set",
        "jdbc:postgresql://db/orders | jdbc:${env:DB-HOST} | malformed reference",
        "password: NEXUS_PASS | password: NOPE | environment variable NOPE is not set",
        "min: 5 | min: 50 | min is greater than max",
        "'.*-RC\\\\d+' | '[' | not a valid regular expression",
        "https://nexus.example.com/ | nexus/ | must be an absolute http or https URL",
        "https://nexus.example.com/ | http://nexus.example.com/ | allowInsecureHttp",
        "https://nexus.example.com/ | https://a:b@nexus.example.com/ | must not contain a user",
      })
  void reportsProblemsWithTheirLocation(String find, String replacement, String expected)
      throws Exception {
    assertThat(problems(unescape(find), unescape(replacement)))
        .anySatisfy(problem -> assertThat(problem).contains(expected));
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "environment: { JAVA_OPTS: x } | environment.JAVA_OPTS: use javaOpts",
        "environment: { WFSTACK_DEBUG: x } | set by wfstack",
        "environment: { A-B: x } | A-B",
        "environment: { A: null } | environment.A: null found",
        "environment: { A: '${env:NOPE}' } | NOPE is not set",
        "environment: { DB_USER: other } | which would get this value instead",
        "environment: { API_TOKEN: abc } | looks like a secret",
        "networks: { wfstack: {} } | networks.wfstack: this name is taken",
        "networks: { a: { extern: true } } | unknown key 'extern'",
        "components: { a: { type: container } } | components.a: a component of type container needs an image",
        "components: { a: { type: kafka } } | components.a.type",
        "components: { wf-a: { type: container, image: x } } | names that start with wf-",
        "components: { a: { type: container, image: x, publish: ['70000:1'] } } | not a pair of ports",
        "components: { a: { type: container, image: x, publish: ['80'] } } | publish",
        "components: { a: { type: container, image: x, volumes: ['b:/x'] } } | no volume named 'b'",
        "components: { a: { type: container, image: x, environment: { MY_PASSWORD: y } } } | looks like a secret",
        "environment: { A: '${component:b.address}' } | environment.A: no component named 'b'",
        "environment: { A: '${component:b}' } | malformed reference",
      })
  void reportsProblemsInTheStacksOwnSettings(String line, String expected) throws Exception {
    assertThat(problems("runtimes:\n", line + "\nruntimes:\n"))
        .singleElement()
        .satisfies(problem -> assertThat(problem).contains(expected));
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "networks: [nope] | runtimes.wf33.networks[0]: no network named 'nope'",
        "volumes: ['nope:/data'] | no volume named 'nope'",
        "volumes: ['./nope:/data'] | there is no ",
        "volumes: ['data'] | write it as source:/path/in/container",
        "volumes: ['.:/data', '.:/data/'] | /data is used twice",
        "volumes: ['.:/opt/jboss/wildfly/standalone'] | would hide files",
        "volumes: ['.:/opt/jboss/wildfly/standalone/deployments'] | would hide files",
        "volumes: ['${env:DB_USER}:/data'] | must be absolute",
      })
  void reportsProblemsInARuntimesSettings(String setting, String expected) throws Exception {
    assertThat(problems("java: 17 }", "java: 17, " + setting + " }"))
        .singleElement()
        .satisfies(problem -> assertThat(problem).contains(expected));
  }

  private LoadedConfig loadWith(Map<String, String> variables, String yaml) throws Exception {
    var shell = new HashMap<>(SHELL);
    shell.putAll(variables);
    return new ConfigLoader(shell).load(Files.writeString(folder.resolve("stack.yaml"), yaml));
  }

  @Test
  void fillsInTheVariablesThatWfstackReadsItself() throws Exception {
    var loaded =
        loadWith(
            Map.of(
                "HOST",
                "nexus.example.com",
                "V",
                "1.10",
                "PG",
                "42.7.4",
                "JAVA",
                "17",
                "MAX",
                "9",
                "ON",
                "true",
                "RUNTIME",
                "wf33"),
            VALID
                .replace("https://nexus.example.com/", "https://${env:HOST}/")
                .replace("version: 2.4", "version: ${env:V}")
                .replace("postgresql:42.7.4", "postgresql:${env:PG}")
                .replace("java: 17 }", "java: '${env:JAVA}' }")
                .replace("max: 30", "max: '${env:MAX}'")
                .replace("  excludeVersions", "  allowInsecureHttp: ${env:ON}\n  excludeVersions")
                .replace(
                    "runtime: wf33\n    datasources", "runtime: ${env:RUNTIME}\n    datasources"));

    assertThat(loaded.findings()).isEmpty();
    var config = loaded.config();
    assertThat(config.nexus().repositories().getFirst().url())
        .isEqualTo("https://nexus.example.com/maven-public");
    assertThat(config.nexus().allowInsecureHttp()).isTrue();
    assertThat(config.drivers().get("pg").gav()).isEqualTo("org.postgresql:postgresql:42.7.4");
    assertThat(config.runtimes().get("wf33").java()).isEqualTo(17);
    var orders = config.services().getFirst();
    assertThat(orders.version()).isEqualTo("1.10");
    assertThat(orders.runtime()).isEqualTo("wf33");
    assertThat(orders.datasources().getFirst().pool()).isEqualTo(new StackConfig.Pool(5, 9));
  }

  /** Whatever is filled in may end up in a generated file, so this list guards the secrets. */
  @Test
  void keepsTheReferencesThatAreReadWhenTheContainersStart() throws Exception {
    String x = "'${env:X}'";
    var loaded =
        loadWith(
            Map.of("X", "the-secret"),
            VALID
                    .replace("//db/orders", "//${env:X}/orders")
                    .replace(
                        "runtimes:\n",
                        ("environment: { A: %1$s }\nmanagementConsole: { enabled: true, user: %1$s, password: %1$s }\n"
                                + "components: { c: { type: container, image: i, environment: { B: %1$s }, command: [%1$s], ready: [%1$s] } }\n"
                                + "runtimes:\n")
                            .formatted(x))
                    .replace(
                        "java: 17 }",
                        "java: 17, javaOpts: %1$s, cli: [%1$s], environment: { C: %1$s } }"
                            .formatted(x))
                + "    environment: { D: %1$s }\n    systemProperties: { e: %1$s }\n    cli: [%1$s]\n"
                    .formatted(x));

    assertThat(loaded.findings()).isEmpty();
    assertThat(loaded.config().toString()).doesNotContain("the-secret");
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "version: ${env:NOPE} | stack.yaml:16:5: services[0].version: environment variable NOPE is not set",
        "version: ${env:EMPTY} | services[0].version: environment variable EMPTY is empty",
        "version: ${env:A-B} | services[0].version: malformed reference",
        "version: ${env:BAD} | (value from BAD)",
      })
  void reportsAVariableThatCannotBeFilledInOnce(String version, String expected) throws Exception {
    var loaded =
        loadWith(Map.of("EMPTY", "", "BAD", "../x"), VALID.replace("version: 2.4", version));

    assertThat(loaded.config()).isNull();
    assertThat(loaded.findings())
        .singleElement()
        .satisfies(f -> assertThat(f.toString()).contains(expected).doesNotContain("../x"));
  }

  @Test
  void mergesTheEnvironmentAndKeepsValuesAsWritten() throws Exception {
    var loaded =
        load(
            VALID
                    .replace(
                        "runtimes:\n",
                        "environment: { A: stack, B: stack, C: stack, V: 1.10, T: true }\n"
                            + "networks: { one: , two: { external: true } }\nruntimes:\n")
                    .replace("java: 17 }", "java: 17, environment: { B: runtime, C: runtime } }")
                    .replace("profile: standalone-full.xml", "networks: [two]")
                + "    environment: { C: service, DB_USER: '${env:DB_USER}' }\n");

    assertThat(loaded.findings()).isEmpty();
    assertThat(loaded.config().environmentOf("wf33"))
        .containsEntry("A", "stack")
        .containsEntry("B", "runtime")
        .containsEntry("C", "service")
        .containsEntry("V", "1.10")
        .containsEntry("T", "true");
    assertThat(loaded.config().networksOf("wf33")).containsExactly("one", "two");
    assertThat(loaded.config().networksOf("wf10")).containsExactly("two");
  }

  @Test
  void fillsInWhereComponentsAre() throws Exception {
    String components =
        "components: { db: { type: container, image: x, port: 5432 }, "
            + "mail: { type: container, image: x, environment: { JAVA_OPTS: a } } }\n";
    var loaded =
        load(
            components
                + VALID.replace("//db/orders", "//${component:db.address}/${env:DB_USER}")
                + "    systemProperties: { db.host: '${component:db.host}', db.port: '${component:db.port}', n: 1.10 }\n");

    assertThat(loaded.findings()).isEmpty();
    assertThat(loaded.config().services().get(0).datasources().get(0).url())
        .isEqualTo("jdbc:postgresql://db:5432/${env:DB_USER}");
    assertThat(loaded.config().systemPropertiesOf("wf33"))
        .isEqualTo(Map.of("db.host", "db", "db.port", "5432", "n", "1.10"));

    var broken = load(components + "environment: { A: '${component:mail.port}' }\n" + VALID);
    assertThat(broken.findings())
        .singleElement()
        .satisfies(
            f -> assertThat(f.toString()).contains("stack.yaml:2:", "'mail' has no port setting"));
  }

  @Test
  void servicesOfOneServerCannotDisagreeAboutAProperty() throws Exception {
    String first =
        VALID.replace("    datasources:", "    systemProperties: { a.b: x }\n    datasources:");
    assertThat(load(first + "    systemProperties: { a.b: y }\n").findings())
        .singleElement()
        .satisfies(f -> assertThat(f.message()).contains("'a.b' is already declared"));
  }

  @Test
  void servicesOfOneServerCannotDisagreeAboutAVariable() throws Exception {
    String first =
        VALID.replace("    datasources:", "    environment: { MODE: a }\n    datasources:");
    assertThat(load(first + "    environment: { MODE: a }\n").findings()).isEmpty();
    assertThat(load(first + "    environment: { MODE: b }\n").findings())
        .singleElement()
        .satisfies(f -> assertThat(f.message()).contains("'MODE' is already declared"));
  }

  @ParameterizedTest
  @CsvSource({
    "data:/x, data, false, false",
    "./a b:/x:ro, ./a b, true, true",
    "C:\\data:/x:rw, C:\\data, true, false",
    "~/d:/x/, ~/d, true, false",
  })
  void readsMounts(String text, String source, boolean path, boolean readOnly) {
    var mount = Mount.parse(text);
    assertThat(mount).isEqualTo(new Mount(source, "/x", readOnly));
    assertThat(mount.isPath()).isEqualTo(path);
  }

  private static String unescape(String text) {
    return text.replace("\\\\", "\0").replace("\\n", "\n").replace("\0", "\\");
  }

  @Test
  void sendsALoginOverPlainHttpOnlyWhenAllowed() throws Exception {
    String http = VALID.replace("https://nexus", "http://nexus");
    String credentials = "  credentials:\n    env: { user: NEXUS_USER, password: NEXUS_PASS }\n";
    assertThat(http).contains(credentials.indent(0));

    assertThat(
            load(http.replace("  excludeVersions", "  allowInsecureHttp: true\n  excludeVersions"))
                .findings())
        .isEmpty();
    assertThat(load(http.replace(credentials, "")).findings()).isEmpty();
  }

  @Test
  void repositoriesMayHaveAnId() throws Exception {
    String url = "- https://nexus.example.com/maven-public";
    var loaded = load(VALID.replace(url, "- { id: corp, url: 'https://nexus.example.com/' }"));

    assertThat(loaded.findings()).isEmpty();
    assertThat(loaded.config().nexus().repositories())
        .containsExactly(new StackConfig.Repository("corp", "https://nexus.example.com/"));
    assertThat(problems(url, "- { id: corp }")).singleElement().asString().contains("url");
    assertThat(problems(url, "- { id: corp, url: nope }"))
        .singleElement()
        .asString()
        .contains("repositories[0].url: must be an absolute");
  }

  @Test
  void warnsAboutLiteralSecrets() throws Exception {
    var loaded = load(VALID.replace("${env:DB_PASS}", "hunter2"));

    assertThat(loaded.hasErrors()).isFalse();
    assertThat(loaded.findings())
        .singleElement()
        .satisfies(f -> assertThat(f.message()).contains("password").doesNotContain("hunter2"));
  }

  @Test
  void rejectsOneJndiNameWithDifferentSettingsOnlyOnTheSameRuntime() throws Exception {
    String jms =
        """
              runtime: %s
              jms: { queues: [ { name: Q, jndi: ['java:/q/B'%s] } ] }
        """;
    String billing = "    artifact: com.acme:billing-ear:shaded\n";
    String original = billing + "    runtime: wf33\n";
    String indented = jms.indent(-2);

    assertThat(problems(original, billing + indented.formatted("wf33", "")))
        .anySatisfy(
            p -> assertThat(p).contains("'java:/q/B' is already declared").contains("orders"));
    assertThat(problems(original, billing + indented.formatted("wf33", ", 'java:/q/A'"))).isEmpty();
    assertThat(problems(original, billing + indented.formatted("wf10", ""))).isEmpty();
  }

  @Test
  void unpinnedServiceNeedsARepository() throws Exception {
    String repositories = "    - https://nexus.example.com/maven-public\n";
    assertThat(VALID).contains(repositories);
    var loaded = load(VALID.replace("  repositories:\n" + repositories, ""));

    assertThat(loaded.findings())
        .singleElement()
        .satisfies(f -> assertThat(f.message()).contains("'billing' has no version"));
  }

  @Test
  void reportsSyntaxErrorsAndDuplicateKeysWithALine() throws Exception {
    assertThat(load("version: 1\nservices: [\n").findings())
        .singleElement()
        .satisfies(
            f -> assertThat(f.toString()).startsWith("stack.yaml:").contains("not valid YAML"));
    assertThat(load("version: 1\nversion: 1\n").findings().getFirst().location())
        .startsWith("stack.yaml:2:");
    assertThat(load("").findings()).singleElement();
  }

  @Test
  void readsDotEnvButPrefersTheShell() throws Exception {
    Path config = folder.resolve("stack.yaml");
    Files.writeString(
        folder.resolve(".env"),
        """
        # comment
        A=plain # trailing
        export B="quoted # kept"
        C='from file'
        """);

    var environment = Environment.load(Map.of("C", "from shell"), config);

    assertThat(environment.expand("${env:A}|${env:B}|${env:C}"))
        .isEqualTo("plain|quoted # kept|from shell");
    assertThatThrownBy(() -> environment.expand("${env:D}")).isInstanceOf(WfstackException.class);
  }

  // --- modules, resource adapters, WAR files, templates ---

  private static final String ADAPTER =
      """
      resourceAdapters:
        mq:
          artifact: com.acme:mq-ra:9.3
          properties: { trace: false, level: 1.10 }
          connectionFactories:
            - { name: CF, jndi: 'java:/jms/CF', class: a.B$C, properties: { host: h, password: '${env:DB_PASS}' } }
          adminObjects:
            - { name: Q, jndi: 'java:/jms/queue/Q', class: a.Q, properties: { base: Q.IN } }
      """;

  @Test
  void readsModulesAdaptersAndWars() throws Exception {
    Files.writeString(folder.resolve("a.jar"), "jar");
    var loaded =
        load(
            "modules: { login: { name: com.acme.login, jars: [./a.jar, 'com.acme:b:1:c'], dependencies: ['x.y:2'] } }\n"
                + ADAPTER
                + VALID
                    .replace("java: 17 }", "java: 17, modules: [login], resourceAdapters: [mq] }")
                    .replace(
                        "artifact: com.acme:billing-ear:shaded",
                        "type: war\n    artifact: com.acme:billing"));

    assertThat(loaded.findings()).isEmpty();
    var config = loaded.config();
    var adapter = config.resourceAdaptersOf("wf33").getFirst();
    assertThat(adapter.deployedAs()).isEqualTo("mq-ra.rar");
    assertThat(adapter.properties()).isEqualTo(Map.of("trace", "false", "level", "1.10"));
    assertThat(config.modulesOf("wf33").getFirst().jars()).hasSize(2);
    assertThat(config.variablesReadBy("wf33")).contains("DB_PASS");
    assertThat(config.service("billing").deployedAs("billing-3.war")).isEqualTo("billing.war");
    assertThat(config.service("orders").deployedAs("orders-ear-2.4.ear"))
        .isEqualTo("orders-ear-2.4.ear");
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "resourceAdapters: [nope] | no resource adapter named 'nope'",
        "resourceAdapters: [mq, mq2] | java:/jms/CF' is already declared by resource adapter 'mq'",
        "resourceAdapters: [mq, same] | another adapter of this runtime is also mq-ra.rar",
        "resourceAdapters: [d1, d2] | only one adapter of a runtime can have defaultForBeans",
        "resourceAdapters: [clash] | java:/q/A' is already declared by service 'orders'",
        "modules: [nope] | no module named 'nope'",
        "modules: [m1, m2] | another module of this runtime is also a.b",
      })
  void reportsProblemsWithWhatARuntimeLists(String setting, String expected) throws Exception {
    String others =
        """
          mq2:
            artifact: com.acme:mq2:1
            connectionFactories: [ { name: CF, jndi: 'java:/jms/CF', class: a.B } ]
          same: { artifact: 'com.acme:other:1', fileName: mq-ra.rar }
          d1: { artifact: 'com.acme:d1:1', defaultForBeans: true }
          d2: { artifact: 'com.acme:d2:1', defaultForBeans: true }
          clash:
            artifact: com.acme:clash:1
            adminObjects: [ { name: A, jndi: 'java:/q/A', class: a.B } ]
        modules:
          m1: { name: a.b, jars: ['g:a:1'] }
          m2: { name: a.b, jars: ['g:b:1'] }
        """;
    assertThat(
            load(ADAPTER + others + VALID.replace("java: 17 }", "java: 17, " + setting + " }"))
                .findings())
        .singleElement()
        .satisfies(f -> assertThat(f.toString()).contains(expected));
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "modules: { m: { name: a.b, jars: [./none.jar] } } | there is no file",
        "modules: { m: { name: a.b, jars: ['g:a'] } } | modules.m.jars[0]",
        "modules: { m: { name: a..b, jars: ['g:a:1'] } } | modules.m.name",
        "resourceAdapters: { r: { artifact: 'g:a:1', fileName: a.jar } } | resourceAdapters.r.fileName",
        "resourceAdapters: { r: { artifact: 'g:a:1', properties: { password: x } } } | looks like a secret",
      })
  void reportsProblemsInModulesAndAdapters(String line, String expected) throws Exception {
    assertThat(load(line + "\n" + VALID).findings())
        .singleElement()
        .satisfies(f -> assertThat(f.toString()).contains(expected));
  }

  @Test
  void theFileNameOfAServiceMustFitItsType() throws Exception {
    assertThat(problems("name: billing", "name: billing\n    fileName: billing.war"))
        .singleElement()
        .asString()
        .contains("must end with .ear");
  }

  private static final String TEMPLATED =
      VALID
          .replace(
              "services:\n",
              """
              datasourceTemplates:
                main:
                  driver: pg
                  jndi: java:/jdbc/{name}
                  url: jdbc:postgresql://db/app?name={name}
                  pool: { min: 1, max: 9 }
              services:
              """)
          .concat(
              "    datasources:\n"
                  + "      - { name: ADS, template: main, user: '${env:DB_USER}',"
                  + " password: '${env:DB_PASS}', pool: { max: 3 } }\n"
                  + "      - { name: BDS, template: main, jndi: 'java:/B' }\n");

  @Test
  void datasourcesTakeSettingsFromATemplate() throws Exception {
    var loaded = load(TEMPLATED);

    assertThat(loaded.findings()).isEmpty();
    var datasources = loaded.config().service("billing").datasources();
    assertThat(datasources.get(0))
        .isEqualTo(
            new StackConfig.Datasource(
                "ADS",
                "java:/jdbc/ADS",
                "pg",
                "jdbc:postgresql://db/app?name=ADS",
                "${env:DB_USER}",
                "${env:DB_PASS}",
                false,
                new StackConfig.Pool(1, 3)));
    assertThat(datasources.get(1).jndi()).isEqualTo("java:/B");
  }

  @Test
  void comparesTheMergedDatasources() throws Exception {
    // Orders writes out what billing's template says, except for the pool.
    String orders =
        "jndi: java:/jdbc/ADS\n        driver: pg\n        url: jdbc:postgresql://db/app?name=ADS";
    String conflict =
        TEMPLATED.replace(
            "jndi: java:jboss/datasources/OrdersDS\n        driver: pg\n        url: jdbc:postgresql://db/orders",
            orders);
    assertThat(load(conflict).findings())
        .singleElement()
        .satisfies(f -> assertThat(f.message()).contains("'java:/jdbc/ADS' is already declared"));
  }

  @Test
  void reportsAnUnknownTemplateOnce() throws Exception {
    assertThat(
            load(TEMPLATED.replace("name: BDS, template: main", "name: BDS, template: x"))
                .findings())
        .singleElement()
        .satisfies(f -> assertThat(f.message()).contains("no datasource template named 'x'"));
  }

  @Test
  void warnsAboutAnEmptyLogin() throws Exception {
    var loaded = loadWith(Map.of("DB_PASS", " "), VALID);

    assertThat(loaded.hasErrors()).isFalse();
    assertThat(loaded.findings())
        .singleElement()
        .satisfies(f ->
            assertThat(f.message())
                .contains("datasources[0].password", "environment variable DB_PASS is empty"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"latest", "LATEST", "'${env:DB_USER}'"})
  void latestIsTheSameAsNoVersion(String version) throws Exception {
    var yaml = VALID.replace("version: 2.4", "version: " + version);
    var loaded = loadWith(Map.of("DB_USER", "latest"), yaml);

    assertThat(loaded.findings()).isEmpty();
    assertThat(loaded.config().service("orders").version()).isNull();
  }

  @Test
  void readsTheProxyAndKeepsItsNameFree() throws Exception {
    var config =
        loadWith(Map.of("DB_USER", "8000"), "proxy: { port: '${env:DB_USER}' }\n" + VALID).config();
    assertThat(config.proxy()).isEqualTo(new StackConfig.Proxy(8000, "nginx:1.30-alpine"));
    assertThat(load(VALID).config().proxy()).isNull();

    String taken = VALID.replace("name: billing", "name: proxy");
    assertThat(load(taken).findings()).isEmpty();
    String both =
        "proxy: { port: 1 }\ncomponents: { proxy: { type: container, image: a } }\n" + taken;
    assertThat(load(both).findings())
        .hasSize(2)
        .allSatisfy(f -> assertThat(f.message()).contains("taken by the proxy"));
  }
}
