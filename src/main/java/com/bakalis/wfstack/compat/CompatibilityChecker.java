package com.bakalis.wfstack.compat;

import com.bakalis.wfstack.compat.Finding.Level;
import com.bakalis.wfstack.config.LoadedConfig;
import com.bakalis.wfstack.config.StackConfig.Datasource;
import com.bakalis.wfstack.config.StackConfig.Destination;
import com.bakalis.wfstack.config.StackConfig.MessagingMode;
import com.bakalis.wfstack.config.StackConfig.Runtime;
import com.bakalis.wfstack.config.StackConfig.Service;
import com.bakalis.wfstack.inspect.EarReport;
import com.bakalis.wfstack.inspect.EarReport.Bytecode;
import com.bakalis.wfstack.inspect.EarReport.Certainty;
import com.bakalis.wfstack.inspect.EarReport.JmsDestination;
import com.bakalis.wfstack.plan.ComponentPlan;
import com.bakalis.wfstack.plan.ContainerPlan;
import com.bakalis.wfstack.plan.StackPlan;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The checks C1 to C13 of the design, except C5 and C6 (one JNDI or queue name with different
 * settings), which ConfigRules finds while loading the config.
 */
public final class CompatibilityChecker {
  private static final Pattern LOOPBACK =
      Pattern.compile("(?i)(?<![\\w.-])(?:localhost|127\\.0\\.0\\.1|\\[::1])(?![\\w.-])");

  /** Names every WildFly has, and which therefore need no declaration. */
  private static final Set<String> PREDEFINED =
      Set.of("jboss/datasources/ExampleDS", "jms/queue/DLQ", "jms/queue/ExpiryQueue");

  private static final double MEMORY_SHARE = 0.8;

  /** A service with its position in the config, and its report if the EAR is available. */
  private record Entry(int index, Service service, Runtime runtime, EarReport report) {}

  private final CompatMatrix matrix;

  public CompatibilityChecker(CompatMatrix matrix) {
    this.matrix = matrix;
  }

  // --- what the config alone tells ---

  /** C1 and C12. */
  public List<Finding> checkConfig(LoadedConfig loaded) {
    List<Finding> findings = new ArrayList<>();
    var config = loaded.config();
    for (String name : new TreeSet<>(config.services().stream().map(Service::runtime).toList())) {
      Runtime runtime = config.runtimes().get(name);
      var row = matrix.row(runtime.wildfly());
      if (!row.java().contains(runtime.java())) {
        findings.add(
            new Finding(
                Level.ERROR,
                "[C1] WildFly "
                    + runtime.wildfly()
                    + " does not run on Java "
                    + runtime.java()
                    + "; it accepts "
                    + new TreeSet<>(row.java()),
                loaded.locate("/runtimes/" + name + "/java")));
      }
    }
    for (int i = 0; i < config.services().size(); i++) {
      List<Datasource> datasources = config.services().get(i).datasources();
      for (int d = 0; d < datasources.size(); d++) {
        if (LOOPBACK.matcher(loaded.environment().expand(datasources.get(d).url())).find()) {
          findings.add(
              new Finding(
                  Level.WARNING,
                  "[C12] datasource "
                      + datasources.get(d).name()
                      + " connects to localhost, which"
                      + " is the container itself; use host.docker.internal for this computer",
                  loaded.locate("/services/" + i + "/datasources/" + d + "/url")));
        }
      }
    }
    return findings;
  }

  // --- what the EARs tell ---

  /**
   * C2, C3, C4 and C7 to C10, for the services that have a report. The host platform is null when
   * unknown. With strict, an EAR that cannot run on the platform is an error and not a warning.
   */
  public List<Finding> checkEars(
      LoadedConfig loaded, Map<String, EarReport> reports, String hostPlatform, boolean strict) {
    List<Finding> findings = new ArrayList<>();
    Map<String, List<Entry>> byRuntime = new HashMap<>();
    List<Entry> entries = new ArrayList<>();
    for (int i = 0; i < loaded.config().services().size(); i++) {
      Service service = loaded.config().services().get(i);
      EarReport report = reports.get(service.name());
      if (report != null) {
        Runtime runtime = loaded.config().runtimes().get(service.runtime());
        var entry = new Entry(i, service, runtime, report);
        entries.add(entry);
        byRuntime.computeIfAbsent(service.runtime(), name -> new ArrayList<>()).add(entry);
      }
    }
    for (Entry entry : entries) {
      String location = loaded.locate("/services/" + entry.index() + "/runtime");
      bytecode(findings, entry, location);
      namespace(findings, entry, location);
      nativeLibraries(findings, entry, hostPlatform, strict, location);
      List<Service> neighbours =
          loaded.config().services().stream()
              .filter(s -> s.runtime().equals(entry.service().runtime()))
              .toList();
      lookups(findings, entry, neighbours, byRuntime.get(entry.service().runtime()), location);
      bundled(findings, entry, neighbours, location);
    }
    byRuntime.values().forEach(neighbours -> contextRoots(findings, neighbours, loaded));
    if (loaded.config().messaging().mode() == MessagingMode.EMBEDDED) {
      messagesBetweenContainers(findings, entries, loaded);
    }
    return findings;
  }

