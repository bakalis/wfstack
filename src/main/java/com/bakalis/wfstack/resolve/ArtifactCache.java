package com.bakalis.wfstack.resolve;

import com.bakalis.wfstack.util.Hashing;
import com.bakalis.wfstack.util.WfstackException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.Optional;
import java.util.regex.Pattern;
import org.apache.maven.artifact.versioning.ComparableVersion;

/** Downloads in the work folder. A small file next to each one records its origin and checksum. */
final class ArtifactCache {
  record Origin(String repository, String sha256) {}

  record Entry(Path file, Origin origin) {}

  private static final String ORIGIN_SUFFIX = ".origin.json";

  private final Path root;
  private final ObjectMapper json = new ObjectMapper();

  ArtifactCache(Path root) {
    this.root = root;
  }

  /** The cached file, or empty when it is missing or no longer matches its checksum. */
  Optional<Entry> find(Coordinates artifact, String fileName) {
    Path file = folder(artifact).resolve(fileName);
    Path originFile = file.resolveSibling(fileName + ORIGIN_SUFFIX);
    if (!Files.isRegularFile(file) || !Files.isRegularFile(originFile)) {
      return Optional.empty();
    }
    try {
      Origin origin = json.readValue(originFile.toFile(), Origin.class);
      return Hashing.sha256(file).equals(origin.sha256())
          ? Optional.of(new Entry(file, origin))
          : Optional.empty();
    } catch (IOException e) {
      return Optional.empty();
    }
  }

  /** The newest cached build of a snapshot, for when Nexus cannot be asked. */
  Optional<Entry> findNewestSnapshot(Coordinates artifact) {
    Path folder = folder(artifact);
    if (!Files.isDirectory(folder)) {
      return Optional.empty();
    }
    String base = artifact.version().replaceFirst("SNAPSHOT$", "");
    String[] around = artifact.fileName("\n").split("\n");
    var name =
        Pattern.compile(
            Pattern.quote(around[0] + base)
                + "(?:SNAPSHOT|\\d{8}\\.\\d{6}-\\d+)"
                + Pattern.quote(around[1]));
    try (var files = Files.list(folder)) {
      return files
          .map(file -> file.getFileName().toString())
          .filter(file -> name.matcher(file).matches())
          .sorted(Comparator.comparing(ComparableVersion::new).reversed())
          .flatMap(file -> find(artifact, file).stream())
          .findFirst();
    } catch (IOException e) {
      throw new WfstackException("Cannot read " + folder + ": " + e.getMessage(), e);
    }
  }

  /** An empty file to download into, on the same disk as the cache. */
  Path newTemporaryFile(Coordinates artifact) {
    try {
      return Files.createTempFile(Files.createDirectories(folder(artifact)), "download-", ".tmp");
    } catch (IOException e) {
      throw new WfstackException("Cannot write to " + folder(artifact) + ": " + e.getMessage(), e);
    }
  }

  Entry store(Coordinates artifact, String fileName, Path temporary, String repository) {
    Path file = folder(artifact).resolve(fileName);
    var origin = new Origin(repository, Hashing.sha256(temporary));
    try {
      Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
      json.writeValue(file.resolveSibling(fileName + ORIGIN_SUFFIX).toFile(), origin);
    } catch (IOException e) {
      throw new WfstackException("Cannot write " + file + ": " + e.getMessage(), e);
    }
    return new Entry(file, origin);
  }

  private Path folder(Coordinates artifact) {
    return root.resolve(artifact.versionFolder());
  }
}
