package com.bakalis.wfstack.cli;

import com.bakalis.wfstack.resolve.ResolvedArtifact;
import com.bakalis.wfstack.resolve.StackResolver;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.ParentCommand;

@Command(name = "resolve", description = "Download all artifacts and write the lock file.")
final class ResolveCommand implements Callable<Integer> {
  @ParentCommand WfstackCommand root;
  @Mixin ConfigOptions config;

  @Override
  public Integer call() {
    var console = root.console();
    var loaded = root.loadUsableConfig(config);
    var resolver = root.resolver(loaded, config);
    var stack = resolver.resolveAll(null);
    boolean changed = StackResolver.lock(stack).writeIfChanged(loaded.lockFile());

    List<List<List<String>>> rows = new ArrayList<>();
    stack.services().forEach((name, artifact) -> rows.add(row(name, artifact)));
    stack.drivers().forEach((name, artifact) -> rows.add(row("driver " + name, artifact)));
    stack.libraries().forEach((name, artifact) -> rows.add(row(name, artifact)));
    console.table(List.of("NAME", "VERSION", "SOURCE", "FILE"), rows);
    console.println("");
    console.println("Local repository: " + resolver.localRepository());
    console.println("Lock file: " + loaded.lockFile() + (changed ? " (updated)" : " (unchanged)"));
    return 0;
  }

  private static List<List<String>> row(String name, ResolvedArtifact artifact) {
    return List.of(
        List.of(name),
        artifact.coordinates() == null ? List.of() : List.of(artifact.coordinates().version()),
        List.of(artifact.source()),
        List.of(artifact.file().toString()));
  }
}
