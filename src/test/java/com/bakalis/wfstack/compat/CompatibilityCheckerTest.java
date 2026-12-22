package com.bakalis.wfstack.compat;

import static org.assertj.core.api.Assertions.assertThat;

import com.bakalis.wfstack.config.ConfigLoader;
import com.bakalis.wfstack.inspect.EarReport;
import com.bakalis.wfstack.inspect.EarReport.BundledResource;
import com.bakalis.wfstack.inspect.EarReport.Bytecode;
import com.bakalis.wfstack.inspect.EarReport.Certainty;
import com.bakalis.wfstack.inspect.EarReport.ContextRoot;
import com.bakalis.wfstack.inspect.EarReport.DestinationType;
import com.bakalis.wfstack.inspect.EarReport.JmsDestination;
import com.bakalis.wfstack.inspect.EarReport.Namespace;
import com.bakalis.wfstack.inspect.EarReport.NamespaceUse;
import com.bakalis.wfstack.inspect.EarReport.Reference;
import com.bakalis.wfstack.inspect.EarReport.ResourceKind;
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

/** C4 and C7 to C12. The generation tests cover C1 to C3, which need real class files. */
class CompatibilityCheckerTest {
  private static final String CONFIG =
      """
      version: 1
      runtimes:
        a: { wildfly: 26.1.3.Final, java: 11 }
        b: { wildfly: 26.1.3.Final, java: 11 }
      drivers: { pg: { gav: 'org.pg:pg:1.0', module: org.pg, class: org.pg.Driver } }
      services:
        - name: one
          artifact: com.acme:one
          version: 1
          runtime: a
          datasources:
            - { name: DS, jndi: 'java:jboss/datasources/DS', driver: pg, url: 'jdbc:pg://db/x' }
          jms: { queues: [ { name: Q, jndi: ['java:/jms/queue/Q'] } ] }
        - { name: two, artifact: 'com.acme:two', version: 1, runtime: a }
        - { name: far, artifact: 'com.acme:far', version: 1, runtime: b }
      """;

  @TempDir Path folder;
  private String config = CONFIG;
  private String host = "linux/arm64";
  private boolean strict;
  private final Map<String, EarReport> reports = new HashMap<>();

  private static final class Ear {
    List<ContextRoot> roots = List.of();
    List<JmsDestination> consumed = List.of();
    List<JmsDestination> produced = List.of();
    List<BundledResource> bundled = List.of();
    List<Reference> datasources = List.of();
    boolean emulation;
  }

  private Ear ear(String service, java.util.function.Consumer<Ear> content) {
    var ear = new Ear();
    content.accept(ear);
    var none = new NamespaceUse(Namespace.NONE, null, null);
    reports.put(
        service,
        new EarReport(
            service,
            service + ".ear",
            null,
            none,
            none,
            ear.roots,
            ear.consumed,
            ear.produced,
            ear.bundled,
            ear.datasources,
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            ear.emulation,
            List.of()));
    return ear;
  }

  private static List<JmsDestination> queue(String name, Certainty certainty) {
    return List.of(new JmsDestination(name, DestinationType.QUEUE, certainty, List.of("a.jar")));
  }

  private List<String> findings() throws Exception {
    Path file = Files.writeString(folder.resolve("stack.yaml"), config);
    var loaded = new ConfigLoader(Map.of("H", "localhost")).load(file);
    var checker = new CompatibilityChecker(CompatMatrix.load());
    var findings = checker.checkConfig(loaded);
    findings.addAll(checker.checkEars(loaded, reports, host, strict));
    return findings.stream().map(f -> f.level() + " " + f.message()).toList();
  }

