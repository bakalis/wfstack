package com.bakalis.wfstack.docker;

import com.bakalis.wfstack.util.ProcessRunner;
import com.bakalis.wfstack.util.ProcessRunner.Result;
import com.bakalis.wfstack.util.WfstackException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/** Runs the docker command. */
public final class ProcessDockerCli implements DockerCli {
  private static final Path HERE = Path.of("").toAbsolutePath();

  private final ProcessRunner runner;

  public ProcessDockerCli(ProcessRunner runner) {
    this.runner = runner;
  }

  @Override
  public String hostPlatform() {
    Result result;
    try {
      result = runner.run(List.of("docker", "info", "--format", "{{.Architecture}}"), HERE);
    } catch (WfstackException e) {
      // TODO(MISSING-09): name the product the team uses once that is known.
      throw new WfstackException(
          "The docker command was not found. Install Docker Desktop, Rancher Desktop or Podman"
              + " Desktop (with Docker compatibility), and make sure docker is on the PATH.",
          e);
    }
    String architecture = result.stdout().strip();
    if (result.exitCode() != 0 || architecture.isEmpty()) {
      throw new WfstackException(
          "Docker does not answer; is it running?\n" + result.stderr().strip());
    }
    return switch (architecture) {
      case "x86_64", "amd64" -> "linux/amd64";
      case "aarch64", "arm64" -> "linux/arm64";
      default -> throw new WfstackException("Unsupported Docker architecture " + architecture);
    };
  }

  @Override
  public boolean imageExists(String image) {
    return exists("image", image);
  }

  @Override
  public boolean networkExists(String network) {
    return exists("network", network);
  }

  @Override
  public boolean volumeExists(String volume) {
    return exists("volume", volume);
  }

  private boolean exists(String kind, String name) {
    return runner.run(List.of("docker", kind, "inspect", name), HERE).exitCode() == 0;
  }

  @Override
  public long memoryBytes() {
    Result result = runner.run(List.of("docker", "info", "--format", "{{.MemTotal}}"), HERE);
    try {
      return Long.parseLong(result.stdout().strip());
    } catch (NumberFormatException e) {
      throw new WfstackException("Cannot read Docker's memory size: " + result.stderr().strip(), e);
    }
  }

  @Override
  public Optional<String> remoteManifest(String image) {
    Result result =
        runner.run(List.of("docker", "buildx", "imagetools", "inspect", "--raw", image), HERE);
    if (result.exitCode() == 0) {
      return Optional.of(result.stdout());
    }
    if (result.stderr().contains("not found") || result.stderr().contains("manifest unknown")) {
      return Optional.empty();
    }
    throw new WfstackException("Cannot look up " + image + ": " + result.stderr().strip());
  }

  @Override
  public void build(Path folder, String image, String platform) {
    visibly(
        List.of("docker", "build", "--platform", platform, "-t", image, folder.toString()),
        "Building " + image + " failed");
  }

  @Override
  public void composeBuild(Project project, List<String> containers) {
    var command = compose(project, "build");
    command.addAll(containers);
    visibly(command, "Building the images failed");
  }

  @Override
  public void composeUp(Project project) {
    visibly(
        compose(project, "up", "-d", "--no-build", "--remove-orphans"),
        "Starting the containers failed");
  }

  @Override
  public void composeDown(Project project, boolean volumes) {
    var command = compose(project, "down");
    if (volumes) {
      command.add("--volumes");
    } else {
      // Images such as postgres create a volume without a name, which `down` would leave behind.
      // Here, --volumes means those only.
      visibly(
          compose(project, "rm", "--stop", "--force", "--volumes"),
          "Stopping the containers failed");
    }
    visibly(command, "Stopping the containers failed");
  }

  @Override
  public List<ContainerState> containers(Project project) {
    Result result = runner.run(compose(project, "ps", "--all", "--format", "json"), HERE);
    if (result.exitCode() != 0) {
      throw new WfstackException("docker compose ps failed:\n" + result.stderr().strip());
    }
    return parseStates(result.stdout());
  }

  /** Newer Compose versions print one object per line, older ones a single array. */
  static List<ContainerState> parseStates(String output) {
    List<ContainerState> states = new ArrayList<>();
    try (var values = new ObjectMapper().readerFor(JsonNode.class).<JsonNode>readValues(output)) {
      while (values.hasNext()) {
        JsonNode value = values.next();
        for (JsonNode node : value.isArray() ? value : List.of(value)) {
          states.add(
              new ContainerState(
                  node.path("Service").asText(),
                  node.path("State").asText(),
                  node.path("Health").asText(),
                  publishedPorts(node)));
        }
      }
    } catch (IOException e) {
      throw new WfstackException("Cannot read the output of docker compose ps", e);
    }
    return states;
  }

  private static Set<Integer> publishedPorts(JsonNode container) {
    var ports = new TreeSet<Integer>();
    for (JsonNode publisher : container.path("Publishers")) {
      ports.add(publisher.path("PublishedPort").asInt());
    }
    ports.remove(0); // Exposed, but not published.
    return ports;
  }

  @Override
  public void composeRemove(Project project, List<String> containers) {
    var command = compose(project, "rm", "--stop", "--force");
    command.addAll(containers);
    visibly(command, "Removing the old containers failed");
  }

  @Override
  public void composeLogs(Project project, String container, boolean follow) {
    var command = compose(project, "logs", "--no-log-prefix");
    if (follow) {
      command.add("--follow");
    }
    command.add(container);
    visibly(command, "Reading the log failed");
  }

  @Override
  public void copyInto(Project project, Path file, String container, String target) {
    Result result =
        runner.run(compose(project, "cp", file.toString(), container + ":" + target), HERE);
    if (result.exitCode() != 0) {
      throw new WfstackException(
          "Cannot copy " + file + " into " + container + ":\n" + result.stderr().strip());
    }
  }

  @Override
  public Result execAsRoot(Project project, String container, List<String> command) {
    var line = compose(project, "exec", "-T", "--user", "root", container);
    line.addAll(command);
    return runner.run(line, HERE);
  }

  @Override
  public String portOwner(int port) {
    String container =
        firstLine("docker", "ps", "--filter", "publish=" + port, "--format", "{{.Names}}");
    if (container != null) {
      return "container " + container;
    }
    String pid = firstLine("lsof", "-nP", "-t", "-iTCP:" + port, "-sTCP:LISTEN");
    String name = pid == null ? null : firstLine("ps", "-o", "comm=", "-p", pid);
    return name == null ? null : Path.of(name).getFileName() + " (process " + pid + ")";
  }

  /** Null when the command does not exist, as lsof on Windows, or prints nothing. */
  private String firstLine(String... command) {
    try {
      return runner.run(List.of(command), HERE).stdout().lines().findFirst().orElse(null);
    } catch (WfstackException e) {
      return null;
    }
  }

  @Override
  public Result jbossCli(Project project, String container, String command) {
    return runner.run(
        compose(
            project,
            "exec",
            "-T",
            container,
            "/opt/jboss/wildfly/bin/jboss-cli.sh",
            "-c",
            "--command=" + command),
        HERE);
  }

  private static List<String> compose(Project project, String... arguments) {
    var command = new ArrayList<>(List.of("docker", "compose"));
    if (project.envFile() != null) {
      command.addAll(List.of("--env-file", project.envFile().toString()));
    }
    command.addAll(List.of("-f", project.composeFile().toString()));
    command.addAll(List.of(arguments));
    return command;
  }

  private void visibly(List<String> command, String failure) {
    if (runner.runVisibly(command, HERE) != 0) {
      throw new WfstackException(failure + "; see the output above");
    }
  }
}
