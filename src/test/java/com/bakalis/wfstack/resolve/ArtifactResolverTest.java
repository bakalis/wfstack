package com.bakalis.wfstack.resolve;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bakalis.wfstack.util.Console;
import com.bakalis.wfstack.util.Hashing;
import com.bakalis.wfstack.util.WfstackException;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine.Help.Ansi;

class ArtifactResolverTest {
  @RegisterExtension
  static final WireMockExtension NEXUS =
      WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

  @RegisterExtension
  static final WireMockExtension STORAGE =
      WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

  private static final String FOLDER = "/com/acme/orders-ear/";
  private static final Coordinates LATEST = Coordinates.of("com.acme:orders-ear", "ear", null);

  @TempDir Path folder;
  private final StringWriter messages = new StringWriter();
  private boolean offline;
  private Credentials credentials;
  private List<Pattern> excludes = List.of();

  private ResolvedArtifact resolve(Coordinates artifact, LockFile.Entry locked) {
    return resolver().resolve(artifact, locked);
  }

  private ArtifactResolver resolver() {
    var out = new PrintWriter(messages);
    var console = new Console(out, out, Ansi.OFF, true);
    var repositories =
        List.of(
            new Repository(NEXUS.baseUrl() + "/one/", credentials),
            new Repository(NEXUS.baseUrl() + "/two/", credentials));
    return new ArtifactResolver(
        folder.resolve("m2"),
        new ArtifactCache(folder.resolve("cache")),
        new NexusClient(repositories, Map.of(), console),
        excludes,
        offline,
        console);
  }

  private ResolvedArtifact resolve(String version) {
    return resolve(LATEST.withVersion(version), null);
  }

  private void inNexus(String repository, String path, String content) throws Exception {
    Path file = Files.writeString(folder.resolve("content"), content);
    NEXUS.stubFor(get("/" + repository + FOLDER + path).willReturn(ok(content)));
    NEXUS.stubFor(
        get("/" + repository + FOLDER + path + ".sha1").willReturn(ok(Hashing.sha1(file) + "  x")));
  }

  private void metadata(String repository, String release, String... versions) {
    String list = "<version>" + String.join("</version><version>", versions) + "</version>";
    String xml =
        "<metadata><versioning><release>%s</release><versions>%s</versions></versioning></metadata>";
    NEXUS.stubFor(
        get("/" + repository + FOLDER + "maven-metadata.xml")
            .willReturn(ok(xml.formatted(release, list))));
  }

  private void locally(String version, String content) throws Exception {
    Path directory = Files.createDirectories(folder.resolve("m2" + FOLDER + version));
    Files.writeString(directory.resolve("orders-ear-" + version + ".ear"), content);
  }

  @Test
  void prefersTheLocalRepositoryAndDoesNotAskNexus() throws Exception {
    locally("1.0", "local");
    inNexus("one", "1.0/orders-ear-1.0.ear", "remote");

    var found = resolve("1.0");

    assertThat(found.source()).isEqualTo("local");
    assertThat(found.file()).hasContent("local");
    NEXUS.verify(0, getRequestedFor(anyUrl()));
  }

  @Test
  void triesRepositoriesInOrderAndReusesTheCache() throws Exception {
    inNexus("two", "1.0/orders-ear-1.0.ear", "remote");

    var first = resolve("1.0");
    int requests = NEXUS.getAllServeEvents().size();
    var second = resolve("1.0");

    assertThat(first.source()).isEqualTo("nexus:" + NEXUS.baseUrl() + "/two/");
    assertThat(first.file()).hasContent("remote").startsWith(folder.resolve("cache"));
    assertThat(second).isEqualTo(first);
    assertThat(NEXUS.getAllServeEvents()).hasSize(requests);
    assertThat(folder.resolve("m2")).doesNotExist();
  }

  @Test
  void downloadsAgainWhenTheCachedFileWasChanged() throws Exception {
    inNexus("one", "1.0/orders-ear-1.0.ear", "remote");
    Files.writeString(resolve("1.0").file(), "tampered");

    assertThat(resolve("1.0").file()).hasContent("remote");
  }

