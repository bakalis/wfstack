package com.bakalis.wfstack.plan;

import com.bakalis.wfstack.config.Mount;
import com.bakalis.wfstack.config.StackConfig;
import com.bakalis.wfstack.config.StackConfig.Component;
import com.bakalis.wfstack.plan.ComponentPlan.PortPlan;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Any image, run as the config says. */
final class ContainerType implements ComponentType {
  private static final int LAST_PORT = 65535;

  @Override
  public Integer port(Component component) {
    return component.port();
  }

  @Override
  public List<String> problems(Component component) {
    List<String> problems = new ArrayList<>();
    if (component.image() == null) {
      problems.add("a component of type container needs an image");
    }
    for (String published : component.publish()) {
      PortPlan ports = ports(published);
      if (ports.hostPort() > LAST_PORT || ports.containerPort() > LAST_PORT) {
        problems.add("publish: " + published + " is not a pair of ports");
      }
    }
    return problems;
  }

  @Override
  public ComponentPlan plan(String name, Component component, StackConfig config, Path configFile) {
    return new ComponentPlan(
        name,
        component.image(),
        component.platform(),
        component.publish().stream().map(ContainerType::ports).toList(),
        component.environment(),
        component.volumes().stream()
            .map(volume -> Planner.mount(Mount.parse(volume), configFile))
            .toList(),
        component.command(),
        component.ready(),
        config.startupTimeout(),
        component.memoryLimit() == null ? null : Planner.megabytes(component.memoryLimit()));
  }

  private static PortPlan ports(String published) {
    String[] ports = published.split(":");
    return new PortPlan(Integer.parseInt(ports[0]), Integer.parseInt(ports[1]));
  }
}
