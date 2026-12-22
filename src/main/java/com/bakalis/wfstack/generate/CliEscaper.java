package com.bakalis.wfstack.generate;

import com.bakalis.wfstack.config.Environment;
import java.util.List;
import java.util.stream.Collectors;

/** Writes config values so that jboss-cli reads them back unchanged. */
final class CliEscaper {
  private CliEscaper() {}

  /** A quoted value. References become WildFly expressions, which the server resolves at start. */
  static String quote(String value) {
    if (value.chars().anyMatch(Character::isISOControl)) {
      throw new IllegalArgumentException("line breaks and control characters are not allowed");
    }
    return '"' + expressions(value).replace("\\", "\\\\").replace("\"", "\\\"") + '"';
  }

  /** Quoted values separated by commas. */
  static String quoteAll(List<?> values) {
    return values.stream().map(value -> quote((String) value)).collect(Collectors.joining(","));
  }

  /** A raw line from the config: only its references are translated. */
  static String expressions(String text) {
    return Environment.rewrite(text, name -> "${env." + name + "}");
  }
}
