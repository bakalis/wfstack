package com.bakalis.wfstack.resolve;

import java.util.regex.Pattern;

/** Maven coordinates. The classifier may be null; the version is null for "latest release". */
public record Coordinates(
    String groupId, String artifactId, String classifier, String extension, String version) {
  private static final Pattern SAFE_VERSION = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9_.+-]*");

  /** From groupId:artifactId[:classifier] and a version that may be null. */
  static Coordinates ear(String artifact, String version) {
    String[] parts = artifact.split(":");
    return new Coordinates(parts[0], parts[1], parts.length > 2 ? parts[2] : null, "ear", version);
  }

  /** From groupId:artifactId:version. */
  static Coordinates jar(String gav) {
    String[] parts = gav.split(":");
    return new Coordinates(parts[0], parts[1], null, "jar", parts[2]);
  }

  /** Versions become part of file paths, so those from a server are checked first. */
  static boolean isSafeVersion(String version) {
    return SAFE_VERSION.matcher(version).matches();
  }

  Coordinates withVersion(String newVersion) {
    return new Coordinates(groupId, artifactId, classifier, extension, newVersion);
  }

  boolean isSnapshot() {
    return version.endsWith("-SNAPSHOT");
  }

  /** Repository folder of the artifact, with / on every OS. */
  String artifactFolder() {
    return groupId.replace('.', '/') + "/" + artifactId;
  }

  String versionFolder() {
    return artifactFolder() + "/" + version;
  }

  String fileName() {
    return fileName(version);
  }

  String fileName(String fileVersion) {
    String suffix = classifier == null ? "" : "-" + classifier;
    return artifactId + "-" + fileVersion + suffix + "." + extension;
  }

  /** groupId:artifactId:extension[:classifier][:version], as Maven writes it. */
  @Override
  public String toString() {
    return groupId
        + ":"
        + artifactId
        + ":"
        + extension
        + (classifier == null ? "" : ":" + classifier)
        + (version == null ? "" : ":" + version);
  }
}
