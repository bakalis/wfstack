package com.bakalis.wfstack.resolve;

import com.bakalis.wfstack.config.HostPath;
import com.bakalis.wfstack.config.LoadedConfig;
import com.bakalis.wfstack.config.StackConfig;
import com.bakalis.wfstack.config.StackConfig.Service;
import com.bakalis.wfstack.util.Console;
import com.bakalis.wfstack.util.Hashing;
import com.bakalis.wfstack.util.WfstackException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Resolves every service and driver of a config. */
public final class StackResolver {
  private static final String GITHUB =
      "https://github.com/wildfly/wildfly/releases/download/{version}/wildfly-{version}.tar.gz";
  private static final String JBOSS =
      "https://download.jboss.org/wildfly/{version}/wildfly-{version}.tar.gz";
  private static final String CENTRAL = "https://repo1.maven.org/maven2/";

  private final StackConfig config;
  private final Path configFile;
  private final Path localRepository;
  private final ArtifactResolver resolver;

  public StackResolver(
      LoadedConfig loaded,
      Path workDir,
      boolean offline,
      Path userHome,
      Map<String, String> shell,
      Console console) {
    config = loaded.config();
    configFile = loaded.file();
    var environment = loaded.environment();
    var settings = new SettingsReader(userHome, shell);
    String configured = config.localRepository();
    if (configured.equals("auto")) {
      localRepository = settings.localRepository();
    } else if (configured.equals("~") || configured.startsWith("~/")) {
      localRepository = userHome.resolve(configured.substring(1).replaceFirst("^/+", ""));
    } else {
      localRepository = loaded.file().toAbsolutePath().resolveSibling(configured);
    }
    var nexus = config.nexus();
    // Offline needs no login, so a missing one must not be an error.
    List<Repository> repositories =
        offline
            ? List.of()
            : new RepositorySelector(nexus, environment, settings, console).select();
    resolver =
        new ArtifactResolver(
            localRepository,
            new ArtifactCache(workDir.toAbsolutePath().resolve("cache")),
            new NexusClient(repositories, shell, console),
            nexus.excludeVersions().stream().map(Pattern::compile).toList(),
            offline,
            console);
  }

  public Path localRepository() {
    return localRepository;
  }

  /** One service, or exactly what the lock file lists for it if one is given (else null). */
  public ResolvedArtifact resolveService(String name, LockFile lock) {
    Service service =
        config.services().stream()
            .filter(s -> s.name().equals(name))
            .findFirst()
            .orElseThrow(
                () -> new WfstackException("No service named '" + name + "' in the config"));
    return resolver.resolve(coordinates(service), locked(lock, name));
  }

  private static Coordinates coordinates(Service service) {
    return Coordinates.of(service.artifact(), service.type().extension(), service.version());
  }

  /** The WildFly server itself, as a tar.gz file. */
  public ResolvedArtifact resolveWildfly(String version) {
    // TODO(MISSING-07): the public URLs are the default until it is known whether machines reach
    // them.
    var distribution = config.wildflyDistribution();
    if (distribution.gav() != null) {
      String[] parts = distribution.gav().split(":");
      return resolver.resolve(new Coordinates(parts[0], parts[1], null, "tar.gz", version), null);
    }
    var artifact = new Coordinates("org.wildfly", "wildfly-dist", null, "tar.gz", version);
    if (distribution.url() != null) {
      return resolver.resolveFromUrl(
          artifact, distribution.url().replace("{version}", version), null);
    }
    int major = Integer.parseInt(version.substring(0, version.indexOf('.')));
    String url = (major >= 25 ? GITHUB : JBOSS).replace("{version}", version);
    // Older releases have no checksum next to them, but Maven Central has the same file.
    return resolver.resolveFromUrl(
        artifact, url, CENTRAL + artifact.versionFolder() + "/" + artifact.fileName() + ".sha1");
  }