  private static void bytecode(List<Finding> findings, Entry entry, String location) {
    var bytecode = entry.report().highestBytecode();
    if (bytecode != null && bytecode.javaVersion() > entry.runtime().java()) {
      findings.add(
          new Finding(
              Level.ERROR,
              "[C2] "
                  + entry.service().name()
                  + " needs Java "
                  + bytecode.javaVersion()
                  + " ("
                  + bytecode.location()
                  + ") but runtime "
                  + entry.service().runtime()
                  + " has Java "
                  + entry.runtime().java(),
              location));
    }
  }

  private void namespace(List<Finding> findings, Entry entry, String location) {
    boolean jakartaServer = matrix.row(entry.runtime().wildfly()).namespace().equals("jakarta");
    // Only the application's own classes: libraries often support both namespaces.
    var use = entry.report().applicationNamespace();
    String wrong = jakartaServer ? use.javaxExample() : use.jakartaExample();
    if (wrong != null) {
      findings.add(
          new Finding(
              Level.ERROR,
              "[C3] "
                  + entry.service().name()
                  + " uses "
                  + (jakartaServer ? "javax" : "jakarta")
                  + " APIs ("
                  + wrong
                  + ") but WildFly "
                  + entry.runtime().wildfly()
                  + " provides "
                  + (jakartaServer ? "jakarta" : "javax"),
              location));
    }
  }

  private static void contextRoots(
      List<Finding> findings, List<Entry> neighbours, LoadedConfig loaded) {
    Map<String, String> owners = new HashMap<>();
    for (Entry entry : neighbours) {
      for (var root : entry.report().contextRoots()) {
        String owner = owners.putIfAbsent(root.path(), entry.service().name());
        if (owner != null) {
          findings.add(
              new Finding(
                  Level.ERROR,
                  "[C4] "
                      + entry.service().name()
                      + " and "
                      + owner
                      + " both use the context root "
                      + root.path()
                      + " on runtime "
                      + entry.service().runtime(),
                  loaded.locate("/services/" + entry.index())));
        }
      }
    }
  }

  private static void nativeLibraries(
      List<Finding> findings, Entry entry, String hostPlatform, boolean strict, String location) {
    if (entry.report().needsAmd64Emulation()
        && "linux/arm64".equals(hostPlatform)
        && entry.runtime().platform().equals("auto")) {
      findings.add(
          new Finding(
              strict ? Level.ERROR : Level.WARNING,
              "[C9] "
                  + entry.service().name()
                  + " contains native libraries for x86-64 only; set"
                  + " platform: linux/amd64 on runtime "
                  + entry.service().runtime(),
              location));
    }
  }

  /** C7: what the EAR looks up exists in its container. */
  private static void lookups(
      List<Finding> findings,
      Entry entry,
      List<Service> services,
      List<Entry> neighbours,
      String location) {
    Set<String> available = new HashSet<>(PREDEFINED);
    services.forEach(service -> available.addAll(declaredNames(service)));
    for (Entry neighbour : neighbours) {
      neighbour.report().bundledResources().forEach(r -> available.add(key(r.name())));
    }
    var report = entry.report();
    Stream<String> wanted =
        Stream.concat(
            report.datasourceLookups().stream().map(EarReport.Reference::name),
            Stream.concat(report.jmsConsumed().stream(), report.jmsProduced().stream())
                // A string constant is too weak a sign for a warning.
                .filter(d -> d.certainty() == Certainty.DECLARED)
                .map(JmsDestination::name));
    wanted
        .distinct()
        .filter(name -> !name.startsWith("java:comp/") && !name.contains("${"))
        .filter(name -> !available.contains(key(name)))
        .forEach(name ->
            findings.add(
                new Finding(
                    Level.WARNING,
                    "[C7] "
                        + entry.service().name()
                        + " looks up "
                        + name
                        + ", which is not declared for runtime "
                        + entry.service().runtime(),
                    location)));
  }

