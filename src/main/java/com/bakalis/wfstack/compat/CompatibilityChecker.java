package com.bakalis.wfstack.compat;

import com.bakalis.wfstack.compat.Finding.Level;
import com.bakalis.wfstack.config.LoadedConfig;
import com.bakalis.wfstack.config.StackConfig;
import com.bakalis.wfstack.config.StackConfig.Datasource;
import com.bakalis.wfstack.config.StackConfig.Destination;
import com.bakalis.wfstack.config.StackConfig.MessagingMode;
import com.bakalis.wfstack.config.StackConfig.ResourceAdapter;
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
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The checks C1 to C15 of the design, except C5 and C6 (one JNDI or queue name with different
 * settings), which ConfigRules finds while loading the config.
 */
public final class CompatibilityChecker {
  private static final Pattern LOOPBACK =
      Pattern.compile("(?i)(?<![\\w.-])(?:localhost|127\\.0\\.0\\.1|\\[::1])(?![\\w.-])");

  /** Names every WildFly has, and which therefore need no declaration. */
  private static final Set<String> PREDEFINED =
      Set.of("jboss/datasources/ExampleDS", "jms/queue/DLQ", "jms/queue/ExpiryQueue");

  private static final double MEMORY_SHARE = 0.8;

  /** How an application names another deployment as a module. */
  private static final String DEPLOYMENT = "deployment.";

  /** WildFly's adapter for its own broker, without .rar. */
  private static final String EMBEDDED_ADAPTER = "activemq-ra";

  /** A service with its position in the config, and its report if the EAR is available. */
  private record Entry(int index, Service service, Runtime runtime, EarReport report) {}

