package com.bakalis.wfstack.plan;

import java.util.List;
import java.util.Objects;

/** Everything the generated files are made from. Values keep their ${env:NAME} references. */
public record StackPlan(
    String projectName,
    List<ResourcePlan> networks,
    List<ResourcePlan> volumes,
    List<ComponentPlan> components,
    List<ContainerPlan> containers) {

  public StackPlan {
    // A plan.json from before there were components.
    components = Objects.requireNonNullElse(components, List.of());
  }

  /** A Docker network or volume. The name is null when Compose may choose it. */
  public record ResourcePlan(String key, String name, boolean external) {}

  public StackPlan withContainers(List<ContainerPlan> replacement) {
    return new StackPlan(projectName, networks, volumes, components, replacement);
  }

  /** For checking one server by itself. */
  public StackPlan only(ContainerPlan container) {
    return new StackPlan(projectName, networks, volumes, List.of(), List.of(container));
  }
}
