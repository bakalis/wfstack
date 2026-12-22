package com.bakalis.wfstack.plan;

import com.bakalis.wfstack.config.StackConfig;
import com.bakalis.wfstack.config.StackConfig.Component;
import java.nio.file.Path;
import java.util.List;

/**
 * What wfstack knows about one kind of component. A new kind needs an implementation, a case in
 * {@link #of} and its name in the JSON schema.
 */
public interface ComponentType {
  /** The port that other containers use, or null when there is none. */
  Integer port(Component component);

  /** What is wrong with the settings, beyond what the JSON schema can tell. */
  List<String> problems(Component component);

  /** Relative paths start at the config file's folder. */
  ComponentPlan plan(String name, Component component, StackConfig config, Path configFile);

  static ComponentType of(Component component) {
    return switch (component.type()) {
      case "container" -> new ContainerType();
      default -> throw new IllegalArgumentException(component.type());
    };
  }
}
