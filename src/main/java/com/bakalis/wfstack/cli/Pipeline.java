package com.bakalis.wfstack.cli;

import com.bakalis.wfstack.compat.CompatMatrix;
import com.bakalis.wfstack.compat.CompatibilityChecker;
import com.bakalis.wfstack.compat.Finding;
import com.bakalis.wfstack.config.LoadedConfig;
import com.bakalis.wfstack.config.StackConfig.Service;
import com.bakalis.wfstack.docker.BaseImageSelector;
import com.bakalis.wfstack.docker.DockerCli;
import com.bakalis.wfstack.generate.BuildFolderWriter;
import com.bakalis.wfstack.generate.BuildLayout;
import com.bakalis.wfstack.inspect.EarInspector;
import com.bakalis.wfstack.inspect.EarReport;
import com.bakalis.wfstack.plan.ContainerPlan;
import com.bakalis.wfstack.plan.ContainerPlan.FilePlan;
import com.bakalis.wfstack.plan.Planner;
import com.bakalis.wfstack.plan.StackPlan;
import com.bakalis.wfstack.resolve.LockFile;
import com.bakalis.wfstack.resolve.ResolvedArtifact;
import com.bakalis.wfstack.resolve.ResolvedStack;
import com.bakalis.wfstack.resolve.StackResolver;
import com.bakalis.wfstack.util.WfstackException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The stages from config to build folder, shared by the commands. */
final class Pipeline {
  private final WfstackCommand root;
  private final ConfigOptions options;
  private final CompatMatrix matrix = CompatMatrix.load();
  private final CompatibilityChecker checker = new CompatibilityChecker(matrix);
  private final EarInspector inspector = new EarInspector();

  /** A finished plan, and what it was made from. */
  record Planned(StackPlan plan, ResolvedStack resolved, StackResolver resolver) {}

  Pipeline(WfstackCommand root, ConfigOptions options) {
    this.root = root;
    this.options = options;
  }

  /**
   * Resolves, checks and plans. With locked, exactly the lock file's artifacts are used. With dev,
   * the containers get a debug port.
   */
  Planned plan(LoadedConfig loaded, DockerCli docker, boolean locked, boolean dev) {
    stopOnErrors(checker.checkConfig(loaded));
    var planner = new Planner(matrix);
    planner.requireSupported(loaded.config());
    String platform = docker.hostPlatform();

    StackResolver resolver = root.resolver(loaded, options);
    ResolvedStack resolved = resolver.resolveAll(locked ? LockFile.read(loaded.lockFile()) : null);
    Map<String, EarReport> reports = new HashMap<>();
    resolved
        .services()
        .forEach((name, artifact) -> reports.put(name, inspect(loaded, name, artifact)));
    stopOnErrors(checker.checkEars(loaded, reports, platform, true));

    var images =
        new BaseImageSelector(docker, platform, options.workDir, root.isOffline(), root.console());
    StackPlan plan = planner.plan(loaded, resolved, reports, platform, images, dev);
    List<Finding> findings = new ArrayList<>(checkDrivers(plan));
    findings.addAll(CompatibilityChecker.checkMemory(plan, docker.memoryBytes()));
    stopOnErrors(findings);
    return new Planned(plan, resolved, resolver);
  }

  /** Everything up to file generation, including the lock file. */
  BuildLayout generate(LoadedConfig loaded, DockerCli docker, boolean locked, boolean dev) {
    Planned planned = plan(loaded, docker, locked, dev);
    if (!locked) {
      StackResolver.lock(planned.resolved()).writeIfChanged(loaded.lockFile());
    }
    return new BuildFolderWriter(options.workDir)
        .write(planned.plan(), planned.resolver()::resolveWildfly);
  }

  /** Checks a new EAR for one service together with what runs already, and returns its report. */
  EarReport checkReplacement(
      LoadedConfig loaded,
      StackPlan running,
      String service,
      ResolvedArtifact artifact,
      DockerCli docker) {
    Map<String, EarReport> reports = new HashMap<>();
    for (ContainerPlan container : running.containers()) {
      for (var other : container.services()) {
        if (Files.isRegularFile(other.file())) {
          reports.put(other.name(), inspector.inspect(other.name(), other.file(), other.earName()));
        }
      }
    }
    EarReport report = inspect(loaded, service, artifact);
    reports.put(service, report);
    stopOnErrors(checker.checkEars(loaded, reports, docker.hostPlatform(), true));
    return report;
  }

  private EarReport inspect(LoadedConfig loaded, String service, ResolvedArtifact artifact) {
    String deployedAs = loaded.config().service(service).deployedAs(artifact.fileName());
    return inspector.inspect(service, artifact.file(), deployedAs);
  }

  private List<Finding> checkDrivers(StackPlan plan) {
    List<Finding> findings = new ArrayList<>();
    for (ContainerPlan container : plan.containers()) {
      for (var driver : container.drivers()) {
        var bytecode = inspector.inspect(driver.name(), driver.file()).highestBytecode();
        findings.addAll(
            CompatibilityChecker.checkDriver(
                driver.name(), driver.jarName(), bytecode, container.java()));
      }
      for (var module : container.modules()) {
        module
            .jars()
            .forEach(jar -> checkLibrary(findings, "module " + module.name(), jar, container));
      }
      for (var adapter : container.adapters()) {
        checkLibrary(findings, "resource adapter " + adapter.name(), adapter.rar(), container);
      }
    }
    return findings;
  }

  private void checkLibrary(
      List<Finding> findings, String what, FilePlan file, ContainerPlan container) {
    var bytecode = inspector.inspect(what, file.file()).highestBytecode();
    findings.addAll(
        CompatibilityChecker.checkLibrary(what, file.name(), bytecode, container.java(), ""));
  }

  /** The checks that work without downloading: EARs that are not on this machine are skipped. */
  List<Finding> checkWithoutDownloads(LoadedConfig loaded) {
    var findings = checker.checkConfig(loaded);
    var resolver = root.offlineResolver(loaded, options);
    Map<String, EarReport> reports = new HashMap<>();
    for (Service service : loaded.config().services()) {
      try {
        var artifact = resolver.resolveService(service.name(), null);
        reports.put(service.name(), inspect(loaded, service.name(), artifact));
      } catch (WfstackException e) {
        root.console().verbose(service.name() + " was not checked: " + e.getMessage());
      }
    }
    findings.addAll(checker.checkEars(loaded, reports, platformIfKnown(reports), false));
    return findings;
  }

  /** Validating a config must also work without Docker. */
  private String platformIfKnown(Map<String, EarReport> reports) {
    if (reports.values().stream().noneMatch(EarReport::needsAmd64Emulation)) {
      return null;
    }
    try {
      return root.docker().hostPlatform();
    } catch (WfstackException e) {
      root.console().verbose("The CPU architecture was not checked: " + e.getMessage());
      return null;
    }
  }

  private void stopOnErrors(List<Finding> findings) {
    root.print(findings);
    if (findings.stream().anyMatch(Finding::isError)) {
      throw new WfstackException("The stack cannot run as configured");
    }
  }
}
