package com.bakalis.wfstack.resolve;

import com.bakalis.wfstack.config.Environment;
import com.bakalis.wfstack.config.StackConfig;
import com.bakalis.wfstack.util.Console;
import com.bakalis.wfstack.util.Urls;
import com.bakalis.wfstack.util.WfstackException;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import org.apache.maven.settings.Mirror;

/** Decides which repositories are really asked, and with which login: config plus mirrors. */
final class RepositorySelector {
  private final StackConfig.Nexus nexus;
  private final Environment environment;
  private final SettingsReader settings;
  private final Console console;

  RepositorySelector(
      StackConfig.Nexus nexus, Environment environment, SettingsReader settings, Console console) {
    this.nexus = nexus;
    this.environment = environment;
    this.settings = settings;
    this.console = console;
  }

  List<Repository> select() {
    // By URL: one mirror often stands in for several repositories, but is asked only once.
    var selected = new LinkedHashMap<String, Repository>();
    Credentials configured = configuredCredentials();
    for (var entry : nexus.repositories()) {
      String url = withSlash(environment.expand(entry.url()));
      Mirror mirror = settings.mirrorOf(entry.id(), URI.create(url));
      Repository repository =
          mirror == null ? new Repository(url, configured) : mirrored(url, mirror, configured);
      requireSafeLogin(repository);
      selected.putIfAbsent(repository.url(), repository);
    }
    return List.copyOf(selected.values());
  }

  private Repository mirrored(String original, Mirror mirror, Credentials configured) {
    String name = "mirror '" + mirror.getId() + "' in settings.xml";
    if (mirror.isBlocked()) {
      throw new WfstackException(original + " is blocked by " + name);
    }
    String problem =
        mirror.getUrl() == null ? "has no URL" : Urls.repositoryProblem(mirror.getUrl());
    if (problem != null) {
      throw new WfstackException("The URL of " + name + ": " + problem);
    }
    String url = withSlash(mirror.getUrl());
    console.note("using " + name + " (" + url + ") instead of " + original);
    // As in Maven, a mirror has its own <server> entry. The login from the config was meant for
    // the original server, so it is used only if the mirror is on that same server.
    Credentials own = settings.credentialsIfPresent(mirror.getId());
    if (own == null && Urls.sameServer(URI.create(original), URI.create(url))) {
      own = configured;
    }
    return new Repository(url, own);
  }

  private Credentials configuredCredentials() {
    if (nexus.credentials() == null) {
      return null;
    }
    var env = nexus.credentials().env();
    return env == null
        ? settings.credentials(nexus.credentials().fromSettingsXml())
        : new Credentials(environment.get(env.user()), environment.get(env.password()));
  }

  private void requireSafeLogin(Repository repository) {
    if (repository.credentials() != null
        && !nexus.allowInsecureHttp()
        && Urls.isUnencrypted(URI.create(repository.url()))) {
      throw new WfstackException(
          "The login for "
              + repository.url()
              + " would be sent unencrypted; use https, or set "
              + "nexus.allowInsecureHttp: true to accept that");
    }
  }

  private static String withSlash(String url) {
    return url.endsWith("/") ? url : url + "/";
  }
}
