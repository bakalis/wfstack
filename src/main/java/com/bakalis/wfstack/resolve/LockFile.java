package com.bakalis.wfstack.resolve;

import com.bakalis.wfstack.util.WfstackException;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * What was resolved, for a later run to repeat exactly. Services have their name as the key; other
 * keys have a colon, such as "driver:oracle" and "jar:com.acme:login:1.4".
 */
public record LockFile(String generatedAt, SortedMap<String, Entry> artifacts) {
  static final String DRIVER_PREFIX = "driver:";
  private static final int FORMAT_VERSION = 1;
  private static final ObjectMapper JSON = new ObjectMapper();

  /** The requested version is null for "latest", and is only recorded for services. */
  public record Entry(String coordinates, String requestedVersion, String source, String sha256) {}

  static LockFile of(ResolvedStack stack, Instant now) {
    var artifacts = new TreeMap<String, Entry>();
    stack.services().forEach((name, a) -> artifacts.put(name, entry(a, a.requestedVersion())));
    stack.drivers().forEach((name, a) -> artifacts.put(DRIVER_PREFIX + name, entry(a, null)));
    stack
        .libraries()
        .forEach((key, a) -> {
          var entry = a.coordinates() == null ? file(key, a) : entry(a, null);
          artifacts.put(key, entry);
        });
    return new LockFile(now.truncatedTo(ChronoUnit.SECONDS).toString(), artifacts);
  }

  /** A path from the config, as written there. */
  private static Entry file(String key, ResolvedArtifact artifact) {
    return new Entry(
        key.substring(key.indexOf(':') + 1), null, artifact.source(), artifact.sha256());
  }

  private static Entry entry(ResolvedArtifact artifact, String requestedVersion) {
    return new Entry(
        artifact.coordinates().toString(), requestedVersion, artifact.source(), artifact.sha256());
  }

  /** The same, except for one service. */
  public LockFile with(String service, ResolvedArtifact artifact) {
    var changed = new TreeMap<>(artifacts);
    changed.put(service, entry(artifact, artifact.requestedVersion()));
    return new LockFile(Instant.now().truncatedTo(ChronoUnit.SECONDS).toString(), changed);
  }

  public static LockFile read(Path file) {
    try {
      JsonNode root = JSON.readTree(file.toFile());
      if (root.path("formatVersion").asInt() != FORMAT_VERSION) {
        throw new WfstackException(file + " is not a lock file of format " + FORMAT_VERSION);
      }
      var artifacts = new TreeMap<String, Entry>();
      for (var field : root.path("artifacts").properties()) {
        artifacts.put(field.getKey(), JSON.treeToValue(field.getValue(), Entry.class));
      }
      return new LockFile(root.path("generatedAt").asText(), artifacts);
    } catch (IOException e) {
      throw new WfstackException("Cannot read lock file " + file + ": " + e.getMessage(), e);
    }
  }

  /** Writes the file unless it already lists the same artifacts, so unchanged runs show no diff. */
  public boolean writeIfChanged(Path file) {
    if (Files.isRegularFile(file) && read(file).artifacts().equals(artifacts)) {
      return false;
    }
    var root = JSON.createObjectNode();
    root.put("formatVersion", FORMAT_VERSION).put("generatedAt", generatedAt);
    var list = root.putObject("artifacts");
    artifacts.forEach((name, entry) -> {
      var node = list.putObject(name).put("coordinates", entry.coordinates());
      if (!name.contains(":")) {
        node.put("requestedVersion", entry.requestedVersion());
      }
      node.put("source", entry.source()).put("sha256", entry.sha256());
    });
    var indenter = new DefaultIndenter("  ", "\n");
    var printer = new DefaultPrettyPrinter().withObjectIndenter(indenter);
    try {
      Files.writeString(file, JSON.writer(printer).writeValueAsString(root) + "\n");
    } catch (IOException e) {
      throw new WfstackException("Cannot write " + file + ": " + e.getMessage(), e);
    }
    return true;
  }
}
