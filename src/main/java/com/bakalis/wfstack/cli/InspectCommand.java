package com.bakalis.wfstack.cli;

import com.bakalis.wfstack.config.LoadedConfig;
import com.bakalis.wfstack.config.StackConfig;
import com.bakalis.wfstack.inspect.EarInspector;
import com.bakalis.wfstack.inspect.EarReport;
import com.bakalis.wfstack.inspect.EarReport.Certainty;
import com.bakalis.wfstack.inspect.EarReport.JmsDestination;
import com.bakalis.wfstack.inspect.EarReport.Namespace;
import com.bakalis.wfstack.inspect.EarReport.Reference;
import com.bakalis.wfstack.inspect.NativeLibraries;
import com.bakalis.wfstack.resolve.StackResolver;
import com.bakalis.wfstack.util.Console;
import com.bakalis.wfstack.util.WfstackException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

@Command(name = "inspect", description = "Show what EAR files need from the server.")
final class InspectCommand implements Callable<Integer> {
  private static final List<String> HEADERS =
      List.of(
          "SERVICE",
          "BYTECODE",
          "NAMESPACE",
          "CONTEXT ROOTS",
          "JMS CONSUMES",
          "JMS PRODUCES",
          "DATASOURCES",
          "NATIVE",
          "ARM64");

  @ParentCommand WfstackCommand root;
  @Mixin ConfigOptions config;

  @Option(names = "--json", description = "Print the full reports as JSON")
  boolean json;

  @Parameters(
      paramLabel = "<ear-file or service>",
      description = "EAR files or service names (default: every service in the config)")
  List<String> targets = List.of();

  private LoadedConfig loaded;
  private StackResolver resolver;

  @Override
  public Integer call() throws JsonProcessingException {
    Console console = root.console();
    var inspector = new EarInspector();
    List<EarReport> reports = new ArrayList<>();
    boolean failed = false;
    for (String target : targets.isEmpty() ? allServices() : targets) {
      try {
        reports.add(inspect(inspector, target));
      } catch (WfstackException e) {
        console.error(e.getMessage());
        failed = true;
      }
    }
    if (json) {
      console.raw(
          new ObjectMapper()
              .enable(SerializationFeature.INDENT_OUTPUT)
              .writeValueAsString(reports));
    } else if (!reports.isEmpty()) {
      console.table(HEADERS, reports.stream().map(InspectCommand::row).toList());
      reports.forEach(report -> printDetails(console, report));
    }
    return failed ? 1 : 0;
  }

  /** The target is an existing file, else a service of the config. */
  private EarReport inspect(EarInspector inspector, String target) {
    if (Files.isRegularFile(Path.of(target))) {
      return inspector.inspect(Path.of(target));
    }
    if (target.toLowerCase(Locale.ROOT).endsWith(".ear")) {
      throw new WfstackException("No such file: " + target);
    }
    return inspector.inspect(target, resolver().resolveService(target, null).file());
  }

  private StackResolver resolver() {
    if (resolver == null) {
      loaded = root.loadUsableConfig(config);
      resolver = root.resolver(loaded, config);
    }
    return resolver;
  }

  private List<String> allServices() {
    resolver();
    return loaded.config().services().stream().map(StackConfig.Service::name).toList();
  }

  private static List<List<String>> row(EarReport report) {
    var bytecode = report.highestBytecode();
    var namespace = report.applicationNamespace().namespace();
    return List.of(
        List.of(report.name()),
        bytecode == null ? List.of() : List.of("Java " + bytecode.javaVersion()),
        namespace == Namespace.NONE ? List.of() : List.of(lower(namespace)),
        report.contextRoots().stream().map(EarReport.ContextRoot::path).toList(),
        report.jmsConsumed().stream().map(InspectCommand::destination).toList(),
        report.jmsProduced().stream().map(InspectCommand::destination).toList(),
        report.datasourceLookups().stream().map(Reference::name).toList(),
        NativeLibraries.architecturesByName(report.nativeLibraries()).entrySet().stream()
            .map(e -> e.getKey() + " " + String.join("+", e.getValue()))
            .toList(),
        List.of(report.needsAmd64Emulation() ? "emulation needed" : "native"));
  }

  private static String destination(JmsDestination destination) {
    return destination.name()
        + (destination.certainty() == Certainty.POSSIBLE ? " (possible)" : "");
  }

  private static void printDetails(Console console, EarReport report) {
    console.println("");
    console.println(report.name());
    if (report.highestBytecode() != null) {
      console.println("  highest bytecode in: " + report.highestBytecode().location());
    }
    if (report.libraryNamespace().namespace() != Namespace.NONE) {
      console.println("  libraries refer to: " + lower(report.libraryNamespace().namespace()));
    }
    for (var bundled : report.bundledResources()) {
      detail(console, "bundled " + lower(bundled.kind()), bundled.name(), bundled.locations());
    }
    details(console, "remote EJB", report.remoteEjbLookups());
    details(console, "security domain", report.securityDomains());
    if (!report.moduleDependencies().isEmpty()) {
      console.println(
          "  module dependencies: "
              + String.join(
                  ", ", report.moduleDependencies().stream().map(Reference::name).toList()));
    }
    report.warnings().forEach(warning -> console.println("  warning: " + warning));
  }

  private static void details(Console console, String label, List<Reference> references) {
    references.forEach(ref -> detail(console, label, ref.name(), ref.locations()));
  }

  private static void detail(Console console, String label, String name, List<String> locations) {
    String more = locations.size() > 1 ? " and " + (locations.size() - 1) + " more" : "";
    console.println("  " + label + ": " + name + "  [" + locations.getFirst() + more + "]");
  }

  private static String lower(Enum<?> value) {
    return value.name().toLowerCase(Locale.ROOT);
  }
}
