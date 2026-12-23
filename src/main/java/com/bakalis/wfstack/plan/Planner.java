package com.bakalis.wfstack.plan;

import com.bakalis.wfstack.compat.CompatMatrix;
import com.bakalis.wfstack.config.LoadedConfig;
import com.bakalis.wfstack.config.Mount;
import com.bakalis.wfstack.config.StackConfig;
import com.bakalis.wfstack.config.StackConfig.Datasource;
import com.bakalis.wfstack.config.StackConfig.Destination;
import com.bakalis.wfstack.config.StackConfig.MessagingMode;
import com.bakalis.wfstack.config.StackConfig.Module;
import com.bakalis.wfstack.config.StackConfig.Resource;
import com.bakalis.wfstack.config.StackConfig.ResourceAdapter;
import com.bakalis.wfstack.config.StackConfig.Runtime;
import com.bakalis.wfstack.config.StackConfig.Service;
import com.bakalis.wfstack.inspect.EarReport;
import com.bakalis.wfstack.plan.ContainerPlan.AdapterObjectPlan;
import com.bakalis.wfstack.plan.ContainerPlan.AdapterPlan;
import com.bakalis.wfstack.plan.ContainerPlan.ConsoleUser;
import com.bakalis.wfstack.plan.ContainerPlan.DatasourcePlan;
import com.bakalis.wfstack.plan.ContainerPlan.DependencyPlan;
import com.bakalis.wfstack.plan.ContainerPlan.DestinationPlan;
import com.bakalis.wfstack.plan.ContainerPlan.DriverPlan;
import com.bakalis.wfstack.plan.ContainerPlan.FilePlan;
import com.bakalis.wfstack.plan.ContainerPlan.ModulePlan;
import com.bakalis.wfstack.plan.ContainerPlan.MountPlan;
import com.bakalis.wfstack.plan.ContainerPlan.ServicePlan;
import com.bakalis.wfstack.plan.StackPlan.ResourcePlan;
import com.bakalis.wfstack.resolve.ResolvedArtifact;
import com.bakalis.wfstack.resolve.ResolvedStack;
import com.bakalis.wfstack.util.WfstackException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Turns config, artifacts and EAR reports into one container per runtime. */
public final class Planner {
  // TODO(MISSING-16): 1536 MB is a guess until the memory needs of the services are known.
  private static final int DEFAULT_MEMORY = 1536;
  private static final int MEMORY_BESIDE_HEAP = 512;
  private static final Pattern MAX_HEAP =
      Pattern.compile("(?:^|\\s)-Xmx(\\d+)([kKmMgG]?)(?=\\s|$)");

  private record DriverDefaults(String validConnectionChecker, String exceptionSorter) {}

  private final CompatMatrix matrix;
  private final Map<String, DriverDefaults> driverDefaults;

