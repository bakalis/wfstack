package com.bakalis.wfstack.config;

import com.bakalis.wfstack.compat.Finding;
import com.bakalis.wfstack.compat.Finding.Level;
import com.bakalis.wfstack.config.StackConfig.Datasource;
import com.bakalis.wfstack.config.StackConfig.Destination;
import com.bakalis.wfstack.config.StackConfig.Service;
import com.bakalis.wfstack.plan.ComponentType;
import com.bakalis.wfstack.plan.ProxyPlan;
import com.bakalis.wfstack.util.Urls;
import com.bakalis.wfstack.util.WfstackException;
import com.fasterxml.jackson.core.JsonPointer;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

/** Rules that link several places of the config, or that need the environment. */
final class ConfigRules {
  private record Owner(String service, Object settings) {}

  /** Set by wfstack itself in the generated files. */
  private static final Pattern RESERVED =
      Pattern.compile("JAVA_OPTS|JBOSS_HOME|LAUNCH_JBOSS_IN_BACKGROUND|WFSTACK_.*");

  private static final Pattern SECRET_NAME =
      Pattern.compile("(?i).*(PASS|PASSWORD|PASSWD|SECRET|TOKEN)");

  /** The name becomes part of a path in the image and in module.xml. */
  private static final Pattern SAFE_FILE_NAME = Pattern.compile("[A-Za-z0-9._+-]+");

  /** Mounting over these, or over a parent, would hide what wfstack puts there. */
  private static final List<Path> GENERATED =
      Stream.of("deployments", "configuration")
          .map(name -> Path.of("/opt/jboss/wildfly/standalone", name))
          .toList();

  private final Path file;
  private final YamlDocument document;
  private final StackConfig config;
  private final Environment environment;
  private final Level literalSecrets;
  private final List<Finding> findings = new ArrayList<>();

  ConfigRules(
      Path file,
      YamlDocument document,
      StackConfig config,
      Environment environment,
      Level literalSecrets) {
    this.file = file;
    this.literalSecrets = literalSecrets;
    this.document = document;
    this.config = config;
    this.environment = environment;
  }

  List<Finding> check() {
    nexus();
    if (config.managementConsole().enabled()) {
      secret("/managementConsole/user", config.managementConsole().user());
      secret("/managementConsole/password", config.managementConsole().password());
    }
    services();
    variables("/environment", config.environment(), config.runtimes().keySet());
    if (config.networks().containsKey(StackConfig.OWN_NETWORK)) {
      error(
          "/networks/" + StackConfig.OWN_NETWORK,
          "this name is taken by the network that connects all containers of the stack");
    }
    config.runtimes().forEach(this::runtime);
    config.components().forEach(this::component);
    proxy();
    config.modules().forEach(this::module);
    config.resourceAdapters().forEach(this::resourceAdapter);
    return List.copyOf(findings);
  }

  private void variable(JsonPointer at, String name) {
    if (!environment.isSet(name)) {
      error(at, Environment.notSet(name));
    }
  }

  private void nexus() {
    var nexus = config.nexus();
    boolean credentials = nexus.credentials() != null;
    if (credentials && nexus.credentials().env() != null) {
      var env = nexus.credentials().env();
      variable(JsonPointer.compile("/nexus/credentials/env/user"), env.user());
      variable(JsonPointer.compile("/nexus/credentials/env/password"), env.password());
    }
    for (int i = 0; i < nexus.repositories().size(); i++) {
      repository("/nexus/repositories/" + i, nexus.repositories().get(i), credentials);
    }
    for (int i = 0; i < nexus.excludeVersions().size(); i++) {
      try {
        Pattern.compile(nexus.excludeVersions().get(i));
      } catch (PatternSyntaxException e) {
        error(
            "/nexus/excludeVersions/" + i, "not a valid regular expression: " + e.getDescription());
      }
    }
  }

  private void repository(String at, StackConfig.Repository repository, boolean credentials) {
    String where = document.root().at(at).isObject() ? at + "/url" : at;
    String url = repository.url();
    String problem = Urls.repositoryProblem(url);
    if (problem != null) {
      error(where, problem);
    } else if (credentials
        && !config.nexus().allowInsecureHttp()
        && Urls.isUnencrypted(URI.create(url))) {
      error(
          where,
          "the login would be sent unencrypted; use https, or set nexus.allowInsecureHttp: true "
              + "to accept that");
    }
  }

