package com.bakalis.wfstack.cli;

import com.bakalis.wfstack.config.LoadedConfig;
import com.bakalis.wfstack.docker.Deployer;
import com.bakalis.wfstack.docker.DockerCli;
import com.bakalis.wfstack.docker.HealthChecker;
import com.bakalis.wfstack.generate.BuildFolderWriter;
import com.bakalis.wfstack.plan.ContainerPlan;
import com.bakalis.wfstack.plan.ContainerPlan.ServicePlan;
import com.bakalis.wfstack.plan.Planner;
import com.bakalis.wfstack.plan.ProxyPlan;
import com.bakalis.wfstack.plan.StackPlan;
import com.bakalis.wfstack.resolve.LockFile;
import com.bakalis.wfstack.util.WfstackException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

@Command(
    name = "redeploy",
    description = {
      "Replace one service's EAR or WAR in its running container.",
      "Other changes to the config, such as a new datasource, need `up`."
    })
final class RedeployCommand implements Callable<Integer> {
  @ParentCommand WfstackCommand root;
  @Mixin ConfigOptions config;

  @Option(names = "--locked", description = "Deploy exactly what the lock file records")
  boolean locked;

  @Parameters(paramLabel = "<service>", description = "Service name from the config")
  String service;

  /** 0 when the service is deployed, 1 when not. */
  @Override
  public Integer call() {
    var console = root.console();
    var loaded = root.loadUsableConfig(config);
    var lockFile = loaded.lockFile();
    var artifact =
        root.resolver(loaded, config)
            .resolveService(service, locked ? LockFile.read(lockFile) : null);

    var stack = root.startedStack(config);
    var docker = root.docker();
    ContainerPlan container = container(loaded, stack.plan());
    var checker = new HealthChecker(docker, stack.project());
    var only = stack.plan().only(container.withServices(List.of()));
    if (!checker.check(only).containers().getFirst().isRunning()) {
      throw new WfstackException(container.name() + " is not running; use `up` first");
    }
    var report =
        new Pipeline(root, config)
            .checkReplacement(loaded, stack.plan(), service, artifact, docker);
    ServicePlan old = find(container);
    ServicePlan replacement = Planner.service(service, artifact, report);
    for (ServicePlan other : container.services()) {
      if (other != old && other.earName().equals(replacement.earName())) {
        throw new WfstackException(other.name() + " already uses the file " + other.earName());
      }
    }

    var folder = new BuildFolderWriter(config.workDir);
    // Before the change, so that an interrupted run is noticed by the next `up` too.
    folder.markModified(container.name());
    console.println(
        "Replacing "
            + old.earName()
            + " with "
            + replacement.earName()
            + " in "
            + container.name()
            + "...");
    var timeout = Duration.ofSeconds(loaded.config().startupTimeout());
    String failure =
        new Deployer(docker, stack.project(), timeout)
            .deploy(container, replacement, old.earName());
    ContainerPlan changed =
        container.withServices(
            container.services().stream().map(s -> s == old ? replacement : s).toList());
    StackPlan updated =
        stack
            .plan()
            .withContainers(
                stack.plan().containers().stream().map(c -> c == container ? changed : c).toList());
    folder.updatePlan(updated);
    if (updated.proxy() != null && !updated.routes().equals(stack.plan().routes())) {
      updateProxy(docker, stack.project(), folder, updated);
    }
    if (failure != null) {
      console.error(service + " was not deployed: " + failure);
      return 1;
    }
    if (!locked && Files.isRegularFile(lockFile)) {
      LockFile.read(lockFile).with(service, artifact).writeIfChanged(lockFile);
    }
    var plan = stack.plan().only(container.withServices(List.of(replacement)));
    var status = checker.check(plan);
    StatusTable.print(console, plan, status);
    return status.isHealthy() ? 0 : 1;
  }

  /** The new version has other context roots than the old one. */
  private void updateProxy(
      DockerCli docker, DockerCli.Project project, BuildFolderWriter folder, StackPlan plan) {
    folder.markModified(ProxyPlan.NAME);
    try {
      docker.copyInto(project, folder.updateProxy(plan), ProxyPlan.NAME, "/etc/nginx/nginx.conf");
      var result = docker.execAsRoot(project, ProxyPlan.NAME, List.of("nginx", "-s", "reload"));
      if (result.exitCode() != 0) {
        throw new WfstackException(result.stderr().strip());
      }
    } catch (WfstackException e) {
      root.console()
          .warn("The proxy does not know the new paths; run `up`. Reason: " + e.getMessage());
    }
  }

  private ContainerPlan container(LoadedConfig loaded, StackPlan plan) {
    String runtime =
        loaded.config().services().stream()
            .filter(s -> s.name().equals(service))
            .findFirst()
            .orElseThrow()
            .runtime();
    return plan.containers().stream()
        .filter(c -> c.name().equals(Planner.containerName(runtime)) && find(c) != null)
        .findFirst()
        .orElseThrow(() ->
            new WfstackException(
                service
                    + " is not part of the running stack on runtime "
                    + runtime
                    + "; use `up` first"));
  }

  private ServicePlan find(ContainerPlan container) {
    return container.services().stream()
        .filter(s -> s.name().equals(service))
        .findFirst()
        .orElse(null);
  }
}
