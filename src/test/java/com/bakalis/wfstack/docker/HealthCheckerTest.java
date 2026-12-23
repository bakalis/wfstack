package com.bakalis.wfstack.docker;

import static org.assertj.core.api.Assertions.assertThat;

import com.bakalis.wfstack.docker.DockerCli.ContainerState;
import com.bakalis.wfstack.docker.StackStatus.DatasourceStatus;
import com.bakalis.wfstack.docker.StackStatus.DeploymentStatus;
import com.bakalis.wfstack.plan.ComponentPlan;
import com.bakalis.wfstack.plan.ContainerPlan;
import com.bakalis.wfstack.plan.ContainerPlan.DatasourcePlan;
import com.bakalis.wfstack.plan.ContainerPlan.ServicePlan;
import com.bakalis.wfstack.plan.StackPlan;
import com.bakalis.wfstack.util.ProcessRunner;
import com.bakalis.wfstack.util.ProcessRunner.Result;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class HealthCheckerTest {
  private static final String SUCCESS =
      "{\n    \"outcome\" => \"success\",\n    \"result\" => %s\n}\n";
  private static final String FAILURE =
      "{\n    \"outcome\" => \"failed\",\n    \"failure-description\" => \"no database\",\n"
          + "    \"rolled-back\" => true\n}\n";
  private static final Path HERE = Path.of("x");

  private static final StackPlan PLAN =
      new StackPlan(
          "p",
          List.of(),
          List.of(),
          List.of(),
          null,
          List.of(
              new ContainerPlan(
                  "wf-a",
                  "10.1.0.Final",
                  8,
                  "legacy",
                  "standalone.xml",
                  "b",
                  true,
                  null,
                  "linux/arm64",
                  8080,
                  9990,
                  null,
                  null,
                  1536,
                  List.of(new ServicePlan("s", "1", "local", "s-1.ear", HERE, "", List.of("/s"))),
                  List.of(),
                  List.of(
                      new DatasourcePlan(
                          "DS", "java:/DS", null, "u", null, null, false, null, null),
                      new DatasourcePlan(
                          "XA", "java:/XA", null, "u", null, null, true, null, null)),
                  List.of(),
                  List.of(),
                  List.of(),
                  Map.of(),
                  List.of(),
                  Map.of(),
                  List.of(),
                  List.of(),
                  null,
                  null,
                  null)));

  private static final class FakeRunner implements ProcessRunner {
    final List<String> cliCommands = new ArrayList<>();
    String states = "";
    Function<String, String> cli = command -> "";

    @Override
    public Result run(List<String> command, Path workingDirectory) {
      if (command.contains("ps")) {
        return new Result(0, states, "");
      }
      String cliCommand = command.getLast().substring("--command=".length());
      cliCommands.add(cliCommand);
      return new Result(0, cli.apply(cliCommand), "");
    }

    @Override
    public int runVisibly(List<String> command, Path workingDirectory) {
      return 0;
    }
  }

  private final FakeRunner runner = new FakeRunner();
  private final HealthChecker checker =
      new HealthChecker(
          new ProcessDockerCli(runner), new DockerCli.Project(Path.of("compose.yml"), null));

  private void container(String state, String health) {
    runner.states =
        "{\"Service\":\"wf-a\",\"State\":\"%s\",\"Health\":\"%s\"}\n".formatted(state, health);
  }

  private static String answer(String command, String status, String datasource) {
    if (command.contains("server-state")) {
      return "Picked up JAVA_TOOL_OPTIONS\n" + SUCCESS.formatted("\"running\"");
    }
    return command.startsWith("/deployment") ? status : datasource;
  }

  @Test
  void healthyWhenEverythingIsDeployed() {
    container("running", "healthy");
    runner.cli = c -> answer(c, SUCCESS.formatted("\"OK\""), SUCCESS.formatted("[true]"));

    var status = checker.check(PLAN);

    assertThat(status.isHealthy()).isTrue();
    assertThat(status.containers().getFirst().datasources())
        .containsExactly(new DatasourceStatus("DS", null), new DatasourceStatus("XA", null));
    assertThat(runner.cliCommands)
        .containsExactly(
            ":read-attribute(name=server-state)",
            "/deployment=s-1.ear:read-attribute(name=status)",
            "/subsystem=datasources/data-source=DS:test-connection-in-pool",
            "/subsystem=datasources/xa-data-source=XA:test-connection-in-pool");
  }

  @Test
  void aFailedDatasourceIsReportedButNotFatal() {
    container("running", "healthy");
    runner.cli = c -> answer(c, SUCCESS.formatted("\"OK\""), FAILURE);

    var status = checker.check(PLAN);

    assertThat(status.isHealthy()).isTrue();
    assertThat(status.containers().getFirst().datasources())
        .containsExactly(
            new DatasourceStatus("DS", "no database"), new DatasourceStatus("XA", "no database"));
  }

  @Test
  void aMissingDeploymentIsAFailure() {
    container("running", "healthy");
    runner.cli = c -> answer(c, FAILURE, SUCCESS.formatted("[true]"));

    var status = checker.check(PLAN);

    assertThat(status.isHealthy()).isFalse();
    assertThat(status.containers().getFirst().deployments())
        .containsExactly(new DeploymentStatus("s", "FAILED"));
  }

  @Test
  void stopsWaitingWhenTheContainerHasExited() {
    container("exited", "");

    checker.waitUntilStarted(PLAN, Duration.ofDays(1));

    var status = checker.check(PLAN);
    assertThat(status.isHealthy()).isFalse();
    assertThat(status.containers().getFirst().state()).isEqualTo("exited");
    assertThat(runner.cliCommands).isEmpty();
  }

  @Test
  void waitsWhileTheServerIsStillStarting() {
    container("running", "healthy");
    var states = new ArrayList<>(List.of("starting", "running"));
    runner.cli = c -> SUCCESS.formatted('"' + states.removeFirst() + '"');

    checker.waitUntilStarted(PLAN, Duration.ofSeconds(30));

    assertThat(states).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({
    "running, healthy, true, OK",
    "running, '', false, OK",
    "running, starting, true, starting",
    "running, unhealthy, true, unhealthy",
    "exited, '', false, exited",
  })
  void reportsTheStateOfComponents(String state, String health, boolean ready, String expected) {
    var component =
        new ComponentPlan(
            "wf-a",
            "i",
            null,
            List.of(),
            Map.of(),
            List.of(),
            List.of(),
            ready ? List.of("x") : List.of(),
            300,
            null);
    container(state, health);

    var status =
        checker.check(
            new StackPlan("p", List.of(), List.of(), List.of(component), null, List.of()));

    assertThat(status.components().getFirst().state()).isEqualTo(expected);
    assertThat(status.isHealthy()).isEqualTo(expected.equals("OK"));
  }

  @Test
  void readsBothFormsOfComposePs() {
    var expected =
        List.of(
            new ContainerState("a", "running", "healthy", Set.of(8080)),
            new ContainerState("b", "exited", "", Set.of()));
    String a =
        "{\"Service\":\"a\",\"State\":\"running\",\"Health\":\"healthy\",\"Publishers\":"
            + "[{\"PublishedPort\":8080},{\"PublishedPort\":0}]}";
    String b = "{\"Service\":\"b\",\"State\":\"exited\"}";

    assertThat(ProcessDockerCli.parseStates(a + "\n" + b + "\n")).isEqualTo(expected);
    assertThat(ProcessDockerCli.parseStates("[" + a + "," + b + "]")).isEqualTo(expected);
    assertThat(ProcessDockerCli.parseStates("")).isEmpty();
  }

  @Test
  void parsesUndefinedResultsAndNonsense() {
    assertThat(DmrParser.parse(new Result(0, SUCCESS.formatted("undefined"), "")))
        .isEqualTo(new DmrParser.Answer(true, null, null));
    assertThat(DmrParser.parse(new Result(1, "", "Failed to connect")))
        .isEqualTo(new DmrParser.Answer(false, null, "Failed to connect"));
  }
}
