package com.bakalis.wfstack.docker;

import com.bakalis.wfstack.util.ProcessRunner;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Every Docker call the tool makes. An interface, so tests need no Docker. */
public interface DockerCli {
  /** A generated compose file, and the .env file to read values from (null if there is none). */
  record Project(Path composeFile, Path envFile) {}

  /** The health is empty when the container has no health check result. */
  record ContainerState(String name, String state, String health, Set<Integer> publishedPorts) {
    boolean isRunning() {
      return state.equals("running");
    }
  }

  /** Docker's own platform, such as linux/arm64. */
  String hostPlatform();

  /** Memory that Docker may use, which on a Mac or on Windows is less than the computer has. */
  long memoryBytes();

  boolean imageExists(String image);

  boolean networkExists(String network);

  boolean volumeExists(String volume);

  /**
   * The manifest of an image in its registry, or empty when the registry has no such image. Fails
   * when the registry cannot be asked.
   */
  Optional<String> remoteManifest(String image);

  void build(Path folder, String image, String platform);

  void composeBuild(Project project, List<String> containers);

  void composeUp(Project project);

  /** Stops and removes these containers, if they exist. */
  void composeRemove(Project project, List<String> containers);

  void composeLogs(Project project, String container, boolean follow);

  void copyInto(Project project, Path file, String container, String target);

  /** Who uses a port of this computer, or null when that cannot be found out. */
  String portOwner(int port);

  ProcessRunner.Result execAsRoot(Project project, String container, List<String> command);

  void composeDown(Project project, boolean volumes);

  List<ContainerState> containers(Project project);

  /** Runs one jboss-cli command inside a running container. */
  ProcessRunner.Result jbossCli(Project project, String container, String command);
}