  private void runtime(String name, StackConfig.Runtime runtime) {
    String at = "/runtimes/" + name;
    variables(at + "/environment", runtime.environment(), Set.of(name));
    if (runtime.networks() != null) {
      for (int i = 0; i < runtime.networks().size(); i++) {
        if (!config.networks().containsKey(runtime.networks().get(i))) {
          error(at + "/networks/" + i, "no network named '" + runtime.networks().get(i) + "'");
        }
      }
    }
    mounts(at, runtime.volumes(), GENERATED);
    modulesOf(at, runtime);
    adaptersOf(at, name, runtime);
  }

  private void modulesOf(String at, StackConfig.Runtime runtime) {
    Set<String> names = new HashSet<>();
    for (int i = 0; i < runtime.modules().size(); i++) {
      String key = runtime.modules().get(i);
      var module = config.modules().get(key);
      if (module == null) {
        error(at + "/modules/" + i, "no module named '" + key + "'");
      } else if (!names.add(module.name())) {
        error(at + "/modules/" + i, "another module of this runtime is also " + module.name());
      }
    }
  }

  private void adaptersOf(String at, String runtimeName, StackConfig.Runtime runtime) {
    Map<String, String> jndiOwners = new HashMap<>();
    for (Service service : config.services()) {
      if (service.runtime().equals(runtimeName)) {
        String owner = "service '" + service.name() + "'";
        service.datasources().forEach(ds -> jndiOwners.put(ds.jndi(), owner));
        Stream.concat(service.jms().queues().stream(), service.jms().topics().stream())
            .flatMap(destination -> destination.jndi().stream())
            .forEach(jndi -> jndiOwners.put(jndi, owner));
      }
    }
    Set<String> files = new HashSet<>();
    boolean hasDefault = false;
    for (int i = 0; i < runtime.resourceAdapters().size(); i++) {
      String key = runtime.resourceAdapters().get(i);
      String where = at + "/resourceAdapters/" + i;
      var adapter = config.resourceAdapters().get(key);
      if (adapter == null) {
        error(where, "no resource adapter named '" + key + "'");
        continue;
      }
      if (!files.add(adapter.deployedAs())) {
        error(where, "another adapter of this runtime is also " + adapter.deployedAs());
      }
      if (adapter.defaultForBeans() && hasDefault) {
        error(where, "only one adapter of a runtime can have defaultForBeans: true");
      }
      hasDefault |= adapter.defaultForBeans();
      adapter
          .jndiNames()
          .forEach(jndi -> {
            String owner = jndiOwners.putIfAbsent(jndi, "resource adapter '" + key + "'");
            if (owner != null) {
              error(where, "'" + jndi + "' is already declared by " + owner);
            }
          });
    }
  }

  private void module(String key, StackConfig.Module module) {
    for (int i = 0; i < module.jars().size(); i++) {
      file("/modules/" + key + "/jars/" + i, module.jars().get(i));
    }
  }

  private void resourceAdapter(String key, StackConfig.ResourceAdapter adapter) {
    String at = "/resourceAdapters/" + key;
    file(at + "/artifact", adapter.artifact());
    properties(at, adapter.properties());
    Set<String> names = new HashSet<>();
    for (int i = 0; i < adapter.connectionFactories().size(); i++) {
      var factory = adapter.connectionFactories().get(i);
      String where = at + "/connectionFactories/" + i;
      if (!names.add(factory.name())) {
        error(where + "/name", "'" + factory.name() + "' is used twice");
      }
      pool(where, factory.pool());
      properties(where, factory.properties());
    }
    names.clear();
    for (int i = 0; i < adapter.adminObjects().size(); i++) {
      var object = adapter.adminObjects().get(i);
      String where = at + "/adminObjects/" + i;
      if (!names.add(object.name())) {
        error(where + "/name", "'" + object.name() + "' is used twice");
      }
      properties(where, object.properties());
    }
  }

  private void file(String at, String source) {
    if (HostPath.isPath(source)) {
      Path path = HostPath.resolve(source, file);
      if (!Files.isRegularFile(path)) {
        error(at, "there is no file " + path + " on this computer");
      } else if (!SAFE_FILE_NAME.matcher(path.getFileName().toString()).matches()) {
        error(at, "the file name may only have letters, digits and . _ + -");
      }
    }
  }

  private void properties(String at, Map<String, String> properties) {
    properties.forEach((name, value) -> literalSecret(at + "/properties/" + name, name, value));
  }

