package com.bakalis.wfstack.cli;

import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.ParentCommand;

@Command(name = "generate", description = "Write the Dockerfiles, CLI scripts and compose file.")
final class GenerateCommand implements Callable<Integer> {
  @ParentCommand WfstackCommand root;
  @Mixin ConfigOptions config;

  @Override
  public Integer call() {
    var loaded = root.loadConfigForGeneration(config);
    var layout = new Pipeline(root, config).generate(loaded, root.docker(), false, false);
    root.console().println("Wrote " + layout.composeFile().getParent());
    return 0;
  }
}
