package com.bakalis.wfstack.cli;

import com.bakalis.wfstack.plan.ComponentPlan;
import com.bakalis.wfstack.plan.ContainerPlan;
import com.bakalis.wfstack.plan.ProxyPlan;
import com.bakalis.wfstack.plan.StackPlan;
import com.bakalis.wfstack.util.WfstackException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.stream.Stream;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

/** Unlike the other commands, -f means --follow here, so --file has no short form. */
@Command(
    name = "logs",
    description = "Show the log of a service, component, container or the proxy.")
final class LogsCommand implements Callable<Integer> {
  @ParentCommand WfstackCommand root;

  @Option(
      names = "--file",
      paramLabel = "<path>",
      defaultValue = "wildfly-stack.yaml",
      description = "Config file (default: ./wildfly-stack.yaml)")
  Path file;

  @Option(
      names = "--work-dir",
      paramLabel = "<path>",
      defaultValue = ".wfstack",
      description = "Folder for generated files and the cache (default: ./.wfstack)")
  Path workDir;

  @Option(
      names = {"-f", "--follow"},
      description = "Keep printing new lines")
  boolean follow;

  @Parameters(paramLabel = "<name>", description = "Service, component or container")
  String target;

  @Override
  public Integer call() {
    var options = new ConfigOptions();
    options.file = file;
    options.workDir = workDir;
    var stack = root.startedStack(options);
    root.docker().composeLogs(stack.project(), container(stack.plan()), follow);
    return 0;
  }

  /** Services on one runtime share a container, and so a log. */
  private String container(StackPlan plan) {
    for (ContainerPlan container : plan.containers()) {
      if (names(container).anyMatch(target::equals)) {
        return container.name();
      }
    }
    List<String> components =
        Stream.concat(
                plan.components().stream().map(ComponentPlan::name),
                Stream.ofNullable(plan.proxy()).map(proxy -> ProxyPlan.NAME))
            .toList();
    if (components.contains(target)) {
      return target;
    }
    List<String> known =
        Stream.concat(plan.containers().stream().flatMap(LogsCommand::names), components.stream())
            .toList();
    throw new WfstackException(
        "No service, component or container named '"
            + target
            + "'; there is "
            + String.join(", ", known));
  }

  private static Stream<String> names(ContainerPlan container) {
    return Stream.concat(
        Stream.of(container.name()),
        container.services().stream().map(ContainerPlan.ServicePlan::name));
  }
}
