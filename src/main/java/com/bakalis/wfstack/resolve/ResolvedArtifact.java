package com.bakalis.wfstack.resolve;

import java.nio.file.Path;

/** An artifact on disk. The source is "local" or "nexus:" plus the repository URL. */
public record ResolvedArtifact(
    Coordinates coordinates, String requestedVersion, Path file, String source, String sha256) {
  static final String LOCAL = "local";
  static final String NEXUS = "nexus:";
}
