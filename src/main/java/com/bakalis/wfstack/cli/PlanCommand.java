package com.bakalis.wfstack.cli;

import com.bakalis.wfstack.plan.ComponentPlan;
import com.bakalis.wfstack.plan.ContainerPlan;
import com.bakalis.wfstack.plan.ContainerPlan.DatasourcePlan;
import com.bakalis.wfstack.plan.ContainerPlan.DestinationPlan;
import com.bakalis.wfstack.util.Console;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.ParentCommand;

@Command(name = "plan", description = "Show which containers would run, without starting anything.")
final class PlanCommand implements Callable<Integer> {
  private static final List<String> HEADERS =
      List.of("CONTAINER", "SERVER", "IMAGE", "SERVICES", "PORTS", "DATASOURCES", "JMS", "MEMORY");

  @ParentCommand WfstackCommand root;
  @Mixin ConfigOptions config;

  @Override
  public Integer call() {
    var console = root.console();
    var docker = root.docker();
    var planned =
        new Pipeline(root, config).plan(root.loadUsableConfig(config), docker, false, false);
    List<ContainerPlan> containers = planned.plan().containers();
    List<List<List<String>>> rows = new ArrayList<>();
    containers.forEach(container -> rows.add(row(container)));
    console.table(HEADERS, rows);
    console.println("");
    containers.forEach(container -> details(console, container));
    planned.plan().components().forEach(component -> details(console, component));
    if (planned.plan().proxy() != null) {
      console.println("Proxy: " + planned.plan().proxy().image());
      StatusTable.printRoutes(console, planned.plan());
    }
    StatusTable.printConsoles(console, planned.plan());
    int memory =
        containers.stream().mapToInt(ContainerPlan::memoryMegabytes).sum()
            + planned.plan().components().stream()
                .filter(component -> component.memoryMegabytes() != null)
                .mapToInt(ComponentPlan::memoryMegabytes)
                .sum();
    console.println("Memory in total: " + memory + " MB");
    console.println("Local repository: " + planned.resolver().localRepository());
    String host = docker.hostPlatform();
    for (ContainerPlan container : containers) {
      if (!container.platform().equals(host)) {
        console.note(
            container.name()
                + " runs "
                + container.platform()
                + " emulated, which is slower. On"
                + " Apple Silicon, turn on Rosetta in Docker Desktop's settings.");
      }
    }
    return 0;
  }

  /** Names only: a value may be private. */
  private static void details(Console console, ContainerPlan container) {
    if (!container.variables().isEmpty()) {
      console.println(
          "Environment of "
              + container.name()
              + ": "
              + String.join(", ", container.variables().keySet()));
    }
    if (!container.networks().isEmpty()) {
      console.println(
          "Extra networks of " + container.name() + ": " + String.join(", ", container.networks()));
    }
    for (var module : container.modules()) {
      console.println("Module of " + container.name() + ": " + module.name());
    }
    for (var adapter : container.adapters()) {
      console.println(
          "Resource adapter of "
              + container.name()
              + ": "
              + adapter.name()
              + ", deployed as "
              + adapter.rar().name());
    }
    for (var mount : container.mounts()) {
      console.println(
          "Volume of "
              + container.name()
              + ": "
              + mount.target()
              + " from "
              + mount.source()
              + (mount.readOnly() ? " (read-only)" : ""));
    }
  }

  private static void details(Console console, ComponentPlan component) {
    console.println(
        "Component "
            + component.name()
            + ": "
            + component.image()
            + component.ports().stream()
                .map(port -> ", localhost:" + port.hostPort())
                .collect(Collectors.joining()));
  }

  private static List<List<String>> row(ContainerPlan container) {
    return List.of(
        List.of(container.name()),
        List.of("WildFly " + container.wildfly(), "Java " + container.java(), container.profile()),
        List.of(
            container.baseImage() + (container.selfBuiltBase() ? " (built here)" : ""),
            container.platform()),
        container.services().stream().map(s -> s.name() + " " + s.version()).toList(),
        List.of("http " + container.httpPort(), "management " + container.managementPort()),
        container.datasources().stream().map(PlanCommand::datasource).toList(),
        Stream.concat(container.queues().stream(), container.topics().stream())
            .map(DestinationPlan::name)
            .toList(),
        List.of(container.memoryMegabytes() + " MB"));
  }

  private static String datasource(DatasourcePlan datasource) {
    return datasource.name() + (datasource.xa() ? " (XA)" : "");
  }
}
