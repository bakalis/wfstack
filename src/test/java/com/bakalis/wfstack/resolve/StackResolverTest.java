package com.bakalis.wfstack.resolve;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bakalis.wfstack.config.ConfigLoader;
import com.bakalis.wfstack.util.Console;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine.Help.Ansi;

class StackResolverTest {
  @TempDir Path folder;

  private StackResolver resolver() throws Exception {
    for (String path :
        new String[] {"a/s-ear/1/s-ear-1.ear", "d/d11/1/d11-1.jar", "d/d8/1/d8-1.jar"}) {
      Path file = folder.resolve("repo").resolve(path);
      Files.createDirectories(file.getParent());
      Files.writeString(file, path);
    }
    String service =
        "{ name: %s, artifact: 'a:s-ear', version: '1', runtime: %s, datasources: "
            + "[ { name: D, jndi: 'java:/D', driver: ora, url: x } ] }";
    Path config =
        Files.writeString(
            folder.resolve("stack.yaml"),
            """
            version: 1
            localRepository: repo
            runtimes:
              old: { wildfly: 10.1.0.Final, java: 8 }
              new: { wildfly: 33.0.2.Final, java: 17 }
            drivers:
              ora: { gav: 'd:d11:1', overrides: { java8: 'd:d8:1' }, module: m, class: C }
              unused: { gav: 'd:missing:1', module: m, class: C }
            services:
              - %s
              - %s
            """
                .formatted(service.formatted("b", "old"), service.formatted("a", "new")));
    var out = new PrintWriter(new StringWriter());
    return new StackResolver(
        new ConfigLoader(Map.of()).load(config),
        folder.resolve("work"),
        false,
        folder,
        Map.of(),
        new Console(out, out, Ansi.OFF, false));
  }

  @Test
  void resolvesOnlyUsedDriversWithTheOverrideForTheJavaVersion() throws Exception {
    var stack = resolver().resolveAll(null);

    assertThat(stack.services()).containsOnlyKeys("a", "b");
    assertThat(stack.drivers()).containsOnlyKeys("ora", "ora:java8");
    assertThat(stack.drivers().get("ora:java8").coordinates()).hasToString("d:d8:jar:1");
  }

  @Test
  void lockFileSurvivesARoundTripAndLimitsTheNextRun() throws Exception {
    var resolver = resolver();
    Path file = folder.resolve("stack.lock");
    var lock = LockFile.of(resolver.resolveAll(null), Instant.parse("2026-01-01T00:00:00.5Z"));

    assertThat(lock.writeIfChanged(file)).isTrue();
    assertThat(LockFile.read(file)).isEqualTo(lock);
    assertThat(lock.generatedAt()).isEqualTo("2026-01-01T00:00:00Z");
    assertThat(lock.artifacts()).containsOnlyKeys("a", "b", "driver:ora", "driver:ora:java8");
    assertThat(resolver.resolveAll(LockFile.read(file)).services()).hasSize(2);

    lock.artifacts().remove("a");
    assertThatThrownBy(() -> resolver.resolveAll(lock))
        .hasMessageContaining("a: not in the lock file");
  }
}
