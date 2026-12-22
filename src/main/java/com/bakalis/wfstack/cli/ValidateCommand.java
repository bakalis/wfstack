package com.bakalis.wfstack.cli;

import com.bakalis.wfstack.compat.Finding;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.ParentCommand;

@Command(name = "validate", description = "Check the config file without downloading anything.")
final class ValidateCommand implements Callable<Integer> {
  @ParentCommand WfstackCommand root;
  @Mixin ConfigOptions config;

  /** 0 when clean, 2 with warnings only, 1 with errors. */
  @Override
  public Integer call() {
    var loaded = root.loadConfig(config);
    root.print(loaded.findings());
    if (loaded.hasErrors()) {
      return 1;
    }
    var checks = new Pipeline(root, config).checkWithoutDownloads(loaded);
    root.print(checks);
    if (checks.stream().anyMatch(Finding::isError)) {
      return 1;
    }
    if (!loaded.findings().isEmpty() || !checks.isEmpty()) {
      return 2;
    }
    root.console().println(config.file + " is valid");
    return 0;
  }
}
