package com.bakalis.wfstack.util;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;

public final class SystemProcessRunner implements ProcessRunner {
  private final Console console;

  public SystemProcessRunner(Console console) {
    this.console = console;
  }

  @Override
  public Result run(List<String> command, Path workingDirectory) {
    console.verbose("$ " + String.join(" ", command));
    Process process;
    try {
      process = new ProcessBuilder(command).directory(workingDirectory.toFile()).start();
    } catch (IOException e) {
      throw new WfstackException("Cannot run '" + command.getFirst() + "': " + e.getMessage(), e);
    }
    try {
      process.getOutputStream().close();
      // Read both streams at once: a full pipe on one would block the process.
      var stderr = CompletableFuture.supplyAsync(() -> read(process.getErrorStream()));
      String stdout = read(process.getInputStream());
      return new Result(process.waitFor(), stdout, stderr.join());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new WfstackException("Interrupted while running '" + command.getFirst() + "'", e);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } finally {
      process.destroy();
    }
  }

  @Override
  public int runVisibly(List<String> command, Path workingDirectory) {
    console.verbose("$ " + String.join(" ", command));
    try {
      return new ProcessBuilder(command)
          .directory(workingDirectory.toFile())
          .inheritIO()
          .start()
          .waitFor();
    } catch (IOException e) {
      throw new WfstackException("Cannot run '" + command.getFirst() + "': " + e.getMessage(), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new WfstackException("Interrupted while running '" + command.getFirst() + "'", e);
    }
  }

  private static String read(InputStream in) {
    try (in) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
