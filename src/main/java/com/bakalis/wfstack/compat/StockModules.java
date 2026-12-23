package com.bakalis.wfstack.compat;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** The modules that come with each WildFly version, from stock-modules.txt. */
final class StockModules {
  private static final int NEWEST = 42;

  /** Part of JBoss Modules or, for WildFly 14 and later, of the JDK. */
  private static final Pattern BUILT_IN =
      Pattern.compile("org\\.jboss\\.modules|(?:java|jdk)\\..+");

  /** Module name to version ranges, such as "10-26,30". */
  private final Map<String, String> versions = new HashMap<>();

  StockModules() {
    try (InputStream in = StockModules.class.getResourceAsStream("/stock-modules.txt")) {
      new String(in.readAllBytes(), StandardCharsets.UTF_8)
          .lines()
          .filter(line -> !line.startsWith("#"))
          .map(line -> line.split(" "))
          .forEach(parts -> versions.put(parts[0], parts[1]));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** A slot other than main follows a colon in the name. */
  boolean contains(String module, String wildflyVersion) {
    int major = Math.min(CompatMatrix.major(wildflyVersion), NEWEST);
    if (BUILT_IN.matcher(module).matches()) {
      return major >= 14 || module.startsWith("org.");
    }
    return Stream.of(versions.getOrDefault(module, "").split(","))
        .filter(range -> !range.isEmpty())
        .map(range -> range.split("-"))
        .anyMatch(range ->
            Integer.parseInt(range[0]) <= major
                && major <= Integer.parseInt(range[range.length - 1]));
  }
}
