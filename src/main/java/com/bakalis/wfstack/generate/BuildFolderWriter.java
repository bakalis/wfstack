package com.bakalis.wfstack.generate;

import com.bakalis.wfstack.config.Environment;
import com.bakalis.wfstack.generate.BuildLayout.BaseImage;
import com.bakalis.wfstack.plan.ComponentPlan;
import com.bakalis.wfstack.plan.ContainerPlan;
import com.bakalis.wfstack.plan.ContainerPlan.ServicePlan;
import com.bakalis.wfstack.plan.ProxyPlan;
import com.bakalis.wfstack.plan.StackPlan;
import com.bakalis.wfstack.resolve.ResolvedArtifact;
import com.bakalis.wfstack.util.Hashing;
import com.bakalis.wfstack.util.WfstackException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Writes everything Docker needs into the build folder. */
public final class BuildFolderWriter {
  private static final String PLAN_FILE = "plan.json";
  private static final String COMPOSE_FILE = "docker-compose.yml";
  private static final ObjectMapper JSON =
      new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

  /** Seconds between the checks of a component, as in the compose template. */
  private static final int READY_INTERVAL = 5;

  /**
   * What standalone.conf sets besides memory. Setting JAVA_OPTS replaces those values, so they are
   * repeated.
   */
  private static final String DEFAULT_JAVA_OPTS =
      "-Djava.net.preferIPv4Stack=true -Djboss.modules.system.pkgs=org.jboss.byteman"
          + " -Djava.awt.headless=true";

  /** For the compose template. */
  public record Container(
      ContainerPlan plan,
      String image,
      Map<String, String> environment,
      List<String> networks,
      List<Mount> mounts) {}

  /** For the compose template. Every text is ready to print; the platform may be null. */
  public record Component(
      ComponentPlan plan,
      String image,
      Map<String, String> environment,
      List<Mount> mounts,
      List<String> command,
      List<String> ready,
      int retries) {}

  /** For the compose template, with values that are ready to print. */
  public record Mount(String type, String source, String target, boolean readOnly) {}

  /** For the compose template. The name is null when Compose may choose it. */
  public record Resource(String key, String name, boolean external) {}

  private final Renderer renderer = new Renderer();
  private final Path folder;

  public BuildFolderWriter(Path workDir) {
    folder = workDir.toAbsolutePath().normalize().resolve("build");
  }

  /** The function supplies the WildFly tar.gz for a version. */
  public BuildLayout write(StackPlan plan, Function<String, ResolvedArtifact> wildfly) {
    // Resolve before emptying the folder, so a failed download leaves the last build usable.
    var distributions = new TreeMap<String, ResolvedArtifact>();
    for (ContainerPlan container : plan.containers()) {
      if (container.selfBuiltBase()) {
        distributions.computeIfAbsent(container.wildfly(), wildfly);
      }
    }
    var writer = new GeneratedFileWriter(folder);
    var baseImages = new LinkedHashMap<String, BaseImage>();
    var images = new TreeMap<String, String>();
    List<Container> containers = new ArrayList<>();
    for (ContainerPlan container : plan.containers()) {
      String base = container.baseImage() + "@" + container.baseDigest();
      if (container.selfBuiltBase()) {
        base = writeBase(writer, container, distributions, baseImages);
      }
      String image = writeContainer(writer, container, base);
      images.put(container.name(), image);
      containers.add(
          new Container(
              container,
              image,
              environment(container),
              container.networks().stream().map(BuildFolderWriter::yaml).toList(),
              container.mounts().stream().map(BuildFolderWriter::mount).toList()));
    }
    if (plan.proxy() != null) {
      images.put(ProxyPlan.NAME, writeProxy(writer, plan));
    }
    String compose =
        renderer.render(
            "compose/docker-compose.yml",
            Map.of(
                "projectName", plan.projectName(),
                "proxy", plan.proxy() == null ? List.of() : List.of(plan.proxy()),
                "proxyImage", images.getOrDefault(ProxyPlan.NAME, ""),
                "baseImages", baseImages.values(),
                "networks", resources(plan.networks()),
                "volumes", resources(plan.volumes()),
                "components", plan.components().stream().map(BuildFolderWriter::component).toList(),
                "containers", containers));
    Path composeFile = writer.write(COMPOSE_FILE, compose);
    writer.write(PLAN_FILE, json(plan));
    return new BuildLayout(plan, composeFile, List.copyOf(baseImages.values()), images);
  }

