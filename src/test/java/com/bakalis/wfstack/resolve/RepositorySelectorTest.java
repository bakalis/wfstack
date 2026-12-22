package com.bakalis.wfstack.resolve;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bakalis.wfstack.config.Environment;
import com.bakalis.wfstack.config.StackConfig;
import com.bakalis.wfstack.config.StackConfig.EnvCredentials;
import com.bakalis.wfstack.util.Console;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import picocli.CommandLine.Help.Ansi;

class RepositorySelectorTest {
  private static final StackConfig.Credentials LOGIN =
      new StackConfig.Credentials(null, new EnvCredentials("U", "P"));
  private static final Credentials CONFIGURED = new Credentials("config-user", "config-pass");

  @TempDir Path home;
  private final StringWriter messages = new StringWriter();
  private boolean allowInsecureHttp;

  private static String mirror(String id, String mirrorOf, String url) {
    return "<mirror><id>%s</id><mirrorOf>%s</mirrorOf><url>%s</url></mirror>"
        .formatted(id, mirrorOf, url);
  }

  private SettingsReader settings(String mirrors, String servers) throws Exception {
    Files.createDirectories(home.resolve(".m2"));
    Files.writeString(
        home.resolve(".m2/settings.xml"),
        "<settings><mirrors>%s</mirrors><servers>%s</servers></settings>"
            .formatted(mirrors, servers));
    return new SettingsReader(home, Map.of());
  }

  private List<Repository> select(
      SettingsReader settings,
      StackConfig.Credentials login,
      StackConfig.Repository... repositories) {
    var out = new PrintWriter(messages);
    return new RepositorySelector(
            new StackConfig.Nexus(List.of(repositories), login, allowInsecureHttp, null),
            new Environment(Map.of("U", "config-user", "P", "config-pass")),
            settings,
            new Console(out, out, Ansi.OFF, false))
        .select();
  }

  private static StackConfig.Repository repository(String id, String url) {
    return new StackConfig.Repository(id, url);
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      nullValues = "-",
      value = {
        "*                 | -    | https://a.com/      | true",
        "*                 | corp | http://localhost/   | true",
        "corp              | corp | https://a.com/      | true",
        "corp              | -    | https://a.com/      | false",
        "corp              | else | https://a.com/      | false",
        "x, corp           | corp | https://a.com/      | true",
        "*,!corp           | corp | https://a.com/      | false",
        "!corp,*           | corp | https://a.com/      | false",
        "*,!corp           | else | https://a.com/      | true",
        "external:*        | -    | https://a.com/      | true",
        "external:*        | -    | http://localhost/   | false",
        "external:http:*   | -    | http://a.com/       | true",
        "external:http:*   | -    | https://a.com/      | false",
        "external:http:*   | -    | http://127.0.0.1/   | false",
      })
  void matchesMirrorsLikeMaven(String mirrorOf, String id, String url, boolean expected)
      throws Exception {
    var settings = settings(mirror("m", mirrorOf, "https://m.com/"), "");

    assertThat(settings.mirrorOf(id, URI.create(url)) != null).isEqualTo(expected);
  }

  @Test
  void anExactIdWinsOverAnEarlierWildcard() throws Exception {
    var settings =
        settings(
            mirror("all", "*", "https://all.com/") + mirror("exact", "corp", "https://exact.com/"),
            "");

    assertThat(settings.mirrorOf("corp", URI.create("https://a.com/")).getId()).isEqualTo("exact");
    assertThat(settings.mirrorOf("other", URI.create("https://a.com/")).getId()).isEqualTo("all");
  }

  @Test
  void oneMirrorReplacesSeveralRepositoriesAndUsesItsOwnLogin() throws Exception {
    var settings =
        settings(
            mirror("m", "*", "https://m.com/all"),
            "<server><id>m</id><username>mu</username><password>mp</password></server>");

    assertThat(
            select(
                settings,
                LOGIN,
                repository(null, "https://a.com"),
                repository("b", "https://b.com/")))
        .containsExactly(new Repository("https://m.com/all/", new Credentials("mu", "mp")));
    assertThat(messages.toString()).contains("using mirror 'm'").contains("https://a.com/");
  }

  @Test
  void theConfiguredLoginIsNotSentToAMirrorOnAnotherServer() throws Exception {
    var original = repository(null, "https://a.com/x/");

    assertThat(select(settings(mirror("m", "*", "https://m.com/"), ""), LOGIN, original))
        .containsExactly(new Repository("https://m.com/", null));
    assertThat(select(settings(mirror("m", "*", "https://a.com/y/"), ""), LOGIN, original))
        .containsExactly(new Repository("https://a.com/y/", CONFIGURED));
  }

  @Test
  void plainHttpNeedsPermissionOnlyWhenThereIsALogin() throws Exception {
    var settings = settings("", "");
    var http = repository(null, "http://nexus.corp/");

    assertThat(select(settings, null, http))
        .containsExactly(new Repository("http://nexus.corp/", null));
    assertThatThrownBy(() -> select(settings, LOGIN, http))
        .hasMessageContaining("allowInsecureHttp")
        .hasMessageNotContaining("config-pass");

    allowInsecureHttp = true;
    assertThat(select(settings, LOGIN, http))
        .containsExactly(new Repository("http://nexus.corp/", CONFIGURED));
  }

  @Test
  void aLoginForAnHttpMirrorNeedsPermissionToo() throws Exception {
    var settings =
        settings(
            mirror("m", "*", "http://m.com/"),
            "<server><id>m</id><username>mu</username><password>mp</password></server>");

    assertThatThrownBy(() -> select(settings, null, repository(null, "https://a.com/")))
        .hasMessageContaining("http://m.com/")
        .hasMessageContaining("allowInsecureHttp");
  }

  @Test
  void refusesBlockedAndUnusableMirrors() throws Exception {
    var original = repository(null, "https://a.com/");
    String blocked =
        mirror("m", "*", "https://m.com/").replace("</mirror>", "<blocked>true</blocked></mirror>");

    assertThatThrownBy(() -> select(settings(blocked, ""), null, original))
        .hasMessageContaining("is blocked by mirror 'm'");
    assertThatThrownBy(() -> select(settings(mirror("m", "*", "ftp://m.com/"), ""), null, original))
        .hasMessageContaining("mirror 'm'")
        .hasMessageContaining("http or https");
  }
}
