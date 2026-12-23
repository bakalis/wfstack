package com.bakalis.wfstack.docker;

import java.util.List;
import java.util.stream.Stream;

/** What is running, as found by the checks. The proxy's state is null when there is none. */
public record StackStatus(
    List<ComponentStatus> components, String proxy, List<ContainerStatus> containers) {
  static final String OK = "OK";

  /** The state is "running" when the server is up, else what is wrong with it. */
  public record ContainerStatus(
      String name,
      String state,
      List<DeploymentStatus> deployments,
      List<DatasourceStatus> datasources,
      List<DeploymentStatus> adapters) {
    public boolean isRunning() {
      return state.equals("running");
    }
  }

  /** The state is OK when the component runs and its ready command succeeds. */
  public record ComponentStatus(String name, String state) {}

  /** Of a service, or of a resource adapter. */
  public record DeploymentStatus(String service, String status) {}

  /** The failure is null when the connection test passed. */
  public record DatasourceStatus(String name, String failure) {}

  /** A failing datasource does not count: its database may simply be down. */
  public boolean isHealthy() {
    return (proxy == null || proxy.equals(OK))
        && components.stream().allMatch(component -> component.state().equals(OK))
        && containers.stream()
            .allMatch(container ->
                container.isRunning()
                    && Stream.concat(
                            container.deployments().stream(), container.adapters().stream())
                        .allMatch(d -> d.status().equals(OK)));
  }
}
