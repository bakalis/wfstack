package com.bakalis.wfstack.config;

import java.nio.file.Path;
import java.util.regex.Pattern;

/** Paths on this computer, as they are written in the config. */
public final class HostPath {
  private static final Pattern PATH = Pattern.compile("(?:[./~$]|[A-Za-z]:[\\\\/]).*");

  private HostPath() {}

  /** False for a name, and for Maven coordinates. */
  public static boolean isPath(String text) {
    return PATH.matcher(text).matches();
  }

  /** Relative paths start at the config file's folder. */
  public static Path resolve(String text, Path configFile) {
    String path =
        text.equals("~") || text.startsWith("~/")
            ? System.getProperty("user.home") + text.substring(1)
            : text;
    return configFile.toAbsolutePath().resolveSibling(path).normalize();
  }
}
