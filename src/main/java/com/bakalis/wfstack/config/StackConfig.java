package com.bakalis.wfstack.config;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The config file. Values that are read when the containers start still contain their {@code
 * ${env:NAME}} references; all others are filled in. See {@link EnvironmentReferences}.
 */
public record StackConfig(
    Nexus nexus,
    String localRepository,
    Integer startupTimeout,
    Ports ports,
    ManagementConsole managementConsole,
    Proxy proxy,
    Messaging messaging,
    WildflyDistribution wildflyDistribution,
    Map<String, String> environment,
    Map<String, Resource> networks,
    Map<String, Resource> volumes,
    Map<String, Component> components,
    Map<String, Runtime> runtimes,
    Map<String, Driver> drivers,
    Map<String, Module> modules,
    Map<String, ResourceAdapter> resourceAdapters,
    List<Service> services) {

  public StackConfig {
    nexus = Objects.requireNonNullElse(nexus, new Nexus(null, null, false, null));
    localRepository = Objects.requireNonNullElse(localRepository, "auto");
    startupTimeout = Objects.requireNonNullElse(startupTimeout, 300);
    ports = Objects.requireNonNullElse(ports, new Ports(null, null, null));
    managementConsole =
        Objects.requireNonNullElse(managementConsole, new ManagementConsole(false, null, null));
    messaging = Objects.requireNonNullElse(messaging, new Messaging(null));
    wildflyDistribution =
        Objects.requireNonNullElse(wildflyDistribution, new WildflyDistribution(null, null));
    environment = Objects.requireNonNullElse(environment, Map.of());
    networks = resources(networks);
    volumes = resources(volumes);
    components = new TreeMap<>(Objects.requireNonNullElse(components, Map.of()));
    drivers = Objects.requireNonNullElse(drivers, Map.of());
    modules = Objects.requireNonNullElse(modules, Map.of());
    resourceAdapters = Objects.requireNonNullElse(resourceAdapters, Map.of());
  }

  /** One address for all services; null in the config when there is none. */
  public record Proxy(int port, String image) {
    public Proxy {
      image = Objects.requireNonNullElse(image, "nginx:1.30-alpine");
    }
  }

  /** A name without settings, as in "backend:", is a null in YAML. */
  private static Map<String, Resource> resources(Map<String, Resource> declared) {
    var resources = new TreeMap<String, Resource>();
    if (declared != null) {
      declared.forEach((name, resource) ->
          resources.put(name, Objects.requireNonNullElse(resource, new Resource(false, null))));
    }
    return resources;
  }

  /** What a runtime's container gets: a service's value wins over the runtime's and the stack's. */
  public Map<String, String> environmentOf(String runtime) {
    var merged = new TreeMap<>(environment);
    merged.putAll(runtimes.get(runtime).environment());
    servicesOn(runtime).forEach(service -> merged.putAll(service.environment()));
    return merged;
  }

  /** A runtime joins every declared network unless it has a list of its own. */
  public Collection<String> networksOf(String runtime) {
    return Objects.requireNonNullElse(runtimes.get(runtime).networks(), networks.keySet());
  }

  /** Java system properties of a runtime's server. ConfigRules has rejected conflicting ones. */
  public Map<String, String> systemPropertiesOf(String runtime) {
    var merged = new TreeMap<String, String>();
    servicesOn(runtime).forEach(service -> merged.putAll(service.systemProperties()));
    return merged;
  }

  /** The service must exist. */
  public Service service(String name) {
    return services.stream().filter(s -> s.name().equals(name)).findFirst().orElseThrow();
  }

  public List<Module> modulesOf(String runtime) {
    return runtimes.get(runtime).modules().stream().map(modules::get).toList();
  }

  public List<ResourceAdapter> resourceAdaptersOf(String runtime) {
    return runtimes.get(runtime).resourceAdapters().stream().map(resourceAdapters::get).toList();
  }

  /** Variables that the server configuration reads when WildFly starts. */
  public Set<String> variablesReadBy(String runtime) {
    Stream<String> ofServices =
        servicesOn(runtime)
            .flatMap(service ->
                Stream.concat(
                    Stream.concat(
                        service.cli().stream(), service.systemProperties().values().stream()),
                    service.datasources().stream()
                        .flatMap(ds -> Stream.of(ds.jndi(), ds.url(), ds.user(), ds.password()))));
    Stream<String> ofAdapters =
        runtimes.get(runtime).resourceAdapters().stream()
            .map(resourceAdapters::get)
            // ConfigRules reports a name that does not exist.
            .filter(Objects::nonNull)
            .flatMap(ResourceAdapter::propertyValues);
    return Stream.of(runtimes.get(runtime).cli().stream(), ofAdapters, ofServices)
        .flatMap(texts -> texts)
        .filter(Objects::nonNull)
        .flatMap(text -> Environment.namesIn(text).stream())
        .collect(Collectors.toCollection(TreeSet::new));
  }

  private Stream<Service> servicesOn(String runtime) {
    return services.stream().filter(service -> service.runtime().equals(runtime));
  }

  /** Connects all containers of the stack; always there. */
  public static final String OWN_NETWORK = "wfstack";

  /** A Docker network or volume. An external one exists already and is never created or removed. */
  public record Resource(boolean external, String name) {}

  public record Nexus(
      List<Repository> repositories,
      Credentials credentials,
      boolean allowInsecureHttp,
      List<String> excludeVersions) {
    public Nexus {
      repositories = Objects.requireNonNullElse(repositories, List.of());
      excludeVersions = Objects.requireNonNullElse(excludeVersions, List.of());
    }
  }

  /** Written as a plain URL, or with an id for the mirrors in settings.xml to refer to. */
  public record Repository(String id, String url) {
    @JsonCreator
    public Repository(@JsonProperty("id") String id, @JsonProperty("url") String url) {
      this.id = id;
      this.url = url;
    }

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    static Repository of(String url) {
      return new Repository(null, url);
    }
  }

  /** Exactly one of the two is set. */
  public record Credentials(String fromSettingsXml, EnvCredentials env) {}

  /** Names of environment variables, not values. */
  public record EnvCredentials(String user, String password) {}

  public record Ports(Integer http, Integer management, Integer debug) {
    public Ports {
      http = Objects.requireNonNullElse(http, 8080);
      management = Objects.requireNonNullElse(management, 9990);
      debug = Objects.requireNonNullElse(debug, 8787);
    }
  }

  public record ManagementConsole(boolean enabled, String user, String password) {}

  public enum MessagingMode {
    @JsonProperty("embedded")
    EMBEDDED,
    @JsonProperty("broker")
    BROKER
  }

  public record Messaging(MessagingMode mode) {
    public Messaging {
      mode = Objects.requireNonNullElse(mode, MessagingMode.EMBEDDED);
    }
  }

  /** Where WildFly itself comes from; {version} is filled in. At most one of the two is set. */
  public record WildflyDistribution(String gav, String url) {}

  public record Runtime(
      String wildfly,
      int java,
      String profile,
      String image,
      String platform,
      String javaOpts,
      String memoryLimit,
      Map<String, String> environment,
      List<String> networks,
      List<String> volumes,
      List<String> modules,
      List<String> resourceAdapters,
      List<String> cli) {
    public Runtime {
      modules = Objects.requireNonNullElse(modules, List.of());
      resourceAdapters = Objects.requireNonNullElse(resourceAdapters, List.of());
      environment = Objects.requireNonNullElse(environment, Map.of());
      volumes = Objects.requireNonNullElse(volumes, List.of());
      profile = Objects.requireNonNullElse(profile, "standalone.xml");
      platform = Objects.requireNonNullElse(platform, "auto");
      cli = Objects.requireNonNullElse(cli, List.of());
    }
  }

  /** Something that runs next to the servers, such as a database. */
  public record Component(
      String type,
      String image,
      String platform,
      Integer port,
      List<String> publish,
      Map<String, String> environment,
      List<String> volumes,
      List<String> command,
      List<String> ready,
      String memoryLimit) {
    public Component {
      publish = Objects.requireNonNullElse(publish, List.of());
      environment = Objects.requireNonNullElse(environment, Map.of());
      volumes = Objects.requireNonNullElse(volumes, List.of());
      command = Objects.requireNonNullElse(command, List.of());
      ready = Objects.requireNonNullElse(ready, List.of());
    }
  }

  public record Driver(
      String gav,
      Map<String, String> overrides,
      String module,
      @JsonProperty("class") String driverClass,
      String xaClass,
      String xaUrlProperty,
      String validConnectionChecker,
      String exceptionSorter) {
    public Driver {
      overrides = Objects.requireNonNullElse(overrides, Map.of());
    }
  }

  /** A server module: JARs that applications can depend on. The name may end with ":slot". */
  public record Module(String name, List<String> jars, List<String> dependencies) {
    public Module {
      dependencies = Objects.requireNonNullElse(dependencies, List.of());
    }
  }

  /** A RAR with its settings. The artifact is a path or Maven coordinates. */
  public record ResourceAdapter(
      String artifact,
      String fileName,
      String transactionSupport,
      boolean defaultForBeans,
      Map<String, String> properties,
      List<ConnectionFactory> connectionFactories,
      List<AdminObject> adminObjects) {
    public ResourceAdapter {
      properties = Objects.requireNonNullElse(properties, Map.of());
      connectionFactories = Objects.requireNonNullElse(connectionFactories, List.of());
      adminObjects = Objects.requireNonNullElse(adminObjects, List.of());
    }

    /** The name that applications use in "deployment.NAME". */
    public String deployedAs() {
      if (fileName != null) {
        return fileName;
      }
      return HostPath.isPath(artifact)
          ? artifact.substring(Math.max(artifact.lastIndexOf('/'), artifact.lastIndexOf('\\')) + 1)
          : artifact.split(":")[1] + ".rar";
    }

    public Stream<String> jndiNames() {
      return Stream.concat(
          connectionFactories.stream().map(ConnectionFactory::jndi),
          adminObjects.stream().map(AdminObject::jndi));
    }

    Stream<String> propertyValues() {
      return Stream.of(
              Stream.of(properties),
              connectionFactories.stream().map(ConnectionFactory::properties),
              adminObjects.stream().map(AdminObject::properties))
          .flatMap(maps -> maps)
          .flatMap(map -> map.values().stream());
    }
  }

  public record ConnectionFactory(
      String name,
      String jndi,
      @JsonProperty("class") String factoryClass,
      Map<String, String> properties,
      Pool pool) {
    public ConnectionFactory {
      properties = Objects.requireNonNullElse(properties, Map.of());
      pool = Objects.requireNonNullElse(pool, new Pool(null, null));
    }
  }

  /** Something the adapter puts into JNDI, such as a queue. */
  public record AdminObject(
      String name,
      String jndi,
      @JsonProperty("class") String objectClass,
      Map<String, String> properties) {
    public AdminObject {
      properties = Objects.requireNonNullElse(properties, Map.of());
    }
  }

  public enum ServiceType {
    @JsonProperty("ear")
    EAR,
    @JsonProperty("war")
    WAR;

    public String extension() {
      return name().toLowerCase(java.util.Locale.ROOT);
    }
  }

  /** The version is null for the latest release, also when the config says "latest". */
  public record Service(
      String name,
      String artifact,
      ServiceType type,
      String fileName,
      String version,
      String runtime,
      List<Datasource> datasources,
      Jms jms,
      Map<String, String> environment,
      Map<String, String> systemProperties,
      List<String> cli) {
    public Service {
      type = Objects.requireNonNullElse(type, ServiceType.EAR);
      version = "latest".equalsIgnoreCase(version) ? null : version;
      systemProperties = Objects.requireNonNullElse(systemProperties, Map.of());
      environment = Objects.requireNonNullElse(environment, Map.of());
      datasources = Objects.requireNonNullElse(datasources, List.of());
      jms = Objects.requireNonNullElse(jms, new Jms(null, null));
      cli = Objects.requireNonNullElse(cli, List.of());
    }

    /**
     * The file name in the server. WildFly derives a WAR's context root from it, so there it has no
     * version.
     */
    public String deployedAs(String artifactFile) {
      if (fileName != null) {
        return fileName;
      }
      return type == ServiceType.WAR ? artifact.split(":")[1] + ".war" : artifactFile;
    }
  }

  public record Datasource(
      String name,
      String jndi,
      String driver,
      String url,
      String user,
      String password,
      boolean xa,
      Pool pool) {
    public Datasource {
      pool = Objects.requireNonNullElse(pool, new Pool(null, null));
    }
  }

  /** WildFly's own defaults apply to a value that is null. */
  public record Pool(Integer min, Integer max) {}

  public record Jms(List<Destination> queues, List<Destination> topics) {
    public Jms {
      queues = Objects.requireNonNullElse(queues, List.of());
      topics = Objects.requireNonNullElse(topics, List.of());
    }
  }

  public record Destination(String name, List<String> jndi) {}
}
