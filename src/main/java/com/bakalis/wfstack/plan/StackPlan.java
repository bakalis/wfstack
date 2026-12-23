package com.bakalis.wfstack.plan;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Everything the generated files are made from. Values keep their ${env:NAME} references. The proxy
 * is null when there is none.
 */
public record StackPlan(
    String projectName,
    List<ResourcePlan> networks,
    List<ResourcePlan> volumes,
    List<ComponentPlan> components,
    ProxyPlan proxy,
    List<ContainerPlan> containers) {

  public StackPlan {
    // A plan.json from before there were components.
    components = Objects.requireNonNullElse(components, List.of());
  }

  /** A Docker network or volume. The name is null when Compose may choose it. */
  public record ResourcePlan(String key, String name, boolean external) {}

  public StackPlan withContainers(List<ContainerPlan> replacement) {
    return new StackPlan(projectName, networks, volumes, components, proxy, replacement);
  }

  /** For checking one server by itself. */
  public StackPlan only(ContainerPlan container) {
    return new StackPlan(projectName, networks, volumes, List.of(), null, List.of(container));
  }

  /** Where the proxy sends requests. Check C15 has made sure that every path is there once. */
  public List<ProxyPlan.Route> routes() {
    return containers.stream()
        .flatMap(container ->
            container.services().stream()
                .flatMap(service ->
                    service.contextRoots().stream()
                        .map(root -> new ProxyPlan.Route(root, container.name(), service.name()))))
        .sorted(Comparator.comparing(ProxyPlan.Route::path))
        .toList();
  }
}
