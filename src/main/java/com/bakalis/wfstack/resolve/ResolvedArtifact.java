package com.bakalis.wfstack.resolve;

import java.nio.file.Path;

/**
 * An artifact on disk. The source is "local", "nexus:" plus the repository URL, or "file" for a
 * path in the config, which has no coordinates.
 */
public record ResolvedArtifact(
    Coordinates coordinates, String requestedVersion, Path file, String source, String sha256) {
  static final String LOCAL = "local";
  static final String NEXUS = "nexus:";
  static final String FILE = "file";

  public String fileName() {
    return file.getFileName().toString();
  }
}
