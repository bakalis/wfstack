package com.bakalis.wfstack.resolve;

import com.bakalis.wfstack.util.Console;
import com.bakalis.wfstack.util.Hashing;
import com.bakalis.wfstack.util.WfstackException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.apache.maven.artifact.versioning.ComparableVersion;

/** Finds one artifact: local repository first, then the cache, then Nexus. */
final class ArtifactResolver {
  /** With this many versions without a file, the artifact or its type is probably wrong. */
  private static final int MAX_SKIPPED = 10;

  private final Path localRepository;
  private final ArtifactCache cache;
  private final NexusClient nexus;
  private final List<Pattern> excludeVersions;
  private final boolean offline;
  private final Console console;

  ArtifactResolver(
      Path localRepository,
      ArtifactCache cache,
      NexusClient nexus,
      List<Pattern> excludeVersions,
      boolean offline,
      Console console) {
    this.localRepository = localRepository;
    this.cache = cache;
    this.nexus = nexus;
    this.excludeVersions = List.copyOf(excludeVersions);
    this.offline = offline;
    this.console = console;
  }

  /** The locked entry is null unless exactly the lock file's artifact is wanted. */
  ResolvedArtifact resolve(Coordinates requested, LockFile.Entry locked) {
    if (locked == null && requested.version() == null) {
      return latestRelease(requested);
    }
    Coordinates artifact =
        locked == null ? requested : requested.withVersion(lockedVersion(requested, locked));
    ResolvedArtifact found = locate(artifact, requested.version());
    if (locked != null && !found.sha256().equals(locked.sha256())) {
      throw new WfstackException(
          artifact
              + " differs from the lock file: "
              + found.file()
              + " has sha256 "
              + found.sha256()
              + ", expected "
              + locked.sha256());
    }
    return found;
  }

  private static String lockedVersion(Coordinates requested, LockFile.Entry locked) {
    String prefix = requested.withVersion(null) + ":";
    String version =
        locked.coordinates().startsWith(prefix)
            ? locked.coordinates().substring(prefix.length())
            : "";
    boolean matchesConfig = requested.version() == null || requested.version().equals(version);
    if (!Coordinates.isSafeVersion(version) || !matchesConfig) {
      throw new WfstackException(
          "The config asks for "
              + requested
              + " but the lock file has "
              + locked.coordinates()
              + "; run `wfstack resolve` to update it");
    }
    return version;
  }

  private ResolvedArtifact locate(Coordinates artifact, String requestedVersion) {
    List<String> tried = new ArrayList<>();
    return find(artifact, requestedVersion, tried)
        .orElseThrow(() ->
            new WfstackException(
                artifact + " was not found. Tried:\n  " + String.join("\n  ", tried)));
  }

  /** Empty when no repository has the file; the places are then added to the list. */
  private Optional<ResolvedArtifact> find(
      Coordinates artifact, String requestedVersion, List<String> tried) {
    Path local = localRepository.resolve(artifact.versionFolder()).resolve(artifact.fileName());
    if (Files.isRegularFile(local)) {
      return Optional.of(
          new ResolvedArtifact(
              artifact, requestedVersion, local, ResolvedArtifact.LOCAL, Hashing.sha256(local)));
    }
    tried.add(local.toString());
    var found = offline ? Optional.of(fromCache(artifact)) : fromNexus(artifact, tried);
    return found.map(entry ->
        new ResolvedArtifact(
            artifact,
            requestedVersion,
            entry.file(),
            ResolvedArtifact.NEXUS + entry.origin().repository(),
            entry.origin().sha256()));
  }

  private ArtifactCache.Entry fromCache(Coordinates artifact) {
    Optional<ArtifactCache.Entry> cached =
        artifact.isSnapshot()
            ? cache.findNewestSnapshot(artifact)
            : cache.find(artifact, artifact.fileName());
    return cached.orElseThrow(() ->
        new WfstackException(
            artifact + " is not in the local repository or the cache, and --offline is set"));
  }

  private Optional<ArtifactCache.Entry> fromNexus(Coordinates artifact, List<String> tried) {
    if (!artifact.isSnapshot()) {
      var cached = cache.find(artifact, artifact.fileName());
      // A repository that was removed from the config must not keep supplying artifacts.
      if (cached.isPresent() && nexus.repositories().contains(cached.get().origin().repository())) {
        return cached;
      }
    }
    for (String repository : nexus.repositories()) {
      String fileName =
          artifact.isSnapshot() ? snapshotFileName(repository, artifact) : artifact.fileName();
      if (artifact.isSnapshot()) {
        var cached = cache.find(artifact, fileName);
        if (!fileName.equals(artifact.fileName())
            && cached.isPresent()
            && cached.get().origin().repository().equals(repository)) {
          return cached;
        }
      }
      var downloaded = download(repository, artifact, fileName);
      if (downloaded.isPresent()) {
        return downloaded;
      }
      tried.add(repository + artifact.versionFolder() + "/" + fileName);
    }
    return Optional.empty();
  }

  private String snapshotFileName(String repository, Coordinates artifact) {
    String path = artifact.versionFolder() + "/maven-metadata.xml";
    return nexus
        .fetch(repository, path)
        .map(xml -> new MavenMetadata(xml, repository + path).snapshotVersion(artifact))
        .map(artifact::fileName)
        .orElse(artifact.fileName());
  }