  private final CompatMatrix matrix;
  private final StockModules stockModules = new StockModules();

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
   * C2, C3, C4, C7 to C10, C14 and C15, for the services that have a report. The host platform is
   * null when unknown. With strict, an EAR that cannot run on the platform is an error and not a
   * warning.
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
      List<ResourceAdapter> adapters = adapters(loaded, entry.service());
      lookups(
          findings,
          entry,
          neighbours,
          byRuntime.get(entry.service().runtime()),
          adapters,
          location);
      dependencies(
          findings,
          entry,
          neighbours,
          byRuntime.get(entry.service().runtime()),
          loaded.config(),
          location);
      resourceAdapters(findings, entry, adapters, location);
      bundled(findings, entry, neighbours, location);
    }
    byRuntime.values().forEach(neighbours -> contextRoots(findings, neighbours, loaded));
    if (loaded.config().proxy() != null) {
      proxyPaths(findings, entries, loaded);
    }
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

  /** C15: behind the proxy, all runtimes share one address. C4 covers those on one runtime. */
  private static void proxyPaths(List<Finding> findings, List<Entry> entries, LoadedConfig loaded) {
    Map<String, Entry> owners = new HashMap<>();
    for (Entry entry : entries) {
      for (var root : entry.report().contextRoots()) {
        Entry owner = owners.putIfAbsent(root.path(), entry);
        if (owner != null && !owner.service().runtime().equals(entry.service().runtime())) {
          findings.add(
              new Finding(
                  Level.ERROR,
                  "[C15] "
                      + entry.service().name()
                      + " and "
                      + owner.service().name()
                      + " both use the context root "
                      + root.path()
                      + ", so the proxy cannot tell them apart; change one, or remove proxy:",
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
      List<ResourceAdapter> adapters,
      String location) {
    Set<String> available = new HashSet<>(PREDEFINED);
    adapters.stream().flatMap(ResourceAdapter::jndiNames).forEach(n -> available.add(key(n)));
    services.forEach(service -> available.addAll(declaredNames(service)));
    for (Entry neighbour : neighbours) {
      neighbour.report().bundledResources().forEach(r -> available.add(key(r.name())));
    }
    var report = entry.report();
    Stream<String> wanted =
        Stream.concat(
            report.datasourceLookups().stream().map(EarReport.Reference::name),
            Stream.concat(
                    report.jmsConsumed().stream().filter(d -> !isExternal(d, adapters)),
                    report.jmsProduced().stream())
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

  private static List<ResourceAdapter> adapters(LoadedConfig loaded, Service service) {
    return loaded.config().resourceAdaptersOf(service.runtime());
  }

  /** The name of the destination is then up to the broker, and need not be in JNDI. */
  private static boolean isExternal(JmsDestination consumed, List<ResourceAdapter> adapters) {
    return consumed.resourceAdapter() == null
        ? adapters.stream().anyMatch(ResourceAdapter::defaultForBeans)
        : !EMBEDDED_ADAPTER.equals(withoutRar(consumed.resourceAdapter()));
  }

  private static String withoutRar(String adapter) {
    return adapter.replaceFirst("\\.rar$", "");
  }

  /** C14 for modules, RARs and other deployments. */
  private void dependencies(
      List<Finding> findings,
      Entry entry,
      List<Service> services,
      List<Entry> neighbours,
      StackConfig config,
      String location) {
    if (entry.runtime().image() != null) {
      return; // Such an image is there to bring what wfstack does not know about.
    }
    String runtime = entry.service().runtime();
    Set<String> modules = new HashSet<>();
    config.modulesOf(runtime).forEach(m -> modules.add(m.name().replaceFirst(":main$", "")));
    services.stream()
        .flatMap(service -> service.datasources().stream())
        .forEach(ds -> modules.add(config.drivers().get(ds.driver()).module()));
    Set<String> rars = new HashSet<>();
    config.resourceAdaptersOf(runtime).forEach(adapter -> rars.add(adapter.deployedAs()));
    // Without its file, the name of a neighbour is not always known.
    boolean allKnown = neighbours.size() == services.size();
    for (var dependency : entry.report().moduleDependencies()) {
      String name = dependency.name();
      boolean found;
      String advice;
      if (name.startsWith(DEPLOYMENT)) {
        String deployment = name.substring(DEPLOYMENT.length());
        found =
            rars.contains(deployment)
                || neighbours.stream()
                    .map(neighbour -> neighbour.report().file())
                    .anyMatch(f -> deployment.equals(f) || deployment.startsWith(f + "."))
                || !deployment.endsWith(".rar") && !allKnown;
        advice =
            deployment.endsWith(".rar")
                ? "; add a resource adapter with fileName: " + deployment
                : "";
      } else {
        found = modules.contains(name) || stockModules.contains(name, entry.runtime().wildfly());
        advice = "; declare it under modules";
      }
      if (!found) {
        findings.add(
            new Finding(
                Level.WARNING,
                "[C14] "
                    + entry.service().name()
                    + " depends on "
                    + name
                    + " ("
                    + dependency.locations().getFirst()
                    + "), which runtime "
                    + runtime
                    + " does not have"
                    + advice,
                location));
      }
    }
  }

  /** C14 for the adapters that message-driven beans name. */
  private static void resourceAdapters(
      List<Finding> findings, Entry entry, List<ResourceAdapter> adapters, String location) {
    if (entry.runtime().image() != null) {
      return;
    }
    for (var adapter : entry.report().resourceAdapters()) {
      String name = withoutRar(adapter.name());
      // A # stands for a RAR inside the EAR, and ${...} is only known to the server.
      if (!name.contains("#")
          && !name.contains("${")
          && !name.equals(EMBEDDED_ADAPTER)
          && adapters.stream().noneMatch(a -> withoutRar(a.deployedAs()).equals(name))) {
        findings.add(
            new Finding(
                Level.WARNING,
                "[C14] "
                    + entry.service().name()
                    + " has a message-driven bean ("
                    + adapter.locations().getFirst()
                    + ") for the resource adapter "
                    + adapter.name()
                    + ", which runtime "
                    + entry.service().runtime()
                    + " does not have",
                location));
      }
    }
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
      List<ResourceAdapter> adapters = adapters(loaded, entry.service());
      for (var destination : entry.report().jmsConsumed()) {
        if (isExternal(destination, adapters)) {
          continue;
        }
        consumers
            .computeIfAbsent(key(destination.name()), name -> new TreeSet<>())
            .add(entry.service().runtime());
      }
    }
    for (Entry entry : entries) {
      Set<String> external =
          adapters(loaded, entry.service()).stream()
              .flatMap(ResourceAdapter::jndiNames)
              .map(CompatibilityChecker::key)
              .collect(Collectors.toSet());
      for (var destination : entry.report().jmsProduced()) {
        if (external.contains(key(destination.name()))) {
          continue;
        }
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
    return checkLibrary(
        "driver " + driver, file, bytecode, java, "; add an overrides.java" + java + " entry");
  }

  /** C11, for any library that is put into the server. */
  public static List<Finding> checkLibrary(
      String what, String file, Bytecode bytecode, int java, String advice) {
    if (bytecode == null || bytecode.javaVersion() <= java) {
      return List.of();
    }
    return List.of(
        new Finding(
            Level.ERROR,
            "[C11] "
                + what
                + " ("
                + file
                + ") needs Java "
                + bytecode.javaVersion()
                + " but is used on Java "
                + java
                + advice,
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