  private static String json(StackPlan plan) {
    try {
      return JSON.writeValueAsString(plan);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Writes the proxy's folder and returns its image name, which changes with the content. */
  private String writeProxy(GeneratedFileWriter writer, StackPlan plan) {
    String dockerfile = renderer.render("proxy/Dockerfile", Map.of("image", plan.proxy().image()));
    String conf = proxyConfig(plan);
    writer.write(ProxyPlan.NAME + "/Dockerfile", dockerfile);
    writer.write(ProxyPlan.NAME + "/nginx.conf", conf);
    return "wfstack/proxy:" + Hashing.sha256(dockerfile + "\n" + conf).substring(0, 12);
  }

  private String proxyConfig(StackPlan plan) {
    var routes = plan.routes();
    boolean hasRoot = routes.stream().anyMatch(route -> route.path().equals("/"));
    return renderer.render("proxy/nginx.conf", Map.of("routes", routes, "hasRoot", hasRoot));
  }

  /** Writes the routes of a changed plan, for a proxy that is running. */
  public Path updateProxy(StackPlan plan) {
    Path file = folder.resolve(ProxyPlan.NAME).resolve("nginx.conf");
    writeText(file, proxyConfig(plan));
    return file;
  }

  /** Records what is running after a change to a running container. */
  public void updatePlan(StackPlan plan) {
    writeText(folder.resolve(PLAN_FILE), json(plan));
  }

  /** Remembers that a container no longer matches its image, so the next `up` replaces it. */
  public void markModified(String container) {
    var names = new TreeSet<>(modifiedContainers());
    names.add(container);
    writeText(modifiedFile(), String.join("\n", names) + "\n");
  }

  public List<String> modifiedContainers() {
    try {
      return Files.isRegularFile(modifiedFile()) ? Files.readAllLines(modifiedFile()) : List.of();
    } catch (IOException e) {
      throw new WfstackException("Cannot read " + modifiedFile() + ": " + e.getMessage(), e);
    }
  }

  public void clearModified() {
    try {
      Files.deleteIfExists(modifiedFile());
    } catch (IOException e) {
      throw new WfstackException("Cannot delete " + modifiedFile() + ": " + e.getMessage(), e);
    }
  }

  /** Outside the build folder, which is emptied before each run. */
  private Path modifiedFile() {
    return folder.resolveSibling("redeployed.txt");
  }

  private static void writeText(Path file, String text) {
    try {
      Files.writeString(file, text);
    } catch (IOException e) {
      throw new WfstackException("Cannot write " + file + ": " + e.getMessage(), e);
    }
  }

  /** The plan of the last run. Fails when there is none, or when it belongs to another config. */
  public StackPlan readPlan(String projectName) {
    Path file = folder.resolve(PLAN_FILE);
    if (!Files.isRegularFile(file)) {
      throw new WfstackException("Nothing has been started from " + folder.getParent() + " yet");
    }
    try {
      StackPlan plan = JSON.readValue(file.toFile(), StackPlan.class);
      if (!plan.projectName().equals(projectName)) {
        throw new WfstackException(
            folder
                + " belongs to "
                + plan.projectName()
                + ", not "
                + projectName
                + "; use one --work-dir per config");
      }
      return plan;
    } catch (IOException e) {
      throw new WfstackException("Cannot read " + file + ": " + e.getMessage(), e);
    }
  }

  public Path composeFile() {
    return folder.resolve(COMPOSE_FILE);
  }

  /** Writes the base image's folder once and returns what identifies its content. */
  private String writeBase(
      GeneratedFileWriter writer,
      ContainerPlan container,
      Map<String, ResolvedArtifact> distributions,
      Map<String, BaseImage> baseImages) {
    ResolvedArtifact distribution = distributions.get(container.wildfly());
    String dockerfile =
        renderer.render(
            "base/Dockerfile", Map.of("version", container.wildfly(), "java", container.java()));
    if (!baseImages.containsKey(container.baseImage())) {
      String tag = container.baseImage().substring(container.baseImage().indexOf(':') + 1);
      String name = "base-" + tag;
      writer.write(name + "/Dockerfile", dockerfile);
      writer.copy(distribution.file(), name + "/wildfly-" + container.wildfly() + ".tar.gz");
      baseImages.put(
          container.baseImage(),
          new BaseImage(container.baseImage(), container.platform(), folder.resolve(name)));
    }
    return container.baseImage() + "\n" + dockerfile + "\n" + distribution.sha256();
  }

  /** Writes the container's folder and returns its image name, which changes with the content. */
  private String writeContainer(
      GeneratedFileWriter writer, ContainerPlan container, String baseIdentity) {
    Map<String, Object> values =
        Map.of("c", container, "buildVariables", resolvedInBuild(container));
    String dockerfile = renderer.render("container/Dockerfile", values);
    String cli = renderer.render("cli/" + container.range() + "/configure.cli", values);
    var identity = new StringBuilder();
    String start = renderer.render("container/start.sh", values);
    String deploy = renderer.render("container/deploy.sh", values);
    for (String part :
        List.of(baseIdentity, container.platform(), dockerfile, cli, start, deploy)) {
      identity.append(part).append('\n');
    }
    String target = container.name() + "/";
    writer.write(target + "Dockerfile", dockerfile);
    writer.write(target + "configure.cli", cli);
    writer.write(target + "start.sh", start);
    writer.write(target + "deploy.sh", deploy);
    writer.createFolder(target + "drivers");
    for (var driver : container.drivers()) {
      writer.copy(driver.file(), target + "drivers/" + driver.jarName());
      identity.append(driver.jarName()).append(' ').append(driver.sha256()).append('\n');
    }
    for (var module : container.modules()) {
      String folder = target + "modules/" + module.folder() + "/";
      String xml = renderer.render("container/module.xml", Map.of("m", module));
      writer.write(folder + "module.xml", xml);
      identity.append(xml).append('\n');
      for (var jar : module.jars()) {
        writer.copy(jar.file(), folder + jar.name());
        identity.append(jar.name()).append(' ').append(jar.sha256()).append('\n');
      }
    }
    for (var adapter : container.adapters()) {
      writer.copy(adapter.rar().file(), target + "adapters/" + adapter.rar().name());
      identity.append(adapter.rar().name()).append(' ').append(adapter.rar().sha256()).append('\n');
    }
    writer.createFolder(target + "deployments");
    // With a debug port, the EARs are not part of the image.
    for (var service :
        container.debugPort() == null ? container.services() : List.<ServicePlan>of()) {
      writer.copy(service.file(), target + "deployments/" + service.earName());
      identity.append(service.earName()).append(' ').append(service.sha256()).append('\n');
    }
    return "wfstack/"
        + container.name()
        + ":"
        + Hashing.sha256(identity.toString()).substring(0, 12);
  }

  /**
   * Variables that WildFly looks up while the image is built: adding a system property resolves its
   * value at once, unlike other settings.
   */
  private static Set<String> resolvedInBuild(ContainerPlan container) {
    return Stream.concat(
            container.systemProperties().values().stream(), container.cliLines().stream())
        .flatMap(text -> Environment.namesIn(text).stream())
        .collect(Collectors.toCollection(TreeSet::new));
  }

  private static Component component(ComponentPlan plan) {
    var environment = new TreeMap<String, String>();
    plan.environment().forEach((name, value) -> environment.put(name, composeValue(value)));
    return new Component(
        plan,
        composeValue(plan.image()),
        environment,
        plan.mounts().stream().map(BuildFolderWriter::mount).toList(),
        plan.command().stream().map(BuildFolderWriter::composeValue).toList(),
        plan.ready().stream().map(BuildFolderWriter::composeValue).toList(),
        Math.ceilDiv(plan.startupSeconds(), READY_INTERVAL));
  }

  private static Mount mount(ContainerPlan.MountPlan mount) {
    return new Mount(
        mount.path() ? "bind" : "volume",
        composeValue(mount.source()),
        yaml(mount.target()),
        mount.readOnly());
  }

  private static List<Resource> resources(List<StackPlan.ResourcePlan> plans) {
    return plans.stream()
        .map(plan ->
            new Resource(
                yaml(plan.key()), plan.name() == null ? null : yaml(plan.name()), plan.external()))
        .toList();
  }

  /** Variables as YAML values. Compose fills in ${NAME}, so no secret is written here. */
  private static Map<String, String> environment(ContainerPlan container) {
    var environment = new TreeMap<String, String>();
    container.variables().forEach((name, value) -> environment.put(name, composeValue(value)));
    if (container.javaOpts() != null) {
      environment.put("JAVA_OPTS", composeValue(DEFAULT_JAVA_OPTS + " " + container.javaOpts()));
    }
    if (container.consoleUser() != null) {
      environment.put("WFSTACK_ADMIN_USER", composeValue(container.consoleUser().user()));
      environment.put("WFSTACK_ADMIN_PASSWORD", composeValue(container.consoleUser().password()));
    }
    if (container.debugPort() != null) {
      // Java 8 listens on every address by default, and does not understand the star.
      environment.put("WFSTACK_DEBUG", yaml(container.java() == 8 ? "8787" : "*:8787"));
    }
    container.environment().forEach(name -> environment.put(name, "${" + name + "}"));
    return environment;
  }

  /** Doubles every $ so that Compose keeps it, except in the references, which it fills in. */
  private static String composeValue(String text) {
    String literal = text.replace("$", "$$").replace("$${env:", "${env:");
    return yaml(Environment.rewrite(literal, name -> "${" + name + "}"));
  }

  /** A JSON string is also a YAML string. */
  private static String yaml(String value) {
    try {
      return JSON.writeValueAsString(value);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }
}