  /**
   * Resolves an artifact whose download address does not follow the repository layout. The second
   * checksum address is asked when there is none next to the file; it may be null.
   */
  ResolvedArtifact resolveFromUrl(Coordinates artifact, String url, String otherChecksumUrl) {
    Path local = localRepository.resolve(artifact.versionFolder()).resolve(artifact.fileName());
    if (Files.isRegularFile(local)) {
      return new ResolvedArtifact(
          artifact, artifact.version(), local, ResolvedArtifact.LOCAL, Hashing.sha256(local));
    }
    var cached = cache.find(artifact, artifact.fileName());
    if (cached.isEmpty()) {
      if (offline) {
        throw new WfstackException(
            artifact + " is not in the local repository or the cache, and --offline is set");
      }
      console.note("downloading " + url);
      cached = download("", url, artifact, artifact.fileName(), otherChecksumUrl);
    }
    var entry =
        cached.orElseThrow(() -> new WfstackException(artifact + " was not found at " + url));
    return new ResolvedArtifact(
        artifact, artifact.version(), entry.file(), url, entry.origin().sha256());
  }

  private Optional<ArtifactCache.Entry> download(
      String repository, Coordinates artifact, String fileName) {
    String path = artifact.versionFolder() + "/" + fileName;
    return download(repository, path, artifact, fileName, null);
  }

  private Optional<ArtifactCache.Entry> download(
      String repository,
      String path,
      Coordinates artifact,
      String fileName,
      String otherChecksumUrl) {
    Path temporary = cache.newTemporaryFile(artifact);
    try {
      if (!nexus.download(repository, path, temporary)) {
        return Optional.empty();
      }
      verify(repository, path, otherChecksumUrl, temporary);
      String origin = repository.isEmpty() ? path : repository;
      return Optional.of(cache.store(artifact, fileName, temporary, origin));
    } finally {
      try {
        Files.deleteIfExists(temporary);
      } catch (IOException e) {
        console.verbose("Cannot delete " + temporary + ": " + e.getMessage());
      }
    }
  }

  private void verify(String repository, String path, String otherChecksumUrl, Path file) {
    var published = nexus.fetch(repository, path + ".sha1");
    if (published.isEmpty() && otherChecksumUrl != null) {
      try {
        published = nexus.fetch("", otherChecksumUrl);
      } catch (WfstackException e) {
        console.verbose(e.getMessage());
      }
    }
    if (published.isEmpty()) {
      console.warn("no .sha1 file for " + repository + path + "; the download was not verified");
      return;
    }
    // Some tools write "<hash>  <file name>".
    String expected = new String(published.get(), StandardCharsets.UTF_8).strip().split("\\s+")[0];
    String actual = Hashing.sha1(file);
    if (!actual.equalsIgnoreCase(expected)) {
      throw new WfstackException(
          "Checksum mismatch for "
              + repository
              + path
              + ": got "
              + actual
              + ", expected "
              + expected);
    }
  }

  /** The highest release that has a file: metadata may list versions without one. */
  private ResolvedArtifact latestRelease(Coordinates artifact) {
    if (offline) {
      throw new WfstackException(
          artifact + " has no version, so the latest must come from Nexus, but --offline is set");
    }
    String path = artifact.artifactFolder() + "/maven-metadata.xml";
    var candidates = new TreeSet<ComparableVersion>();
    var releaseFields = new TreeSet<String>();
    for (String repository : nexus.repositories()) {
      var xml = nexus.fetch(repository, path);
      if (xml.isEmpty()) {
        continue;
      }
      var metadata = new MavenMetadata(xml.get(), repository + path);
      metadata.versions().stream()
          .filter(Coordinates::isSafeVersion)
          .filter(version -> !version.endsWith("-SNAPSHOT"))
          .filter(v -> excludeVersions.stream().noneMatch(regex -> regex.matcher(v).matches()))
          .map(ComparableVersion::new)
          .forEach(candidates::add);
      if (metadata.release() != null) {
        releaseFields.add(metadata.release());
      }
    }
    if (candidates.isEmpty()) {
      throw new WfstackException(
          "No release of " + artifact + " in " + String.join(", ", nexus.repositories()));
    }
    List<String> skipped = new ArrayList<>();
    Optional<ResolvedArtifact> found = Optional.empty();
    while (found.isEmpty() && !candidates.isEmpty() && skipped.size() < MAX_SKIPPED) {
      String version = candidates.pollLast().toString();
      found = find(artifact.withVersion(version), null, new ArrayList<>());
      if (found.isEmpty()) {
        skipped.add(version);
      }
    }
    String missing = "no ." + artifact.extension() + " file for " + String.join(", ", skipped);
    if (found.isEmpty()) {
      throw new WfstackException(
          artifact + ": " + missing + ", the highest releases; set a version, or check the type");
    }
    String latest = found.get().coordinates().version();
    if (!skipped.isEmpty()) {
      console.warn(artifact + ": using " + latest + ", because there is " + missing);
    }
    releaseFields.remove(latest);
    if (!releaseFields.isEmpty()) {
      console.note(
          artifact
              + ": using "
              + latest
              + ", the highest release; Nexus names "
              + String.join(", ", releaseFields)
              + " as <release>");
    }
    return found.get();
  }
}
