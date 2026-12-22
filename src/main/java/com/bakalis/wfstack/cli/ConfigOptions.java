package com.bakalis.wfstack.cli;

import java.nio.file.Path;
import picocli.CommandLine.Option;

/** Where the config file and the working folder are. */
class ConfigOptions {
  @Option(
      names = {"-f", "--file"},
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
}
