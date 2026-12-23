package com.bakalis.wfstack.plan;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * One WildFly instance with every service assigned to it. The base digest is null for images that
 * are built here or named in the config. The debug port is null except after `up --dev`, whose
 * images contain no EARs. The environment holds names that the server configuration reads; the
 * variables come from the config, with their values.
 */
public record ContainerPlan(
    String name,
    String wildfly,
    int java,
    String range,
    String profile,
    String baseImage,
    boolean selfBuiltBase,
    String baseDigest,
    String platform,
    int httpPort,
    int managementPort,
    Integer debugPort,
    String javaOpts,
    int memoryMegabytes,
    List<ServicePlan> services,
    List<DriverPlan> drivers,
    List<DatasourcePlan> datasources,
    List<DestinationPlan> queues,
    List<DestinationPlan> topics,
    List<String> cliLines,
    Map<String, String> systemProperties,
    List<String> environment,
    Map<String, String> variables,
    List<String> networks,
    List<MountPlan> mounts,
    ConsoleUser consoleUser,
    List<ModulePlan> modules,
    List<AdapterPlan> adapters) {

  public ContainerPlan {
    // A plan.json from before there were modules and resource adapters.
    modules = Objects.requireNonNullElse(modules, List.of());
    adapters = Objects.requireNonNullElse(adapters, List.of());
  }

  public ContainerPlan withServices(List<ServicePlan> replacement) {
    return new ContainerPlan(
        name,
        wildfly,
        java,
        range,
        profile,
        baseImage,
        selfBuiltBase,
        baseDigest,
        platform,
        httpPort,
        managementPort,
        debugPort,
        javaOpts,
        memoryMegabytes,
        replacement,
        drivers,
        datasources,
        queues,
        topics,
        cliLines,
        systemProperties,
        environment,
        variables,
        networks,
        mounts,
        consoleUser,
        modules,
        adapters);
  }

  /** The source is an absolute path on this computer, or else the key of a volume. */
  public record MountPlan(String source, boolean path, String target, boolean readOnly) {}

  /** Login for the admin console, as ${env:NAME} references. The plan has null without one. */
  public record ConsoleUser(String user, String password) {}

  public record ServicePlan(
      String name,
      String version,
      String source,
      String earName,
      Path file,
      String sha256,
      List<String> contextRoots) {}

  /** Optional values are null. */
  public record DriverPlan(
      String name,
      String module,
      String driverClass,
      String xaClass,
      String xaUrlProperty,
      String validConnectionChecker,
      String exceptionSorter,
      String jarName,
      Path file,
      String sha256) {}

  /** Optional values are null. */
  public record DatasourcePlan(
      String name,
      String jndi,
      DriverPlan driver,
      String url,
      String user,
      String password,
      boolean xa,
      Integer minPoolSize,
      Integer maxPoolSize) {}

  /** A file that is copied into the image under the given name. */
  public record FilePlan(String name, Path file, String sha256) {}

  public record ModulePlan(
      String name, String slot, List<FilePlan> jars, List<DependencyPlan> dependencies) {
    /** Below WildFly's folder for modules. */
    public String folder() {
      return name.replace('.', '/') + "/" + slot;
    }
  }

  public record DependencyPlan(String name, String slot) {}

  /** Optional values are null. Property values keep their references. */
  public record AdapterPlan(
      String name,
      FilePlan rar,
      String transactionSupport,
      boolean defaultForBeans,
      Map<String, String> properties,
      List<AdapterObjectPlan> connectionFactories,
      List<AdapterObjectPlan> adminObjects) {}

  /** A connection factory or an admin object, which has no pool sizes. */
  public record AdapterObjectPlan(
      String name,
      String jndi,
      String objectClass,
      Map<String, String> properties,
      Integer minPoolSize,
      Integer maxPoolSize) {}

  public record DestinationPlan(String name, List<String> jndi) {}
}
