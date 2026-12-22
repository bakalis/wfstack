package com.bakalis.wfstack.plan;

import com.bakalis.wfstack.plan.ContainerPlan.MountPlan;
import java.util.List;
import java.util.Map;

/**
 * A container next to the servers. The platform is null for Docker's choice, and the memory is null
 * without a limit. Ready is the command that succeeds once the component can be used; when it is
 * empty, a started container counts as ready.
 */
public record ComponentPlan(
    String name,
    String image,
    String platform,
    List<PortPlan> ports,
    Map<String, String> environment,
    List<MountPlan> mounts,
    List<String> command,
    List<String> ready,
    int startupSeconds,
    Integer memoryMegabytes) {

  /** A port of the container that this computer can use, on 127.0.0.1 only. */
  public record PortPlan(int hostPort, int containerPort) {}
}
