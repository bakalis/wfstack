package com.bakalis.wfstack.docker;

import com.bakalis.wfstack.config.StackConfig.Runtime;
import com.bakalis.wfstack.plan.Planner.BaseImage;
import com.bakalis.wfstack.plan.Planner.BaseImages;
import com.bakalis.wfstack.util.Console;
import com.bakalis.wfstack.util.Hashing;
import com.bakalis.wfstack.util.WfstackException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Prefers the official WildFly image, and falls back to one that is built here. */
public final class BaseImageSelector implements BaseImages {
  private static final int FIRST_OFFICIAL = 26;
  private static final Duration CACHE_TIME = Duration.ofHours(24);
  private static final ObjectMapper JSON = new ObjectMapper();

  /** What a registry said about an image. No platforms means that there is no such image. */
  record Answer(long epochSecond, String digest, List<String> platforms) {}

  private final DockerCli docker;
  private final String hostPlatform;
  private final Path cacheFile;
  private final boolean offline;
  private final Console console;

  public BaseImageSelector(
      DockerCli docker, String hostPlatform, Path workDir, boolean offline, Console console) {
    this.docker = docker;
    this.hostPlatform = hostPlatform;
    this.cacheFile = workDir.toAbsolutePath().resolve("cache").resolve("image-platforms.json");
    this.offline = offline;
    this.console = console;
  }

  @Override
  public BaseImage select(Runtime runtime, String platform) {
    if (runtime.image() != null) {
      return new BaseImage(runtime.image(), false, null);
    }
    String version = runtime.wildfly();
    if (Integer.parseInt(version.substring(0, version.indexOf('.'))) >= FIRST_OFFICIAL) {
      String official = "quay.io/wildfly/wildfly:" + version + "-jdk" + runtime.java();
      try {
        Answer answer = ask(official);
        if (answer.platforms().contains(platform)) {
          return new BaseImage(official, false, answer.digest());
        }
        console.note(official + " does not exist for " + platform + "; building WildFly instead");
      } catch (WfstackException e) {
        console.note(e.getMessage() + "; building WildFly instead");
      }
    }
    String name = "wfstack/wildfly-base:" + version + "-jdk" + runtime.java();
    if (!platform.equals(hostPlatform)) {
      name += "-" + platform.substring(platform.indexOf('/') + 1);
    }
    return new BaseImage(name, true, null);
  }

  private Answer ask(String image) {
    Map<String, Answer> cache = readCache();
    Answer cached = cache.get(image);
    long now = Instant.now().getEpochSecond();
    if (cached != null && (offline || now - cached.epochSecond() < CACHE_TIME.toSeconds())) {
      return cached;
    }
    if (offline) {
      throw new WfstackException("Cannot look up " + image + ": --offline is set");
    }
    // Failures are thrown, not cached: the next run may have a connection.
    Answer answer =
        docker
            .remoteManifest(image)
            .map(raw -> new Answer(now, "sha256:" + Hashing.sha256(raw), platforms(raw)))
            .orElse(new Answer(now, null, List.of()));
    cache.put(image, answer);
    writeCache(cache);
    return answer;
  }

  static List<String> platforms(String manifest) {
    try {
      JsonNode manifests = JSON.readTree(manifest).path("manifests");
      if (manifests.isMissingNode()) {
        // A plain image instead of a list. Those were only ever published for x86-64.
        return List.of("linux/amd64");
      }
      List<String> platforms = new ArrayList<>();
      for (JsonNode entry : manifests) {
        JsonNode platform = entry.path("platform");
        platforms.add(platform.path("os").asText() + "/" + platform.path("architecture").asText());
      }
      return platforms;
    } catch (JsonProcessingException e) {
      throw new WfstackException("Cannot read an image manifest", e);
    }
  }

  private Map<String, Answer> readCache() {
    try {
      return Files.isRegularFile(cacheFile)
          ? JSON.readValue(cacheFile.toFile(), new TypeReference<TreeMap<String, Answer>>() {})
          : new TreeMap<>();
    } catch (IOException e) {
      return new TreeMap<>(); // Only a cache: ask again.
    }
  }

  private void writeCache(Map<String, Answer> cache) {
    try {
      Files.createDirectories(cacheFile.getParent());
      JSON.writeValue(cacheFile.toFile(), cache);
    } catch (IOException e) {
      console.verbose("Cannot write " + cacheFile + ": " + e.getMessage());
    }
  }
}
