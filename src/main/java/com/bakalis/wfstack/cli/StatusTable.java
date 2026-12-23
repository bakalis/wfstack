package com.bakalis.wfstack.cli;

import com.bakalis.wfstack.docker.StackStatus;
import com.bakalis.wfstack.docker.StackStatus.ContainerStatus;
import com.bakalis.wfstack.docker.StackStatus.DatasourceStatus;
import com.bakalis.wfstack.docker.StackStatus.DeploymentStatus;
import com.bakalis.wfstack.plan.ContainerPlan;
import com.bakalis.wfstack.plan.StackPlan;
import com.bakalis.wfstack.util.Console;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/** Prints one row per service, and the reasons for what failed. */
final class StatusTable {
  private static final List<String> HEADERS =
      List.of("CONTAINER", "SERVICE", "VERSION", "SOURCE", "DEPLOYMENT", "DATASOURCES", "URL");

  private StatusTable() {}

  static void print(Console console, StackPlan plan, StackStatus status) {
    List<List<List<String>>> rows = new ArrayList<>();
    for (int i = 0; i < plan.containers().size(); i++) {
      ContainerPlan container = plan.containers().get(i);
      ContainerStatus actual = status.containers().get(i);
      List<String> datasources =
          actual.datasources().stream()
              .map(ds -> ds.name() + (ds.failure() == null ? " ok" : " FAIL"))
              .toList();
      for (int s = 0; s < container.services().size(); s++) {
        var service = container.services().get(s);
        rows.add(
            List.of(
                List.of(container.name()),
                List.of(service.name()),
                List.of(service.version()),
                List.of(service.source().startsWith("nexus:") ? "nexus" : service.source()),
                List.of(deployment(actual, s)),
                // They belong to the container, so they are listed once.
                s == 0 ? datasources : List.of(),
                service.contextRoots().stream()
                    .map(root -> "http://localhost:" + container.httpPort() + root)
                    .toList()));
      }
    }
    console.table(HEADERS, rows);
    for (ContainerStatus container : status.containers()) {
      container
          .adapters()
          .forEach(adapter ->
              console.println(
                  "Resource adapter "
                      + adapter.service()
                      + " in "
                      + container.name()
                      + ": "
                      + adapter.status()));
    }
    for (int i = 0; i < plan.components().size(); i++) {
      var component = plan.components().get(i);
      console.println(
          "Component "
              + component.name()
              + ": "
              + status.components().get(i).state()
              + component.ports().stream()
                  .map(port -> ", localhost:" + port.hostPort())
                  .collect(Collectors.joining()));
    }
    if (plan.proxy() != null) {
      console.println("Proxy: " + status.proxy());
      printRoutes(console, plan);
    }
    printConsoles(console, plan);
    for (ContainerStatus container : status.containers()) {
      for (DatasourceStatus datasource : container.datasources()) {
        if (datasource.failure() != null) {
          console.warn(datasource.name() + " cannot connect: " + datasource.failure());
        }
      }
    }
  }

  /** The address of each service behind the proxy. */
  static void printRoutes(Console console, StackPlan plan) {
    for (var route : plan.routes()) {
      console.println(
          "  "
              + plan.proxy().url(route.path())
              + " goes to "
              + route.service()
              + " on "
              + route.container());
    }
  }

  /** Admin consoles, when there is a user to log in with, and debug ports. */
  static void printConsoles(Console console, StackPlan plan) {
    for (ContainerPlan container : plan.containers()) {
      if (container.consoleUser() != null) {
        console.println(
            "Admin console of "
                + container.name()
                + ": http://localhost:"
                + container.managementPort()
                + "/console");
      }
      if (container.debugPort() != null) {
        console.println("Debugger port of " + container.name() + ": " + container.debugPort());
      }
    }
  }

  private static String deployment(ContainerStatus container, int service) {
    List<DeploymentStatus> deployments = container.deployments();
    return service < deployments.size()
        ? deployments.get(service).status()
        : "server " + container.state();
  }
}
