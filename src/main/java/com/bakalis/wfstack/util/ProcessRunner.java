package com.bakalis.wfstack.util;

import java.nio.file.Path;
import java.util.List;

/** Runs external commands. The only way the tool starts a process, so tests can fake it. */
public interface ProcessRunner {
  record Result(int exitCode, String stdout, String stderr) {}

  /** Runs the command to completion and captures its output. A non-zero exit is not an error. */
  Result run(List<String> command, Path workingDirectory);

  /** Runs the command with its output going straight to the user. Returns the exit code. */
  int runVisibly(List<String> command, Path workingDirectory);
}
