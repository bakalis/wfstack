package com.bakalis.wfstack.cli;

import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

@Command(name = "down", description = "Stop and remove the containers.")
final class DownCommand implements Callable<Integer> {
  @ParentCommand WfstackCommand root;
  @Mixin ConfigOptions config;

  @Option(names = "--volumes", description = "Also remove volumes")
  boolean volumes;

  @Override
  public Integer call() {
    root.docker().composeDown(root.startedStack(config).project(), volumes);
    return 0;
  }
}
