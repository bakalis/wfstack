package com.bakalis.wfstack.docker;

import java.util.List;

/** What is running, as found by the checks. */
public record StackStatus(List<ComponentStatus> components, List<ContainerStatus> containers) {
  static final String OK = "OK";

  /** The state is "running" when the server is up, else what is wrong with it. */
  public record ContainerStatus(
      String name,
      String state,
      List<DeploymentStatus> deployments,
      List<DatasourceStatus> datasources) {
    public boolean isRunning() {
      return state.equals("running");
    }
  }

  /** The state is OK when the component runs and its ready command succeeds. */
  public record ComponentStatus(String name, String state) {}

  public record DeploymentStatus(String service, String status) {}

  /** The failure is null when the connection test passed. */
  public record DatasourceStatus(String name, String failure) {}

  /** A failing datasource does not count: its database may simply be down. */
  public boolean isHealthy() {
    return components.stream().allMatch(component -> component.state().equals(OK))
        && containers.stream()
            .allMatch(container ->
                container.isRunning()
                    && container.deployments().stream().allMatch(d -> d.status().equals(OK)));
  }
}
