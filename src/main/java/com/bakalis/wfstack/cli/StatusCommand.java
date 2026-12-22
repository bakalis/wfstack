package com.bakalis.wfstack.cli;

import com.bakalis.wfstack.docker.HealthChecker;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.ParentCommand;

@Command(name = "status", description = "Show the health of the running containers.")
final class StatusCommand implements Callable<Integer> {
  @ParentCommand WfstackCommand root;
  @Mixin ConfigOptions config;

  /** 0 when everything is deployed, 3 when not. */
  @Override
  public Integer call() {
    var stack = root.startedStack(config);
    var status = new HealthChecker(root.docker(), stack.project()).check(stack.plan());
    StatusTable.print(root.console(), stack.plan(), status);
    return status.isHealthy() ? 0 : 3;
  }
}
