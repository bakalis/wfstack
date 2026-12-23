package com.bakalis.wfstack.cli;

import com.bakalis.wfstack.docker.Deployer;
import com.bakalis.wfstack.docker.DockerCli;
import com.bakalis.wfstack.docker.HealthChecker;
import com.bakalis.wfstack.docker.HostPorts;
import com.bakalis.wfstack.generate.BuildFolderWriter;
import com.bakalis.wfstack.generate.BuildLayout;
import com.bakalis.wfstack.plan.ContainerPlan;
import com.bakalis.wfstack.plan.ProxyPlan;
import com.bakalis.wfstack.plan.StackPlan;
import com.bakalis.wfstack.plan.StackPlan.ResourcePlan;
import com.bakalis.wfstack.util.WfstackException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Predicate;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

@Command(name = "up", description = "Build and start the whole stack.")
final class UpCommand implements Callable<Integer> {
  @ParentCommand WfstackCommand root;
  @Mixin ConfigOptions config;

  @Option(names = "--locked", description = "Deploy exactly what the lock file records")
  boolean locked;

  @Option(names = "--dev", description = "Publish debug ports and do not bake EARs into images")
  boolean dev;

  @Option(names = "--no-build", description = "Fail instead of building a missing image")
  boolean noBuild;

  /** 0 when healthy, 3 when started but unhealthy; 1 for every failure before that. */
  @Override
  public Integer call() {
    var console = root.console();
    var loaded = root.loadConfigForGeneration(config);
    DockerCli docker = root.docker();
    BuildLayout layout = new Pipeline(root, config).generate(loaded, docker, locked, dev);
    var project = new DockerCli.Project(layout.composeFile(), loaded.envFile());

    requireExternal("network", layout.plan().networks(), docker::networkExists);
    requireExternal("volume", layout.plan().volumes(), docker::volumeExists);
    if (root.isOffline()) {
      requireImages(docker, layout);
    }
    HostPorts.requireFree(layout.plan(), docker, project);
    build(docker, project, layout);
    removeOutdated(docker, project, layout.plan());
    try {
      docker.composeUp(project);
    } catch (WfstackException e) {
      if (layout.plan().components().isEmpty()) {
        throw e;
      }
      throw new WfstackException(
          e.getMessage() + ". If a component is unhealthy: wfstack logs <component>", e);
    }
    console.println("Waiting for WildFly to start...");
    var checker = new HealthChecker(docker, project);
    var timeout = Duration.ofSeconds(loaded.config().startupTimeout());
    checker.waitUntilStarted(layout.plan(), timeout);
    if (dev) {
      deploy(layout.plan(), new Deployer(docker, project, timeout));
    }
    var status = checker.check(layout.plan());
    StatusTable.print(console, layout.plan(), status);
    if (status.isHealthy()) {
      return 0;
    }
    console.error("Not everything is running. For a server's log: wfstack logs <service>");
    return 3;
  }

  /** Without this, Compose would try to download them. */
  private static void requireImages(DockerCli docker, BuildLayout layout) {
    for (var component : layout.plan().components()) {
      requireImage(docker, component.image(), component.name());
    }
    var proxy = layout.plan().proxy();
    if (proxy != null && !docker.imageExists(layout.images().get(ProxyPlan.NAME))) {
      requireImage(docker, proxy.image(), "the proxy");
    }
  }

  private static void requireImage(DockerCli docker, String image, String user) {
    if (!docker.imageExists(image)) {
      throw new WfstackException(
          "The image " + image + " of " + user + " is not on this computer, and --offline is set");
    }
  }

  private static void requireExternal(
      String kind, List<ResourcePlan> resources, Predicate<String> exists) {
    for (ResourcePlan resource : resources) {
      if (resource.external() && !exists.test(resource.name())) {
        throw new WfstackException(
            "The external "
                + kind
                + " "
                + resource.name()
                + " does not exist. Start the project that owns it, or run: docker "
                + kind
                + " create "
                + resource.name());
      }
    }
  }

  /** Containers whose EARs differ from their image, which Compose cannot know. */
  private void removeOutdated(DockerCli docker, DockerCli.Project project, StackPlan plan) {
    var folder = new BuildFolderWriter(config.workDir);
    List<String> modified = folder.modifiedContainers();
    List<String> outdated =
        new ArrayList<>(
            plan.containers().stream()
                .map(ContainerPlan::name)
                .filter(name -> dev || modified.contains(name))
                .toList());
    if (plan.proxy() != null && modified.contains(ProxyPlan.NAME)) {
      outdated.add(ProxyPlan.NAME);
    }
    if (!outdated.isEmpty()) {
      docker.composeRemove(project, outdated);
    }
    folder.clearModified();
  }

  private void deploy(StackPlan plan, Deployer deployer) {
    for (ContainerPlan container : plan.containers()) {
      for (var service : container.services()) {
        root.console().println("Deploying " + service.earName() + " to " + container.name());
        String failure = deployer.deploy(container, service, null);
        if (failure != null) {
          root.console().error(service.name() + " was not deployed: " + failure);
        }
      }
    }
  }

  private void build(DockerCli docker, DockerCli.Project project, BuildLayout layout) {
    List<String> missing =
        layout.images().entrySet().stream()
            .filter(image -> !docker.imageExists(image.getValue()))
            .map(Map.Entry::getKey)
            .toList();
    if (missing.isEmpty()) {
      return;
    }
    if (noBuild) {
      throw new WfstackException(
          "--no-build is set, but there is no image yet for " + String.join(", ", missing));
    }
    for (var base : layout.baseImages()) {
      if (!docker.imageExists(base.name())) {
        docker.build(base.folder(), base.name(), base.platform());
      }
    }
    docker.composeBuild(project, missing);
  }
}