  private void literalSecret(String at, String name, String value) {
    if (SECRET_NAME.matcher(name).matches() && Environment.namesIn(value).isEmpty()) {
      add(
          Level.WARNING,
          JsonPointer.compile(at),
          "looks like a secret written as a literal value; use ${env:NAME}");
    }
  }

  /** The proxy's container and its log need a name of their own. */
  private void proxy() {
    if (config.proxy() == null) {
      return;
    }
    String taken = "with proxy: set, this name is taken by the proxy";
    if (config.components().containsKey(ProxyPlan.NAME)) {
      error("/components/" + ProxyPlan.NAME, taken);
    }
    for (int i = 0; i < config.services().size(); i++) {
      if (config.services().get(i).name().equals(ProxyPlan.NAME)) {
        error("/services/" + i + "/name", taken);
      }
    }
  }

  private void component(String name, StackConfig.Component component) {
    String at = "/components/" + name;
    if (name.startsWith("wf-")) {
      error(at, "names that start with wf- are for the WildFly containers");
    }
    ComponentType.of(component).problems(component).forEach(problem -> error(at, problem));
    variables(at + "/environment", component.environment(), Set.of());
    mounts(at, component.volumes(), List.of());
  }

  private void mounts(String at, List<String> volumes, List<Path> generated) {
    Set<String> targets = new HashSet<>();
    for (int i = 0; i < volumes.size(); i++) {
      mount(at + "/volumes/" + i, Mount.parse(volumes.get(i)), targets, generated);
    }
  }

  private void mount(String at, Mount mount, Set<String> targets, List<Path> generated) {
    if (mount == null) {
      error(at, "write it as source:/path/in/container, with :ro at the end for read-only");
      return;
    }
    Path target = Path.of(mount.target()).normalize();
    if (!targets.add(target.toString())) {
      error(at, mount.target() + " is used twice");
    }
    if (generated.stream().anyMatch(path -> path.startsWith(target))) {
      error(at, "mounting over " + mount.target() + " would hide files that wfstack puts there");
    }
    if (!mount.isPath()) {
      if (!config.volumes().containsKey(mount.source())) {
        error(
            at,
            "no volume named '"
                + mount.source()
                + "'; declare it under volumes, or start a path with ./");
      }
      return;
    }
    try {
      Path source = Path.of(environment.expand(mount.hostPath(file)));
      if (!source.isAbsolute()) {
        error(at, "the path in the variable must be absolute, not " + source);
      } else if (!Files.exists(source)) {
        error(at, "there is no " + source + " on this computer");
      }
    } catch (WfstackException e) {
      // The unset variable is already reported.
    } catch (InvalidPathException e) {
      error(at, "not a valid path: " + mount.source());
    }
  }

  private void reserved(String at, String name) {
    if (name.equals("JAVA_OPTS")) {
      error(at, "use javaOpts of the runtime instead");
    } else if (RESERVED.matcher(name).matches()) {
      error(at, "this variable is set by wfstack");
    }
  }

  private void variables(String at, Map<String, String> variables, Set<String> runtimes) {
    variables.forEach((name, value) -> {
      String where = at + "/" + name;
      if (!at.startsWith("/components/")) {
        reserved(where, name);
      }

      literalSecret(where, name, value);
      for (String runtime : runtimes) {
        if (!value.equals("${env:" + name + "}")
            && config.variablesReadBy(runtime).contains(name)) {
          error(
              where,
              "the datasources, resource adapters or cli lines of runtime '"
                  + runtime
                  + "' use ${env:"
                  + name
                  + "}, which would get this value instead; choose another name");
        }
      }
    });
  }

