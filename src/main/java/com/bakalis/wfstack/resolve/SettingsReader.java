package com.bakalis.wfstack.resolve;

import com.bakalis.wfstack.util.Urls;
import com.bakalis.wfstack.util.WfstackException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;
import org.apache.maven.settings.Mirror;
import org.apache.maven.settings.Settings;
import org.apache.maven.settings.building.DefaultSettingsBuilderFactory;
import org.apache.maven.settings.building.DefaultSettingsBuildingRequest;
import org.apache.maven.settings.building.SettingsBuildingException;
import org.sonatype.plexus.components.cipher.DefaultPlexusCipher;
import org.sonatype.plexus.components.sec.dispatcher.DefaultSecDispatcher;
import org.sonatype.plexus.components.sec.dispatcher.SecDispatcherException;

/** Reads the user's ~/.m2/settings.xml and decrypts passwords the way Maven 3 does. */
final class SettingsReader {
  private final Path mavenHome;
  private final Settings settings;

  SettingsReader(Path userHome, Map<String, String> shell) {
    mavenHome = userHome.resolve(".m2");
    Path file = mavenHome.resolve("settings.xml");
    if (!Files.isRegularFile(file)) {
      settings = new Settings();
      return;
    }
    var properties = new Properties();
    properties.putAll(System.getProperties());
    properties.setProperty("user.home", userHome.toString());
    shell.forEach((name, value) -> properties.setProperty("env." + name, value));
    var request =
        new DefaultSettingsBuildingRequest()
            .setUserSettingsFile(file.toFile())
            .setSystemProperties(properties);
    try {
      settings =
          new DefaultSettingsBuilderFactory().newInstance().build(request).getEffectiveSettings();
    } catch (SettingsBuildingException e) {
      throw new WfstackException("Cannot read " + file + ": " + e.getMessage(), e);
    }
  }

  Path localRepository() {
    String configured = settings.getLocalRepository();
    return configured == null || configured.isBlank()
        ? mavenHome.resolve("repository")
        : Path.of(configured);
  }

  /**
   * The mirror that replaces a repository, or null. The id may be null: such a repository is
   * matched only by wildcards. An exact id match wins over patterns, and then the first mirror
   * wins.
   */
  Mirror mirrorOf(String id, URI url) {
    for (Mirror mirror : settings.getMirrors()) {
      if (id != null && id.equals(mirror.getMirrorOf())) {
        return mirror;
      }
    }
    for (Mirror mirror : settings.getMirrors()) {
      if (mirror.getMirrorOf() != null && matches(mirror.getMirrorOf(), id, url)) {
        return mirror;
      }
    }
    return null;
  }

  /** Maven's rules for mirrorOf: a list of ids, !ids and wildcards, where a named id decides. */
  private static boolean matches(String mirrorOf, String id, URI url) {
    boolean matched = false;
    for (String part : mirrorOf.split(",")) {
      String pattern = part.strip();
      if (id != null && pattern.equals("!" + id)) {
        return false;
      }
      if (pattern.equals(id)) {
        return true;
      }
      matched |=
          switch (pattern) {
            case "*" -> true;
            case "external:*" -> !Urls.isLoopback(url);
            case "external:http:*" -> Urls.isUnencrypted(url);
            default -> false;
          };
    }
    return matched;
  }

  /** The login of a server, or null when settings.xml has none for it. */
  Credentials credentialsIfPresent(String serverId) {
    var server = settings.getServer(serverId);
    return server == null || server.getUsername() == null || server.getPassword() == null
        ? null
        : credentials(serverId);
  }

  Credentials credentials(String serverId) {
    var server = settings.getServer(serverId);
    if (server == null || server.getUsername() == null || server.getPassword() == null) {
      throw new WfstackException(
          "No <server> with id '"
              + serverId
              + "', a username and a password in "
              + mavenHome.resolve("settings.xml"));
    }
    return new Credentials(server.getUsername(), decrypt(serverId, server.getPassword()));
  }

  private String decrypt(String serverId, String password) {
    try {
      var cipher = new DefaultPlexusCipher();
      if (!cipher.isEncryptedString(password)) {
        return password;
      }
      String securityFile = mavenHome.resolve("settings-security.xml").toString();
      return new DefaultSecDispatcher(cipher, Map.of(), securityFile).decrypt(password);
    } catch (SecDispatcherException e) {
      throw new WfstackException(
          "Cannot decrypt the password of server '"
              + serverId
              + "' using "
              + mavenHome.resolve("settings-security.xml"),
          e);
    }
  }
}
