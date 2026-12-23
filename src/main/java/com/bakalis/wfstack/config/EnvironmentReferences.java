package com.bakalis.wfstack.config;

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

/**
 * Handles ${env:NAME} in the config. There are two kinds of values:
 *
 * <ul>
 *   <li>Those listed in {@link #READ_AT_START} are read by WildFly or Docker Compose when the
 *       containers start. They keep their references, so no secret gets into a generated file.
 *   <li>All others are read by wfstack itself. They are filled in here, once, before the schema is
 *       checked, so the rest of the code never sees a reference in them.
 * </ul>
 */
final class EnvironmentReferences {
  private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

  /** A new setting that may hold a secret, or that WildFly should read, belongs in this list. */
  private static final Pattern READ_AT_START =
      Pattern.compile(
          String.join(
              "|",
              "(/(runtimes|services|components)/[^/]+)?/environment/[^/]+",
              "/services/[^/]+/systemProperties/[^/]+",
              "/services/[^/]+/datasources/[^/]+/(url|user|password)",
              "/datasourceTemplates/[^/]+/(url|user|password)",
              "/resourceAdapters/[^/]+/((connectionFactories|adminObjects)/[^/]+/)?properties/[^/]+",
              "/(runtimes|services)/[^/]+/cli/[^/]+",
              "/(runtimes|components)/[^/]+/volumes/[^/]+",
              "/runtimes/[^/]+/javaOpts",
              "/components/[^/]+/(command|ready)/[^/]+",
              "/managementConsole/(user|password)"));

  /** Numbers and yes/no settings; a variable is always text, so these are converted. */
  private static final Pattern NOT_TEXT =
      Pattern.compile(
          String.join(
              "|",
              "/startupTimeout",
              "/ports/[^/]+",
              "/proxy/port",
              "/runtimes/[^/]+/java",
              "/components/[^/]+/port",
              "/(services/[^/]+/datasources|datasourceTemplates)/[^/]+/(xa|pool/(min|max))",
              "/resourceAdapters/[^/]+/(defaultForBeans|connectionFactories/[^/]+/pool/(min|max))",
              "/nexus/allowInsecureHttp",
              "/managementConsole/enabled",
              "/(networks|volumes)/[^/]+/external"));

  private final Environment environment;
  private final BiConsumer<JsonPointer, String> problems;
  private final Set<JsonPointer> unfilled = new HashSet<>();

  EnvironmentReferences(Environment environment, BiConsumer<JsonPointer, String> problems) {
    this.environment = environment;
    this.problems = problems;
  }

  /** Checks every reference, and fills in those that wfstack itself reads. */
  JsonNode resolve(JsonNode root) {
    return TextValues.replace(root, this::value);
  }

  /** Values that wfstack needs but that could not be filled in; each has a problem reported. */
  Set<JsonPointer> unfilled() {
    return unfilled;
  }

  private JsonNode value(JsonPointer at, String text) {
    boolean filledIn = !READ_AT_START.matcher(at.toString()).matches();
    List<String> found = problemsIn(text, filledIn);
    found.forEach(problem -> problems.accept(at, problem));
    if (!filledIn) {
      return NODES.textNode(text);
    }
    if (!found.isEmpty()) {
      unfilled.add(at);
      return NODES.textNode(text);
    }
    String value = environment.expand(text);
    // Only a text that had a reference: port: "80" in quotes stays the mistake it is.
    return !value.equals(text) && NOT_TEXT.matcher(at.toString()).matches()
        ? typed(value)
        : NODES.textNode(value);
  }

  private List<String> problemsIn(String text, boolean filledIn) {
    if (Environment.hasMalformedReference(text)) {
      return List.of("malformed reference; write it as ${env:NAME}");
    }
    return Environment.namesIn(text).stream()
        .distinct()
        .filter(name -> !environment.isSet(name) || filledIn && environment.get(name).isBlank())
        .map(name ->
            environment.isSet(name)
                ? "environment variable " + name + " is empty"
                : Environment.notSet(name))
        .toList();
  }

  /** Anything else stays text, which the schema then rejects. */
  private static JsonNode typed(String value) {
    if (value.matches("\\d{1,9}")) {
      return NODES.numberNode(Integer.parseInt(value));
    }
    return value.equals("true") || value.equals("false")
        ? NODES.booleanNode(Boolean.parseBoolean(value))
        : NODES.textNode(value);
  }
}
