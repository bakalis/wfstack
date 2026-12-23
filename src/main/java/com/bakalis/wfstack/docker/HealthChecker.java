package com.bakalis.wfstack.docker;

import com.bakalis.wfstack.docker.DockerCli.ContainerState;
import com.bakalis.wfstack.docker.DockerCli.Project;
import com.bakalis.wfstack.docker.StackStatus.ComponentStatus;
import com.bakalis.wfstack.docker.StackStatus.ContainerStatus;
import com.bakalis.wfstack.docker.StackStatus.DatasourceStatus;
import com.bakalis.wfstack.docker.StackStatus.DeploymentStatus;
import com.bakalis.wfstack.plan.ComponentPlan;
import com.bakalis.wfstack.plan.ContainerPlan;
import com.bakalis.wfstack.plan.ProxyPlan;
import com.bakalis.wfstack.plan.StackPlan;
import com.bakalis.wfstack.util.WfstackException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Waits for the servers and checks what is deployed on them. */
public final class HealthChecker {
  private static final Duration PAUSE = Duration.ofSeconds(2);

  private final DockerCli docker;
  private final Project project;

  public HealthChecker(DockerCli docker, Project project) {
    this.docker = docker;
    this.project = project;
  }

  /**
   * Returns when every container is healthy, when one can no longer become healthy, or when the
   * time is up. The checks afterwards tell which it was.
   */
  public void waitUntilStarted(StackPlan plan, Duration timeout) {
    long end = System.nanoTime() + timeout.toNanos();
    while (!isSettled(plan) && System.nanoTime() < end) {
      try {
        Thread.sleep(PAUSE);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new WfstackException("Interrupted while waiting for the containers", e);
      }
    }
  }

  private boolean isSettled(StackPlan plan) {
    Map<String, ContainerState> states = states();
    boolean allStarted = true;
    for (ContainerPlan container : plan.containers()) {
      ContainerState state = states.get(container.name());
      if (state == null || !state.isRunning() || state.health().equals("unhealthy")) {
        return true;
      }
      // Healthy means the CLI answers, which it already does while the server is still starting.
      allStarted =
          allStarted
              && state.health().equals("healthy")
              && !"starting".equals(serverState(container.name()));
    }
    return allStarted;
  }

  public StackStatus check(StackPlan plan) {
    Map<String, ContainerState> states = states();
    return new StackStatus(
        plan.components().stream()
            .map(c -> new ComponentStatus(c.name(), state(c, states.get(c.name()))))
            .toList(),
        plan.proxy() == null ? null : proxyState(states.get(ProxyPlan.NAME)),
        plan.containers().stream().map(c -> check(c, states.get(c.name()))).toList());
  }

  private static String proxyState(ContainerState state) {
    if (state == null) {
      return "not created";
    }
    return state.isRunning() ? StackStatus.OK : state.state();
  }

  private static String state(ComponentPlan component, ContainerState state) {
    if (state == null) {
      return "not created";
    }
    if (!state.isRunning()) {
      return state.state();
    }
    return component.ready().isEmpty() || state.health().equals("healthy")
        ? StackStatus.OK
        : state.health();
  }

  private Map<String, ContainerState> states() {
    return docker.containers(project).stream()
        .collect(Collectors.toMap(ContainerState::name, Function.identity()));
  }

  private ContainerStatus check(ContainerPlan container, ContainerState state) {
    String server =
        state == null
            ? "not created"
            : state.isRunning() ? serverState(container.name()) : state.state();
    List<DeploymentStatus> deployments = new ArrayList<>();
    List<DatasourceStatus> datasources = new ArrayList<>();
    List<DeploymentStatus> adapters = new ArrayList<>();
    if (server.equals("running")) {
      for (var service : container.services()) {
        deployments.add(
            new DeploymentStatus(service.name(), deployment(container, service.earName())));
      }
      for (var adapter : container.adapters()) {
        adapters.add(
            new DeploymentStatus(adapter.name(), deployment(container, adapter.rar().name())));
      }
      for (var datasource : container.datasources()) {
        var answer =
            ask(
                container,
                "/subsystem=datasources/"
                    + (datasource.xa() ? "xa-data-source" : "data-source")
                    + "="
                    + quoted(datasource.name())
                    + ":test-connection-in-pool");
        datasources.add(new DatasourceStatus(datasource.name(), answer.failure()));
      }
    }
    return new ContainerStatus(container.name(), server, deployments, datasources, adapters);
  }

  private String deployment(ContainerPlan container, String file) {
    var answer = ask(container, "/deployment=" + quoted(file) + ":read-attribute(name=status)");
    // A deployment that failed at startup is removed, so it cannot be asked.
    return answer.success() ? answer.result() : "FAILED";
  }

  /** Only when needed, because double quotes in arguments get lost on Windows. */
  private static String quoted(String name) {
    return name.matches("[A-Za-z0-9._-]+") ? name : '"' + name + '"';
  }

  private String serverState(String container) {
    var answer =
        DmrParser.parse(docker.jbossCli(project, container, ":read-attribute(name=server-state)"));
    return answer.success() ? answer.result() : "not responding";
  }

  private DmrParser.Answer ask(ContainerPlan container, String command) {
    return DmrParser.parse(docker.jbossCli(project, container.name(), command));
  }
}