  public Planner(CompatMatrix matrix) {
    this.matrix = matrix;
    try (InputStream in = Planner.class.getResourceAsStream("/driver-defaults.yaml")) {
      driverDefaults =
          new ObjectMapper(new YAMLFactory())
              .readValue(in, new TypeReference<Map<String, DriverDefaults>>() {});
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Fails early for parts of the design that later milestones add. */
  public void requireSupported(StackConfig config) {
    if (config.messaging().mode() == MessagingMode.BROKER) {
      throw new WfstackException("messaging.mode: broker is not implemented yet (milestone 7)");
    }
  }

  /**
   * The image a container is built on. The digest is null unless the image comes from a registry.
   */
  public record BaseImage(String name, boolean selfBuilt, String digest) {}

  /** Chooses the base image of a runtime for a platform. */
  public interface BaseImages {
    BaseImage select(Runtime runtime, String platform);
  }

  /** The host platform is Docker's, such as linux/arm64. */
  public StackPlan plan(
      LoadedConfig loaded,
      ResolvedStack resolved,
      Map<String, EarReport> reports,
      String hostPlatform,
      BaseImages baseImages,
      boolean dev) {
    var byRuntime = new TreeMap<String, List<Service>>();
    loaded.config().services().stream()
        .sorted(Comparator.comparing(Service::name))
        .forEach(s -> byRuntime.computeIfAbsent(s.runtime(), name -> new ArrayList<>()).add(s));
    List<ContainerPlan> containers = new ArrayList<>();
    byRuntime.forEach((name, services) ->
        containers.add(
            container(
                name,
                services,
                containers.size(),
                loaded.file(),
                resolved,
                reports,
                hostPlatform,
                baseImages,
                dev)));
    List<ComponentPlan> components = new ArrayList<>();
    loaded
        .config()
        .components()
        .forEach((name, component) ->
            components.add(
                ComponentType.of(component).plan(name, component, loaded.config(), loaded.file())));
    var proxy = loaded.config().proxy();
    return new StackPlan(
        LoadedConfig.projectName(loaded.file()),
        used(
            loaded.config().networks(),
            containers.stream().flatMap(container -> container.networks().stream())),
        used(
            loaded.config().volumes(),
            Stream.concat(
                    containers.stream().map(ContainerPlan::mounts),
                    components.stream().map(ComponentPlan::mounts))
                .flatMap(Collection::stream)
                .filter(mount -> !mount.path())
                .map(MountPlan::source)),
        List.copyOf(components),
        proxy == null ? null : new ProxyPlan(proxy.port(), proxy.image()),
        List.copyOf(containers));
  }

  private ContainerPlan container(
      String runtimeName,
      List<Service> services,
      int index,
      Path configFile,
      ResolvedStack resolved,
      Map<String, EarReport> reports,
      String hostPlatform,
      BaseImages baseImages,
      boolean dev) {
    StackConfig config = resolved.config();
    Runtime runtime = config.runtimes().get(runtimeName);
    // Sets, because services may repeat a definition; ConfigRules has rejected conflicting ones.
    var datasources = new LinkedHashSet<DatasourcePlan>();
    for (Service service : services) {
      service.datasources().forEach(ds -> datasources.add(datasource(ds, runtime, resolved)));
    }
    List<DestinationPlan> queues = destinations(services, service -> service.jms().queues());
    List<DestinationPlan> topics = destinations(services, service -> service.jms().topics());
    // Only this profile gives applications the JMS API, which they need for an outside broker too.
    boolean needsJms =
        !queues.isEmpty() || !topics.isEmpty() || !runtime.resourceAdapters().isEmpty();
    List<String> cli =
        Stream.concat(Stream.of(runtime.cli()), services.stream().map(Service::cli))
            .flatMap(Collection::stream)
            .toList();
    String platform = runtime.platform().equals("auto") ? hostPlatform : runtime.platform();
    BaseImage base = baseImages.select(runtime, platform);
    List<DriverPlan> drivers = datasources.stream().map(DatasourcePlan::driver).distinct().toList();
    List<ModulePlan> modules =
        config.modulesOf(runtimeName).stream().map(m -> module(m, resolved)).toList();
    for (ModulePlan module : modules) {
      requireDistinct(
          runtimeName,
          "JAR of module " + module.name(),
          module.jars().stream().map(FilePlan::name).toList());
    }
    requireDistinct(
        runtimeName,
        "module",
        Stream.concat(
                drivers.stream().map(DriverPlan::module),
                modules.stream().filter(m -> m.slot().equals("main")).map(ModulePlan::name))
            .toList());
    List<AdapterPlan> adapters =
        config.runtimes().get(runtimeName).resourceAdapters().stream()
            .map(name -> adapter(name, config.resourceAdapters().get(name), resolved))
            .toList();
    List<ServicePlan> servicePlans =
        services.stream()
            .map(s -> service(s.name(), resolved.services().get(s.name()), reports.get(s.name())))
            .toList();
    requireDistinct(runtimeName, "file", servicePlans.stream().map(ServicePlan::earName).toList());
    var console = config.managementConsole();
    return new ContainerPlan(
        containerName(runtimeName),
        runtime.wildfly(),
        runtime.java(),
        matrix.row(runtime.wildfly()).range(),
        needsJms && !runtime.profile().startsWith("standalone-full")
            ? "standalone-full.xml"
            : runtime.profile(),
        base.name(),
        base.selfBuilt(),
        base.digest(),
        platform,
        config.ports().http() + index,
        config.ports().management() + index,
        dev ? config.ports().debug() + index : null,
        runtime.javaOpts(),
        memory(runtime),
        servicePlans,
        drivers,
        List.copyOf(datasources),
        queues,
        topics,
        cli,
        config.systemPropertiesOf(runtimeName),
        List.copyOf(config.variablesReadBy(runtimeName)),
        config.environmentOf(runtimeName),
        List.copyOf(config.networksOf(runtimeName)),
        runtime.volumes().stream().map(v -> mount(Mount.parse(v), configFile)).toList(),
        console.enabled() ? new ConsoleUser(console.user(), console.password()) : null,
        modules,
        adapters);
  }

  private static ModulePlan module(Module module, ResolvedStack resolved) {
    String[] name = module.name().split(":");
    return new ModulePlan(
        name[0],
        name.length > 1 ? name[1] : "main",
        module.jars().stream()
            .map(jar -> resolved.library("jar", jar))
            .map(jar -> new FilePlan(jar.fileName(), jar.file(), jar.sha256()))
            .toList(),
        module.dependencies().stream()
            .map(dependency -> dependency.split(":"))
            .map(parts -> new DependencyPlan(parts[0], parts.length > 1 ? parts[1] : "main"))
            .toList());
  }

  private static AdapterPlan adapter(String name, ResourceAdapter adapter, ResolvedStack resolved) {
    ResolvedArtifact rar = resolved.library("rar", adapter.artifact());
    return new AdapterPlan(
        name,
        new FilePlan(adapter.deployedAs(), rar.file(), rar.sha256()),
        adapter.transactionSupport(),
        adapter.defaultForBeans(),
        new TreeMap<>(adapter.properties()),
        adapter.connectionFactories().stream()
            .map(factory ->
                new AdapterObjectPlan(
                    factory.name(),
                    factory.jndi(),
                    factory.factoryClass(),
                    new TreeMap<>(factory.properties()),
                    factory.pool().min(),
                    factory.pool().max()))
            .toList(),
        adapter.adminObjects().stream()
            .map(object ->
                new AdapterObjectPlan(
                    object.name(),
                    object.jndi(),
                    object.objectClass(),
                    new TreeMap<>(object.properties()),
                    null,
                    null))
            .toList());
  }

  private static void requireDistinct(String runtime, String what, List<String> names) {
    var seen = new HashSet<String>();
    for (String name : names) {
      if (!seen.add(name)) {
        throw new WfstackException(
            "Runtime '" + runtime + "' would get the " + what + " " + name + " twice");
      }
    }
  }

  public static String containerName(String runtime) {
    return "wf-" + runtime;
  }

  public static ServicePlan service(String name, ResolvedArtifact artifact, EarReport report) {
    return new ServicePlan(
        name,
        artifact.coordinates().version(),
        artifact.source(),
        report.file(),
        artifact.file(),
        artifact.sha256(),
        report.contextRoots().stream().map(EarReport.ContextRoot::path).toList());
  }

  private DatasourcePlan datasource(Datasource ds, Runtime runtime, ResolvedStack resolved) {
    var driver = resolved.config().drivers().get(ds.driver());
    ResolvedArtifact jar =
        resolved
            .drivers()
            .getOrDefault(
                ds.driver() + ":java" + runtime.java(), resolved.drivers().get(ds.driver()));
    var defaults =
        driverDefaults.getOrDefault(driver.driverClass(), new DriverDefaults(null, null));
    var driverPlan =
        new DriverPlan(
            ds.driver(),
            driver.module(),
            driver.driverClass(),
            driver.xaClass(),
            // Every common XA class has setURL.
            Objects.requireNonNullElse(driver.xaUrlProperty(), "URL"),
            driver.validConnectionChecker() != null
                ? driver.validConnectionChecker()
                : defaults.validConnectionChecker(),
            driver.exceptionSorter() != null
                ? driver.exceptionSorter()
                : defaults.exceptionSorter(),
            jar.file().getFileName().toString(),
            jar.file(),
            jar.sha256());
    return new DatasourcePlan(
        ds.name(),
        ds.jndi(),
        driverPlan,
        ds.url(),
        ds.user(),
        ds.password(),
        ds.xa(),
        ds.pool().min(),
        ds.pool().max());
  }

  private static List<DestinationPlan> destinations(
      List<Service> services, Function<Service, List<Destination>> kind) {
    var byName = new TreeMap<String, DestinationPlan>();
    for (Service service : services) {
      for (Destination destination : kind.apply(service)) {
        byName.putIfAbsent(
            destination.name(), new DestinationPlan(destination.name(), destination.jndi()));
      }
    }
    return List.copyOf(byName.values());
  }

  /** Only what a container uses, so nobody has to create an external network for nothing. */
  private static List<ResourcePlan> used(Map<String, Resource> declared, Stream<String> keys) {
    return keys.distinct().sorted().map(key -> resource(key, declared.get(key))).toList();
  }

  private static ResourcePlan resource(String key, Resource resource) {
    String name = resource.name() == null && resource.external() ? key : resource.name();
    return new ResourcePlan(key, name, resource.external());
  }

  static MountPlan mount(Mount mount, Path configFile) {
    return new MountPlan(
        mount.isPath() ? mount.hostPath(configFile) : mount.source(),
        mount.isPath(),
        mount.target(),
        mount.readOnly());
  }

  static int memory(Runtime runtime) {
    if (runtime.memoryLimit() != null) {
      return megabytes(runtime.memoryLimit());
    }
    int heap = 0;
    if (runtime.javaOpts() != null) {
      var matcher = MAX_HEAP.matcher(runtime.javaOpts());
      while (matcher.find()) { // As in Java, the last one counts.
        heap = megabytes(matcher.group(1), matcher.group(2));
      }
    }
    return heap == 0 ? DEFAULT_MEMORY : heap + MEMORY_BESIDE_HEAP;
  }

  /** Of a limit such as 512m or 2g. */
  static int megabytes(String limit) {
    return megabytes(limit.substring(0, limit.length() - 1), limit.substring(limit.length() - 1));
  }

  private static int megabytes(String number, String unit) {
    long value = Long.parseLong(number);
    return Math.toIntExact(
        switch (unit.toLowerCase(java.util.Locale.ROOT)) {
          case "g" -> value * 1024;
          case "m" -> value;
          case "k" -> value / 1024;
          default -> value / (1024 * 1024);
        });
  }
}
