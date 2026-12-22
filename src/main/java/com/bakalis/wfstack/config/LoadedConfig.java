package com.bakalis.wfstack.config;

import com.bakalis.wfstack.compat.Finding;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.function.UnaryOperator;

/** A config file with everything found wrong in it. The config is null if it cannot be used. */
public record LoadedConfig(
    Path file,
    StackConfig config,
    Environment environment,
    List<Finding> findings,
    UnaryOperator<String> locator) {

  /** "file:line:column" of a value, given its JSON pointer. */
  public String locate(String pointer) {
    return locator.apply(pointer);
  }

  public boolean hasErrors() {
    return findings.stream().anyMatch(Finding::isError);
  }

  /** The lock file sits next to the config and carries its name. */
  public Path lockFile() {
    String name = file.getFileName().toString().replaceFirst("\\.ya?ml$", "");
    return file.resolveSibling(name + ".lock");
  }

  /** The .env file next to the config, or null when there is none. */
  public Path envFile() {
    return envFile(file);
  }

  public static Path envFile(Path configFile) {
    Path file = configFile.toAbsolutePath().resolveSibling(".env");
    return Files.isRegularFile(file) ? file : null;
  }

  /**
   * Docker Compose project name: the config's folder, plus the file name unless it is the default.
   */
  public static String projectName(Path configFile) {
    Path folder = configFile.toAbsolutePath().normalize().getParent();
    String name = folder.getFileName() == null ? "root" : folder.getFileName().toString();
    String stack = configFile.getFileName().toString().replaceFirst("\\.ya?ml$", "");
    if (!stack.equals("wildfly-stack")) {
      name += "-" + stack;
    }
    return "wfstack-" + name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]+", "-");
  }
}