  /** C8: a resource comes from the config or from the EAR, not from both. */
  private static void bundled(
      List<Finding> findings, Entry entry, List<Service> services, String location) {
    Set<String> declared = new HashSet<>();
    services.forEach(service -> declared.addAll(declaredNames(service)));
    for (var resource : entry.report().bundledResources()) {
      if (declared.contains(key(resource.name()))) {
        findings.add(
            new Finding(
                Level.WARNING,
                "[C8] "
                    + entry.service().name()
                    + " defines "
                    + resource.name()
                    + " itself ("
                    + resource.locations().getFirst()
                    + ") and the config declares it too",
                location));
      }
    }
  }

  /** C10: an embedded broker does not deliver to other containers. */
  private static void messagesBetweenContainers(
      List<Finding> findings, List<Entry> entries, LoadedConfig loaded) {
    Map<String, Set<String>> consumers = new HashMap<>();
    for (Entry entry : entries) {
      for (var destination : entry.report().jmsConsumed()) {
        consumers
            .computeIfAbsent(key(destination.name()), name -> new TreeSet<>())
            .add(entry.service().runtime());
      }
    }
    for (Entry entry : entries) {
      for (var destination : entry.report().jmsProduced()) {
        Set<String> runtimes = consumers.getOrDefault(key(destination.name()), Set.of());
        // With a consumer in the same container, both may simply have their own queue.
        if (!runtimes.isEmpty() && !runtimes.contains(entry.service().runtime())) {
          findings.add(
              new Finding(
                  destination.certainty() == Certainty.DECLARED ? Level.ERROR : Level.WARNING,
                  "[C10] "
                      + entry.service().name()
                      + " sends to "
                      + destination.name()
                      + ", which is consumed on runtime "
                      + String.join(", ", runtimes)
                      + "; set messaging.mode: broker",
                  loaded.locate("/services/" + entry.index())));
        }
      }
    }
  }

  /** JNDI names of a service, and queue and topic names, which beans may use directly. */
  private static Set<String> declaredNames(Service service) {
    Set<String> names = new HashSet<>();
    service.datasources().forEach(ds -> names.add(key(ds.jndi())));
    for (Destination d :
        Stream.concat(service.jms().queues().stream(), service.jms().topics().stream()).toList()) {
      names.add(d.name());
      d.jndi().forEach(jndi -> names.add(key(jndi)));
    }
    return names;
  }

  /** The part of a JNDI name that stays the same in its different spellings. */
  static String key(String jndi) {
    return jndi.replaceFirst("^java:jboss/exported/", "").replaceFirst("^(?:java:)?/?", "");
  }

  // --- what drivers and the plan tell ---

  /** C11, for one driver file as used on a Java version. The bytecode may be null. */
  public static List<Finding> checkDriver(String driver, String file, Bytecode bytecode, int java) {
    if (bytecode == null || bytecode.javaVersion() <= java) {
      return List.of();
    }
    return List.of(
        new Finding(
            Level.ERROR,
            "[C11] driver "
                + driver
                + " ("
                + file
                + ") needs Java "
                + bytecode.javaVersion()
                + " but is used on Java "
                + java
                + "; add an overrides.java"
                + java
                + " entry",
            null));
  }

  /** C13. */
  public static List<Finding> checkMemory(StackPlan plan, long dockerMemoryBytes) {
    long limit =
        plan.containers().stream().mapToLong(ContainerPlan::memoryMegabytes).sum()
            + plan.components().stream()
                .filter(component -> component.memoryMegabytes() != null)
                .mapToLong(ComponentPlan::memoryMegabytes)
                .sum();
    long docker = dockerMemoryBytes / (1024 * 1024);
    if (limit <= docker * MEMORY_SHARE) {
      return List.of();
    }
    return List.of(
        new Finding(
            Level.WARNING,
            "[C13] the containers may use "
                + limit
                + " MB, but Docker has only "
                + docker
                + " MB; lower the limits or give Docker more (its settings on macOS, .wslconfig"
                + " on Windows)",
            null));
  }
}
