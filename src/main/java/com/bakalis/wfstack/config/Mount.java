package com.bakalis.wfstack.config;

import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * One entry of a runtime's volumes: "source:/target", with ":ro" for read-only. The source is a
 * declared volume, or a path on this computer.
 */
public record Mount(String source, String target, boolean readOnly) {
  // Greedy, so the colon in C:\data belongs to the source.
  private static final Pattern FORMAT = Pattern.compile("(.+):(/[A-Za-z0-9._/-]+?)/?(:ro|:rw)?");
  private static final Pattern PATH = Pattern.compile("(?:[./~$]|[A-Za-z]:[\\\\/]).*");

  /** Null when the text has another format. */
  public static Mount parse(String text) {
    var matcher = FORMAT.matcher(text);
    return matcher.matches()
        ? new Mount(matcher.group(1), matcher.group(2), ":ro".equals(matcher.group(3)))
        : null;
  }

  /** False for the name of a volume. */
  public boolean isPath() {
    return PATH.matcher(source).matches();
  }

  /**
   * The absolute path of the source. Relative ones start at the config file's folder. A path with a
   * reference to a variable is returned as it is.
   */
  public String hostPath(Path configFile) {
    if (source.contains("${env:")) {
      return source;
    }
    String path =
        source.equals("~") || source.startsWith("~/")
            ? System.getProperty("user.home") + source.substring(1)
            : source;
    return configFile.toAbsolutePath().resolveSibling(path).normalize().toString();
  }
}