  @Test
  void c4SameContextRootInOneContainerOnly() throws Exception {
    for (String service : List.of("one", "two", "far")) {
      ear(service, e -> e.roots = List.of(new ContextRoot("/shop", "a.war")));
    }
    assertThat(findings()).singleElement().asString().startsWith("ERROR [C4] two and one");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "java:jboss/datasources/DS", // declared by the other service of this container
        "java:/jboss/datasources/DS",
        "java:jboss/datasources/ExampleDS",
        "java:comp/DefaultDataSource",
        "java:/${some.property}"
      })
  void c7AcceptsWhatExists(String name) throws Exception {
    ear("two", e -> e.datasources = List.of(new Reference(name, List.of("x"))));
    assertThat(findings()).isEmpty();
  }

  @Test
  void c7UndeclaredLookups() throws Exception {
    ear(
        "far",
        e -> e.datasources = List.of(new Reference("java:jboss/datasources/DS", List.of("x"))));
    ear("two", e -> e.consumed = queue("java:/jms/queue/Other", Certainty.DECLARED));
    ear("one", e -> e.produced = queue("java:/jms/queue/Guess", Certainty.POSSIBLE));
    assertThat(findings())
        .hasSize(2)
        .allMatch(f -> f.startsWith("WARNING [C7]"))
        .anyMatch(f -> f.contains("far looks up java:jboss/datasources/DS"))
        .anyMatch(f -> f.contains("two looks up java:/jms/queue/Other"));
  }

  @Test
  void c8ResourceInTheEarAndInTheConfig() throws Exception {
    ear(
        "one",
        e ->
            e.bundled =
                List.of(
                    new BundledResource(
                        ResourceKind.DATASOURCE,
                        "java:jboss/datasources/DS",
                        List.of("META-INF/x-ds.xml"))));
    assertThat(findings()).singleElement().asString().startsWith("WARNING [C8] one defines");
  }

  @Test
  void c9NativeLibrariesOnArm() throws Exception {
    ear("one", e -> e.emulation = true);
    assertThat(findings()).singleElement().asString().startsWith("WARNING [C9]");
    strict = true;
    assertThat(findings()).singleElement().asString().startsWith("ERROR [C9]");
    host = "linux/amd64";
    assertThat(findings()).isEmpty();
    host = "linux/arm64";
    config = CONFIG.replace("a: { wildfly", "a: { platform: linux/amd64, wildfly");
    assertThat(findings()).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({"DECLARED, ERROR", "POSSIBLE, WARNING"})
  void c10MessagesToAnotherContainer(Certainty certainty, String level) throws Exception {
    // The consumer uses the queue's name and not its JNDI name's usual spelling.
    ear("far", e -> e.consumed = queue("jms/queue/Q", Certainty.POSSIBLE));
    ear("one", e -> e.produced = queue("java:/jms/queue/Q", certainty));
    assertThat(findings())
        .singleElement()
        .asString()
        .startsWith(
            level + " [C10] one sends to java:/jms/queue/Q, which is consumed on runtime b");

    ear("two", e -> e.consumed = queue("java:/jms/queue/Q", Certainty.DECLARED));
    assertThat(findings()).isEmpty();
  }

  @Test
  void c11DriverForANewerJava() {
    var bytecode = new Bytecode(55, 11, "a/A.class");
    assertThat(CompatibilityChecker.checkDriver("ora", "ojdbc11.jar", bytecode, 8))
        .singleElement()
        .satisfies(f -> assertThat(f.message()).contains("[C11]", "overrides.java8"));
    assertThat(CompatibilityChecker.checkDriver("ora", "ojdbc11.jar", bytecode, 11)).isEmpty();
    assertThat(CompatibilityChecker.checkDriver("ora", "empty.jar", null, 8)).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({
    "jdbc:pg://localhost:1/x, true",
    "jdbc:pg://127.0.0.1/x, true",
    "jdbc:o:@(HOST=LOCALHOST), true",
    "'jdbc:pg://${env:H}/x', true",
    "jdbc:pg://localhost.example.com/x, false",
    "jdbc:pg://my-localhost/x, false"
  })
  void c12Localhost(String url, boolean warning) throws Exception {
    config = CONFIG.replace("jdbc:pg://db/x", url);
    assertThat(findings()).hasSize(warning ? 1 : 0).allMatch(f -> f.startsWith("WARNING [C12]"));
  }
}
