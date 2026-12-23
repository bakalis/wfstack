package com.bakalis.wfstack.config;

import com.bakalis.wfstack.util.WfstackException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Environment variables from the shell, and from a .env file next to the config. */
public final class Environment {
  private static final Pattern REFERENCE = Pattern.compile("\\$\\{env:([A-Za-z_][A-Za-z0-9_]*)}");
  private static final Pattern ENV_LINE =
      Pattern.compile("(?:export\\s+)?([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*(.*)");

  private final Map<String, String> values;

  public Environment(Map<String, String> values) {
    this.values = Map.copyOf(values);
  }

  /** The shell wins over the .env file, as in Docker Compose. */
  public static Environment load(Map<String, String> shell, Path configFile) {
    Map<String, String> values = new HashMap<>();
    Path envFile = configFile.toAbsolutePath().resolveSibling(".env");
    if (Files.isRegularFile(envFile)) {
      try {
        for (String line : Files.readAllLines(envFile)) {
          Matcher matcher = ENV_LINE.matcher(line.strip());
          if (matcher.matches()) {
            values.put(matcher.group(1), unquote(matcher.group(2)));
          }
        }
      } catch (IOException e) {
        throw new WfstackException("Cannot read " + envFile + ": " + e.getMessage(), e);
      }
    }
    values.putAll(shell);
    return new Environment(values);
  }

  private static String unquote(String value) {
    if (!value.isEmpty() && (value.charAt(0) == '"' || value.charAt(0) == '\'')) {
      int end = value.indexOf(value.charAt(0), 1);
      if (end > 0) {
        return value.substring(1, end);
      }
    }
    return value.replaceFirst("(^|\\s+)#.*$", "");
  }

  public boolean isSet(String name) {
    return values.containsKey(name);
  }

  /** Variables in a text that are set, but to nothing: NAME= in .env. */
  List<String> emptyIn(String text) {
    return namesIn(text).stream().filter(name -> isSet(name) && get(name).isBlank()).toList();
  }

  /** The value, or null when the variable is not set. */
  public String get(String name) {
    return values.get(name);
  }

  static String notSet(String name) {
    return "environment variable " + name + " is not set in the shell or in .env";
  }

  /** True when the text is one reference and nothing else. */
  static boolean isReference(String text) {
    return REFERENCE.matcher(text).matches();
  }

  /** True for something like ${env:MY-NAME}, which would otherwise be taken literally. */
  static boolean hasMalformedReference(String text) {
    return REFERENCE.matcher(text).replaceAll("").contains("${env:");
  }

  /** Names of the variables that a text refers to. */
  public static List<String> namesIn(String text) {
    return REFERENCE.matcher(text).results().map(match -> match.group(1)).toList();
  }

  /** Rewrites every reference, for example to the syntax of another tool. */
  public static String rewrite(String text, UnaryOperator<String> syntax) {
    return REFERENCE
        .matcher(text)
        .replaceAll(match -> Matcher.quoteReplacement(syntax.apply(match.group(1))));
  }

  /** Replaces every reference with its value. For values the tool itself uses, never for output. */
  public String expand(String text) {
    return REFERENCE
        .matcher(text)
        .replaceAll(match -> {
          String value = values.get(match.group(1));
          if (value == null) {
            throw new WfstackException("Environment variable " + match.group(1) + " is not set");
          }
          return Matcher.quoteReplacement(value);
        });
  }
}