  private void services() {
    Set<String> names = new HashSet<>();
    Map<String, Owner> jndiOwners = new HashMap<>();
    Map<String, Owner> nameOwners = new HashMap<>();
    for (int i = 0; i < config.services().size(); i++) {
      Service service = config.services().get(i);
      String at = "/services/" + i;
      if (!names.add(service.name())) {
        error(at + "/name", "service name '" + service.name() + "' is used twice");
      }
      String extension = "." + service.type().extension();
      if (service.fileName() != null && !service.fileName().endsWith(extension)) {
        error(at + "/fileName", "must end with " + extension + ", the type of the service");
      }
      if (!config.runtimes().containsKey(service.runtime())) {
        error(at + "/runtime", "no runtime named '" + service.runtime() + "'");
      }
      if (service.version() == null && config.nexus().repositories().isEmpty()) {
        error(
            at, "service '" + service.name() + "' has no version, which needs nexus.repositories");
      }
      String scope = service.runtime() + " ";
      variables(
          at + "/environment",
          service.environment(),
          config.runtimes().containsKey(service.runtime()) ? Set.of(service.runtime()) : Set.of());
      service
          .environment()
          .forEach((name, value) ->
              claim(
                  nameOwners,
                  scope + "env " + name,
                  service,
                  value,
                  at + "/environment/" + name,
                  name));
      service
          .systemProperties()
          .forEach((name, value) ->
              claim(
                  nameOwners,
                  scope + "property " + name,
                  service,
                  value,
                  at + "/systemProperties/" + name,
                  name));
      for (int d = 0; d < service.datasources().size(); d++) {
        Datasource datasource = service.datasources().get(d);
        String dsAt = at + "/datasources/" + d;
        datasource(dsAt, datasource);
        claim(
            jndiOwners,
            scope + datasource.jndi(),
            service,
            datasource,
            dsAt + "/jndi",
            datasource.jndi());
        claim(
            nameOwners,
            scope + "ds " + datasource.name(),
            service,
            datasource,
            dsAt + "/name",
            datasource.name());
      }
      destinations(service, "queue", service.jms().queues(), scope, at, jndiOwners, nameOwners);
      destinations(service, "topic", service.jms().topics(), scope, at, jndiOwners, nameOwners);
    }
  }

  private void destinations(
      Service service,
      String kind,
      List<Destination> destinations,
      String scope,
      String serviceAt,
      Map<String, Owner> jndiOwners,
      Map<String, Owner> nameOwners) {
    for (int i = 0; i < destinations.size(); i++) {
      Destination destination = destinations.get(i);
      String at = serviceAt + "/jms/" + kind + "s/" + i;
      // The order of the JNDI names has no meaning.
      Object settings = List.of(kind, destination.name(), Set.copyOf(destination.jndi()));
      for (int j = 0; j < destination.jndi().size(); j++) {
        String jndi = destination.jndi().get(j);
        claim(jndiOwners, scope + jndi, service, settings, at + "/jndi/" + j, jndi);
      }
      claim(
          nameOwners,
          scope + kind + " " + destination.name(),
          service,
          settings,
          at + "/name",
          destination.name());
    }
  }

  private void claim(
      Map<String, Owner> owners,
      String key,
      Service service,
      Object settings,
      String at,
      String shown) {
    Owner first = owners.putIfAbsent(key, new Owner(service.name(), settings));
    if (first != null && !first.settings().equals(settings)) {
      error(
          at,
          "'"
              + shown
              + "' is already declared with different settings by service '"
              + first.service()
              + "' on runtime '"
              + service.runtime()
              + "'");
    }
  }

  private void datasource(String at, Datasource datasource) {
    var driver = config.drivers().get(datasource.driver());
    if (driver == null) {
      error(at + "/driver", "no driver named '" + datasource.driver() + "'");
    } else if (datasource.xa() && driver.xaClass() == null) {
      error(at + "/xa", "driver '" + datasource.driver() + "' has no xaClass");
    }
    pool(at, datasource.pool());
    secret(at + "/user", datasource.user());
    secret(at + "/password", datasource.password());
  }

  private void pool(String at, StackConfig.Pool pool) {
    if (pool.min() != null && pool.max() != null && pool.min() > pool.max()) {
      error(at + "/pool", "min is greater than max");
    }
  }

  /** The value itself is never shown. */
  private void secret(String at, String value) {
    if (value == null) {
      return;
    }
    for (String name : environment.emptyIn(value)) {
      add(
          Level.WARNING,
          JsonPointer.compile(at),
          "environment variable " + name + " is empty, so the login will probably fail");
    }
    if (!Environment.isReference(value)) {
      String message =
          literalSecrets == Level.ERROR
              ? "is a literal value; write it as ${env:NAME}"
              : "is a literal value; `up` will require ${env:NAME}";
      add(literalSecrets, JsonPointer.compile(at), message);
    }
  }

  private void error(String at, String message) {
    error(JsonPointer.compile(at), message);
  }

  private void error(JsonPointer at, String message) {
    add(Level.ERROR, at, message);
  }

  private void add(Level level, JsonPointer at, String message) {
    findings.add(
        new Finding(level, ConfigLoader.describe(at) + ": " + message, document.locate(at)));
  }
}