  @Test
  void latestIsTheHighestReleaseAcrossRepositoriesNotTheReleaseField() throws Exception {
    metadata("one", "1.9.1", "1.9.0", "1.10.0", "1.9.1", "2.0.0-SNAPSHOT", "../../evil");
    metadata("two", "1.2.0", "1.2.0", "1.11.0-RC1");
    excludes = List.of(Pattern.compile(".*-RC\\d+"));
    inNexus("one", "1.10.0/orders-ear-1.10.0.ear", "ten");

    var found = resolve(LATEST, null);

    assertThat(found.coordinates().version()).isEqualTo("1.10.0");
    assertThat(found.requestedVersion()).isNull();
    assertThat(messages.toString()).contains("Nexus names 1.2.0, 1.9.1 as <release>");
  }

  @Test
  void usesALocalCopyOfTheLatestRelease() throws Exception {
    metadata("one", "1.0", "1.0");
    locally("1.0", "local");

    assertThat(resolve(LATEST, null).source()).isEqualTo("local");
  }

  @Test
  void resolvesSnapshotsToTheirTimestampedFile() throws Exception {
    NEXUS.stubFor(
        get("/one" + FOLDER + "1.0-SNAPSHOT/maven-metadata.xml")
            .willReturn(
                ok(
                    """
                    <metadata><versioning><snapshotVersions>
                      <snapshotVersion><extension>pom</extension><value>1.0-20260101.101010-1</value></snapshotVersion>
                      <snapshotVersion><classifier>x</classifier><extension>ear</extension><value>1.0-20260101.101010-2</value></snapshotVersion>
                      <snapshotVersion><extension>ear</extension><value>1.0-20260101.101010-3</value></snapshotVersion>
                    </snapshotVersions></versioning></metadata>\
                    """)));
    inNexus("one", "1.0-SNAPSHOT/orders-ear-1.0-20260101.101010-3.ear", "snapshot");

    var online = resolve("1.0-SNAPSHOT");
    offline = true;
    var fromCache = resolve("1.0-SNAPSHOT");

    assertThat(online.file()).hasFileName("orders-ear-1.0-20260101.101010-3.ear");
    assertThat(online.coordinates().version()).isEqualTo("1.0-SNAPSHOT");
    assertThat(fromCache).isEqualTo(online);
  }

  @Test
  void includesTheClassifierInTheFileName() throws Exception {
    inNexus("one", "1.0/orders-ear-1.0-full.ear", "classified");

    var found = resolve(Coordinates.of("com.acme:orders-ear:full", "ear", "1.0"), null);

    assertThat(found.file()).hasContent("classified");
    assertThat(found.coordinates()).hasToString("com.acme:orders-ear:ear:full:1.0");
  }

  @Test
  void rejectsAWrongChecksumAndKeepsNothing() throws Exception {
    inNexus("one", "1.0/orders-ear-1.0.ear", "remote");
    NEXUS.stubFor(get("/one" + FOLDER + "1.0/orders-ear-1.0.ear.sha1").willReturn(ok("abc")));

    assertThatThrownBy(() -> resolve("1.0")).hasMessageContaining("Checksum mismatch");
    assertThat(folder.resolve("cache" + FOLDER + "1.0")).isEmptyDirectory();
  }

  @Test
  void warnsWhenThereIsNoChecksum() {
    NEXUS.stubFor(get("/one" + FOLDER + "1.0/orders-ear-1.0.ear").willReturn(ok("remote")));

    assertThat(resolve("1.0").file()).hasContent("remote");
    assertThat(messages.toString()).contains("was not verified");
  }

  @Test
  void listsEveryUrlTriedWhenNothingIsFound() {
    assertThatThrownBy(() -> resolve("1.0"))
        .isInstanceOf(WfstackException.class)
        .hasMessageContaining("/one" + FOLDER + "1.0/orders-ear-1.0.ear")
        .hasMessageContaining("/two" + FOLDER + "1.0/orders-ear-1.0.ear");
  }

  @Test
  void serverErrorsAreNotMistakenForNotFound() {
    NEXUS.stubFor(get(anyUrl()).willReturn(aResponse().withStatus(401)));

    assertThatThrownBy(() -> resolve(LATEST, null))
        .hasMessageContaining("HTTP 401")
        .hasMessageContaining("nexus.credentials");
  }

