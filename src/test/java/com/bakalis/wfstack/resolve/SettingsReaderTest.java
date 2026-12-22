package com.bakalis.wfstack.resolve;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sonatype.plexus.components.cipher.DefaultPlexusCipher;

class SettingsReaderTest {
  @TempDir Path home;

  private SettingsReader settings(String content) throws Exception {
    Files.createDirectories(home.resolve(".m2"));
    Files.writeString(home.resolve(".m2/settings.xml"), "<settings>" + content + "</settings>");
    return new SettingsReader(home, Map.of("PW", "from-env"));
  }

  private static String server(String password) {
    return "<servers><server><id>nexus</id><username>u</username><password>"
        + password
        + "</password></server></servers>";
  }

  @Test
  void findsTheLocalRepository() throws Exception {
    Path standard = home.resolve(".m2").resolve("repository");
    assertThat(new SettingsReader(home, Map.of()).localRepository()).isEqualTo(standard);
    assertThat(settings("").localRepository()).isEqualTo(standard);
    assertThat(settings("<localRepository>${user.home}/repo</localRepository>").localRepository())
        .isEqualTo(home.resolve("repo"));
  }

  @Test
  void readsPlainAndEnvironmentPasswords() throws Exception {
    assertThat(settings(server("plain")).credentials("nexus").password()).isEqualTo("plain");
    assertThat(settings(server("${env.PW}")).credentials("nexus").password()).isEqualTo("from-env");
    assertThatThrownBy(() -> settings(server("x")).credentials("other"))
        .hasMessageContaining("No <server> with id 'other'");
  }

  @Test
  void decryptsMaven3Passwords() throws Exception {
    var cipher = new DefaultPlexusCipher();
    // Maven encrypts the master password with this fixed key.
    String master = cipher.encryptAndDecorate("master", "settings.security");
    String password = cipher.encryptAndDecorate("s3cret", "master");
    var reader = settings(server(password));

    assertThatThrownBy(() -> reader.credentials("nexus")).hasMessageContaining("Cannot decrypt");

    Files.writeString(
        home.resolve(".m2/settings-security.xml"),
        "<settingsSecurity><master>" + master + "</master></settingsSecurity>");
    assertThat(reader.credentials("nexus").password()).isEqualTo("s3cret");
  }

  @Test
  void readsProxyVariables() {
    var shell = Map.of("HTTPS_PROXY", "http://proxy.corp:3128", "NO_PROXY", "10.0.0.1,.corp");
    var selector = new EnvProxySelector(shell, null);

    assertThat(selector.select(URI.create("https://repo.example.com/")))
        .containsExactly(
            new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.corp", 3128)));
    for (String direct : List.of("https://nexus.corp/", "https://localhost/", "http://a.com/")) {
      assertThat(selector.select(URI.create(direct))).containsExactly(Proxy.NO_PROXY);
    }
  }
}