  /** Resolves everything, or exactly what the lock file lists if one is given (else null). */
  public ResolvedStack resolveAll(LockFile lock) {
    var services = new TreeMap<String, ResolvedArtifact>();
    var drivers = new TreeMap<String, ResolvedArtifact>();
    List<String> failures = new ArrayList<>();
    for (Service service : config.services()) {
      attempt(
          failures,
          services,
          service.name(),
          () -> resolver.resolve(coordinates(service), locked(lock, service.name())));
    }
    usedDrivers()
        .forEach((key, gav) ->
            attempt(
                failures,
                drivers,
                key,
                () ->
                    resolver.resolve(
                        Coordinates.pinned(gav, "jar"),
                        locked(lock, LockFile.DRIVER_PREFIX + key))));
    var libraries = new TreeMap<String, ResolvedArtifact>();
    config.services().stream()
        .map(Service::runtime)
        .distinct()
        .forEach(runtime -> {
          for (var module : config.modulesOf(runtime)) {
            module.jars().forEach(jar -> library(failures, libraries, "jar", jar, lock));
          }
          for (var adapter : config.resourceAdaptersOf(runtime)) {
            library(failures, libraries, "rar", adapter.artifact(), lock);
          }
        });
    if (!failures.isEmpty()) {
      throw new WfstackException(String.join("\n", failures));
    }
    return new ResolvedStack(config, services, drivers, libraries);
  }

  /** Runtimes may share a library, which is then resolved once. */
  private void library(
      List<String> failures,
      SortedMap<String, ResolvedArtifact> libraries,
      String extension,
      String source,
      LockFile lock) {
    String key = ResolvedStack.libraryKey(extension, source);
    if (libraries.containsKey(key) || failures.stream().anyMatch(f -> f.startsWith(key + ": "))) {
      return;
    }
    attempt(
        failures,
        libraries,
        key,
        () ->
            HostPath.isPath(source)
                ? file(HostPath.resolve(source, configFile), locked(lock, key))
                : resolver.resolve(Coordinates.pinned(source, extension), locked(lock, key)));
  }

  private static ResolvedArtifact file(Path path, LockFile.Entry locked) {
    if (!Files.isRegularFile(path)) {
      throw new WfstackException("there is no file " + path);
    }
    String sha256 = Hashing.sha256(path);
    if (locked != null && !locked.sha256().equals(sha256)) {
      throw new WfstackException(path + " differs from the lock file");
    }
    return new ResolvedArtifact(null, null, path, ResolvedArtifact.FILE, sha256);
  }

  public static LockFile lock(ResolvedStack stack) {
    return LockFile.of(stack, Instant.now());
  }

  /** One failure must not hide the others. */
  private static void attempt(
      List<String> failures,
      SortedMap<String, ResolvedArtifact> target,
      String name,
      Supplier<ResolvedArtifact> resolve) {
    try {
      target.put(name, resolve.get());
    } catch (WfstackException e) {
      failures.add(name + ": " + e.getMessage());
    }
  }

  private static LockFile.Entry locked(LockFile lock, String key) {
    if (lock == null) {
      return null;
    }
    var entry = lock.artifacts().get(key);
    if (entry == null) {
      throw new WfstackException("not in the lock file; run `wfstack resolve` to update it");
    }
    return entry;
  }

  /** Key to coordinates, for every driver that some service uses on its runtime's Java version. */
  private SortedMap<String, String> usedDrivers() {
    var used = new TreeMap<String, String>();
    for (Service service : config.services()) {
      String java = "java" + config.runtimes().get(service.runtime()).java();
      for (var datasource : service.datasources()) {
        var driver = config.drivers().get(datasource.driver());
        String override = driver.overrides().get(java);
        if (override == null) {
          used.put(datasource.driver(), driver.gav());
        } else {
          used.put(datasource.driver() + ":" + java, override);
        }
      }
    }
    return used;
  }
}
