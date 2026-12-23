package com.bakalis.wfstack.docker;

import com.bakalis.wfstack.docker.DockerCli.Project;
import com.bakalis.wfstack.plan.ComponentPlan.PortPlan;
import com.bakalis.wfstack.plan.ContainerPlan;
import com.bakalis.wfstack.plan.StackPlan;
import com.bakalis.wfstack.util.WfstackException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Checks that the ports a stack publishes are free, before anything is built. */
public final class HostPorts {
  private static final int CONNECT_MILLIS = 300;

  private HostPorts() {}

  /** Ports that this stack's own containers hold already are fine. */
  public static void requireFree(StackPlan plan, DockerCli docker, Project project) {
    Set<Integer> own =
        docker.containers(project).stream()
            .flatMap(container -> container.publishedPorts().stream())
            .collect(Collectors.toSet());
    Set<Integer> seen = new HashSet<>();
    List<String> problems = new ArrayList<>();
    var published = new LinkedHashMap<String, List<Integer>>();
    plan.containers().forEach(container -> published.put(container.name(), published(container)));
    plan.components()
        .forEach(component ->
            published.put(
                component.name(), component.ports().stream().map(PortPlan::hostPort).toList()));
    if (plan.proxy() != null) {
      published.put("the proxy", List.of(plan.proxy().port()));
    }
    published.forEach((name, ports) -> {
      for (int port : ports) {
        if (!seen.add(port)) {
          problems.add("Port " + port + " would be used twice, the second time by " + name);
        } else if (!own.contains(port) && !isFree(port)) {
          String owner = docker.portOwner(port);
          problems.add(
              "Port "
                  + port
                  + " for "
                  + name
                  + " is already in use"
                  + (owner == null ? "" : " by " + owner));
        }
      }
    });
    if (!problems.isEmpty()) {
      throw new WfstackException(
          String.join("\n", problems)
              + "\nChange ports:, publish: or proxy: in the config, or stop what uses them."
              + windowsHint());
    }
  }

  private static List<Integer> published(ContainerPlan container) {
    return Stream.of(container.httpPort(), container.managementPort(), container.debugPort())
        .filter(port -> port != null)
        .toList();
  }

  static boolean isFree(int port) {
    // On macOS, a port can be bound although another program has it on one address only.
    try (var socket = new Socket()) {
      socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), CONNECT_MILLIS);
      return false;
    } catch (IOException e) {
      // Nobody answers. Binding finds the rest, such as ports that Windows has reserved.
    }
    try (var socket = new ServerSocket(port)) {
      return true;
    } catch (IOException e) {
      return false;
    }
  }

  private static String windowsHint() {
    boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows");
    return windows
        ? "\nWindows may also have reserved them; see: netsh interface ipv4 show"
            + " excludedportrange protocol=tcp"
        : "";
  }
}