  @Test
  void offlineNeverAsksNexus() throws Exception {
    offline = true;
    locally("1.0", "local");

    assertThat(resolve("1.0").source()).isEqualTo("local");
    assertThatThrownBy(() -> resolve("2.0")).hasMessageContaining("--offline");
    assertThatThrownBy(() -> resolve(LATEST, null)).hasMessageContaining("--offline");
    NEXUS.verify(0, getRequestedFor(anyUrl()));
  }

  @Test
  void sendsCredentialsToNexusButNotToARedirectTarget() throws Exception {
    credentials = new Credentials("user", "s3cret");
    inNexus("one", "1.0/orders-ear-1.0.ear", "unused");
    NEXUS.stubFor(
        get("/one" + FOLDER + "1.0/orders-ear-1.0.ear")
            .willReturn(
                aResponse()
                    .withStatus(302)
                    .withHeader("Location", STORAGE.baseUrl() + "/blob?signature=abc")));
    STORAGE.stubFor(get(urlEqualTo("/blob?signature=abc")).willReturn(ok("unused")));

    assertThat(resolve("1.0").file()).hasContent("unused");

    NEXUS.verify(
        getRequestedFor(urlEqualTo("/one" + FOLDER + "1.0/orders-ear-1.0.ear"))
            .withBasicAuth(
                new com.github.tomakehurst.wiremock.client.BasicCredentials("user", "s3cret")));
    STORAGE.verify(getRequestedFor(anyUrl()).withoutHeader("Authorization"));
    assertThat(messages.toString())
        .contains("GET ")
        .doesNotContain("s3cret", "signature", credentials.basicAuth());
  }

  @Test
  void lockedVersionWinsAndItsChecksumMustMatch() throws Exception {
    locally("1.0", "old");
    metadata("one", "2.0", "1.0", "2.0");
    String sha = Hashing.sha256(folder.resolve("m2" + FOLDER + "1.0/orders-ear-1.0.ear"));
    var locked = new LockFile.Entry("com.acme:orders-ear:ear:1.0", null, "local", sha);

    assertThat(resolve(LATEST, locked).coordinates().version()).isEqualTo("1.0");
    assertThatThrownBy(() -> resolve(LATEST.withVersion("2.0"), locked))
        .hasMessageContaining("wfstack resolve");

    locally("1.0", "rebuilt");
    assertThatThrownBy(() -> resolve(LATEST, locked)).hasMessageContaining("differs from the lock");
  }

  @Test
  void checksADownloadAgainstASecondChecksumAddress() throws Exception {
    var server = new Coordinates("org.wildfly", "wildfly-dist", null, "tar.gz", "10");
    String url = NEXUS.baseUrl() + "/wildfly-10.tar.gz";
    String checksum = STORAGE.baseUrl() + "/wildfly-dist-10.tar.gz.sha1";
    NEXUS.stubFor(get("/wildfly-10.tar.gz").willReturn(ok("server")));
    STORAGE.stubFor(get("/wildfly-dist-10.tar.gz.sha1").willReturn(ok("wrong")));

    assertThatThrownBy(() -> resolver().resolveFromUrl(server, url, checksum))
        .hasMessageContaining("Checksum mismatch");

    String sha1 = Hashing.sha1(Files.writeString(folder.resolve("server"), "server"));
    STORAGE.stubFor(get("/wildfly-dist-10.tar.gz.sha1").willReturn(ok(sha1)));
    assertThat(resolver().resolveFromUrl(server, url, checksum).file()).hasContent("server");
    offline = true;
    assertThat(resolver().resolveFromUrl(server, url, checksum).file()).hasContent("server");
  }

  @Test
  void latestSkipsVersionsWithoutTheFile() throws Exception {
    metadata("one", "1.2", "1.0", "1.1", "1.2");
    inNexus("two", "1.0/orders-ear-1.0.ear", "one");

    assertThat(resolve(LATEST, null).coordinates().version()).isEqualTo("1.0");
    assertThat(messages.toString())
        .contains("using 1.0, because there is no .ear file for 1.2, 1.1");
  }

  @Test
  void latestGivesUpWhenNoVersionHasTheFile() {
    metadata("one", "1.2", "1.1", "1.2");

    assertThatThrownBy(() -> resolve(LATEST, null))
        .isInstanceOf(WfstackException.class)
        .hasMessageContaining("no .ear file for 1.2, 1.1");
  }
}
