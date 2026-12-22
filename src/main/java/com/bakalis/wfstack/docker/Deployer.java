package com.bakalis.wfstack.docker;

import com.bakalis.wfstack.docker.DockerCli.Project;
import com.bakalis.wfstack.plan.ContainerPlan;
import com.bakalis.wfstack.plan.ContainerPlan.ServicePlan;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** Replaces EARs in running containers. */
public final class Deployer {
  private static final String INCOMING = "/tmp/wfstack/incoming/";
  private static final String SCRIPT = "/opt/jboss/wfstack-deploy.sh";

  private final DockerCli docker;
  private final Project project;
  private final Duration timeout;

  public Deployer(DockerCli docker, Project project, Duration timeout) {
    this.docker = docker;
    this.project = project;
    this.timeout = timeout;
  }

  /**
   * Deploys a service's EAR in place of the file with the old name, which is null for a first
   * deployment. Returns the reason when WildFly rejects the EAR, else null.
   */
  public String deploy(ContainerPlan container, ServicePlan service, String oldEarName) {
    docker.copyInto(project, service.file(), container.name(), INCOMING + service.earName());
    var command =
        new ArrayList<>(
            List.of("sh", SCRIPT, Long.toString(timeout.toSeconds()), service.earName()));
    if (oldEarName != null) {
      command.add(oldEarName);
    }
    var result = docker.execAsRoot(project, container.name(), command);
    if (result.exitCode() == 0) {
      return null;
    }
    String reason = result.stderr().strip();
    return reason.isEmpty() ? "exit code " + result.exitCode() : reason;
  }
}
