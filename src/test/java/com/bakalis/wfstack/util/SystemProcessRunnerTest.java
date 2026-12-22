package com.bakalis.wfstack.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import picocli.CommandLine.Help.Ansi;

class SystemProcessRunnerTest {
  private final StringWriter err = new StringWriter();
  private final ProcessRunner runner =
      new SystemProcessRunner(
          new Console(new PrintWriter(new StringWriter()), new PrintWriter(err), Ansi.OFF, true));
  private final Path here = Path.of(".").toAbsolutePath();

  @Test
  void capturesOutputAndPrintsTheCommandWhenVerbose() {
    String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();

    var result = runner.run(List.of(java, "--version"), here);

    assertThat(result.exitCode()).isZero();
    assertThat(result.stdout()).isNotBlank();
    assertThat(err.toString()).contains("--version");
  }

  @Test
  void namesACommandThatDoesNotExist() {
    assertThatThrownBy(() -> runner.run(List.of("wfstack-no-such-command"), here))
        .isInstanceOf(WfstackException.class)
        .hasMessageContaining("wfstack-no-such-command");
  }
}
