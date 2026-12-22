package com.bakalis.wfstack.cli;

import com.bakalis.wfstack.compat.Finding;
import com.bakalis.wfstack.config.ConfigLoader;
import com.bakalis.wfstack.config.LoadedConfig;
import com.bakalis.wfstack.docker.DockerCli;
import com.bakalis.wfstack.docker.ProcessDockerCli;
import com.bakalis.wfstack.generate.BuildFolderWriter;
import com.bakalis.wfstack.plan.StackPlan;
import com.bakalis.wfstack.resolve.StackResolver;
import com.bakalis.wfstack.util.Console;
import com.bakalis.wfstack.util.ProcessRunner;
import com.bakalis.wfstack.util.SystemProcessRunner;
import com.bakalis.wfstack.util.WfstackException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Help.Ansi;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ScopeType;
import picocli.CommandLine.Spec;

@Command(
    name = "wfstack",
    description = "Turns one config file into a running set of WildFly containers.",
    mixinStandardHelpOptions = true,
    scope = ScopeType.INHERIT,
    versionProvider = WfstackCommand.Version.class,
    synopsisSubcommandLabel = "<command>",
    subcommands = {
      InspectCommand.class,
      ValidateCommand.class,
      ResolveCommand.class,
      PlanCommand.class,
      GenerateCommand.class,
      UpCommand.class,
      DownCommand.class,
      StatusCommand.class,
      LogsCommand.class,
      RedeployCommand.class
    })
public final class WfstackCommand implements Runnable {
  @Option(
      names = "--verbose",
      scope = ScopeType.INHERIT,
      description = "Print every external command and HTTP request, and stack traces on errors")
  boolean verbose;

  @Option(names = "--no-color", scope = ScopeType.INHERIT, description = "Plain output")
  boolean noColor;

  @Option(
      names = "--offline",
      scope = ScopeType.INHERIT,
      description = "Use the local repository and cache only; fail if Nexus would be needed")
  boolean offline;

  @Spec CommandSpec spec;

  private final Map<String, String> shell;
  private final Path userHome;

  private final Function<Console, ProcessRunner> processes;

  private WfstackCommand(
      Map<String, String> shell, Path userHome, Function<Console, ProcessRunner> processes) {
    this.shell = shell;
    this.userHome = userHome;
    this.processes = processes;
  }

  public static void main(String[] args) {
    System.exit(
        commandLine(
                System.getenv(), Path.of(System.getProperty("user.home")), SystemProcessRunner::new)
            .execute(args));
  }

  static CommandLine commandLine(
      Map<String, String> shell, Path userHome, Function<Console, ProcessRunner> processes) {
    var root = new WfstackCommand(shell, userHome, processes);
    var commandLine = new CommandLine(root);
    // picocli's default for bad usage is 2, which `validate` uses for "warnings only".
    commandLine.setParameterExceptionHandler((e, args) -> {
      var err = e.getCommandLine().getErr();
      err.println(e.getMessage());
      CommandLine.UnmatchedArgumentException.printSuggestions(e, err);
      err.println("Try '" + e.getCommandLine().getCommandSpec().qualifiedName() + " --help'.");
      err.flush();
      return 1;
    });
    commandLine.setExecutionExceptionHandler((e, failed, parsed) -> {
      boolean known = e instanceof WfstackException;
      String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
      root.console().error(known ? message : "unexpected failure: " + e);
      if (root.verbose) {
        e.printStackTrace(failed.getErr());
        failed.getErr().flush();
      }
      return known ? ((WfstackException) e).exitCode() : 1;
    });
    return commandLine;
  }

  Console console() {
    var commandLine = spec.commandLine();
    return new Console(
        commandLine.getOut(), commandLine.getErr(), noColor ? Ansi.OFF : Ansi.AUTO, verbose);
  }

  LoadedConfig loadConfig(ConfigOptions options) {
    return new ConfigLoader(shell).load(options.file);
  }

  LoadedConfig loadUsableConfig(ConfigOptions options) {
    return requireUsable(loadConfig(options), options);
  }

  LoadedConfig loadConfigForGeneration(ConfigOptions options) {
    return requireUsable(new ConfigLoader(shell).loadForGeneration(options.file), options);
  }

  /** Prints what is wrong with the config, and fails if any of it is an error. */
  private LoadedConfig requireUsable(LoadedConfig loaded, ConfigOptions options) {
    print(loaded.findings());
    if (loaded.hasErrors()) {
      throw new WfstackException(options.file + " has errors");
    }
    return loaded;
  }

  record StartedStack(StackPlan plan, DockerCli.Project project) {}

  /** What the last `up` or `generate` wrote for this config. The config itself is not read. */
  StartedStack startedStack(ConfigOptions options) {
    var folder = new BuildFolderWriter(options.workDir);
    var plan = folder.readPlan(LoadedConfig.projectName(options.file));
    var envFile = LoadedConfig.envFile(options.file);
    return new StartedStack(plan, new DockerCli.Project(folder.composeFile(), envFile));
  }

  boolean isOffline() {
    return offline;
  }

  DockerCli docker() {
    return new ProcessDockerCli(processes.apply(console()));
  }

  void print(List<Finding> findings) {
    for (Finding finding : findings) {
      if (finding.isError()) {
        console().error(finding.toString());
      } else {
        console().warn(finding.toString());
      }
    }
  }

  StackResolver resolver(LoadedConfig loaded, ConfigOptions options) {
    return new StackResolver(loaded, options.workDir, offline, userHome, shell, console());
  }

  StackResolver offlineResolver(LoadedConfig loaded, ConfigOptions options) {
    return new StackResolver(loaded, options.workDir, true, userHome, shell, console());
  }

  @Override
  public void run() {
    spec.commandLine().usage(spec.commandLine().getOut());
  }

  static final class Version implements CommandLine.IVersionProvider {
    @Override
    public String[] getVersion() {
      String version = WfstackCommand.class.getPackage().getImplementationVersion();
      return new String[] {"wfstack " + (version == null ? "(development build)" : version)};
    }
  }
}
