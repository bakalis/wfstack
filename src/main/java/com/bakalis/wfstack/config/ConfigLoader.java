package com.bakalis.wfstack.config;

import com.bakalis.wfstack.compat.Finding;
import com.bakalis.wfstack.compat.Finding.Level;
import com.bakalis.wfstack.util.WfstackException;
import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

/** Reads a config file: YAML syntax, then the schema, then the rules a schema cannot express. */
public final class ConfigLoader {
  private static final String SCHEMA = "/schema/wildfly-stack.schema.json";

  private final Map<String, String> shell;

  public ConfigLoader(Map<String, String> shell) {
    this.shell = shell;
  }

  /** Loads a config to look at it: a literal password is only a warning. */
  public LoadedConfig load(Path file) {
    return load(file, Level.WARNING);
  }

  /** Loads a config to generate files from it: a literal password is an error. */
  public LoadedConfig loadForGeneration(Path file) {
    return load(file, Level.ERROR);
  }

  private LoadedConfig load(Path file, Level literalSecrets) {
    String fileName = file.getFileName().toString();
    String yaml;
    try {
      yaml = Files.readString(file);
    } catch (IOException e) {
      throw new WfstackException(
          Files.exists(file) ? "Cannot read " + file + ": " + e : "No config file at " + file, e);
    }
    var environment = Environment.load(shell, file);
    YamlDocument document;
    try {
      document = new YamlDocument(fileName, yaml);
    } catch (JsonProcessingException e) {
      String message = "not valid YAML: " + e.getOriginalMessage().lines().findFirst().orElse("");
      var finding = new Finding(Level.ERROR, message, YamlDocument.format(fileName, e));
      return new LoadedConfig(file, null, environment, List.of(finding), at -> fileName);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    List<Finding> findings = new ArrayList<>();
    BiConsumer<JsonPointer, String> problems =
        (at, message) ->
            findings.add(
                new Finding(Level.ERROR, describe(at) + ": " + message, document.locate(at)));
    var variables = new EnvironmentReferences(environment, problems);
    var templates = new DatasourceTemplates(problems);
    JsonNode root = templates.merge(variables.resolve(document.root()));
    var unusable = new HashSet<>(variables.unfilled());
    unusable.addAll(templates.unmerged());
    List<Finding> schemaErrors = checkSchema(document, root, unusable);
    if (!schemaErrors.isEmpty() || !unusable.isEmpty()) {
      findings.addAll(schemaErrors);
      return new LoadedConfig(file, null, environment, List.copyOf(findings), at -> fileName);
    }
    var components = new ComponentReferences(bind(root).components(), problems);
    StackConfig config = bind(components.resolve(root));
    findings.addAll(new ConfigRules(file, document, config, environment, literalSecrets).check());
    return new LoadedConfig(
        file, config, environment, findings, at -> document.locate(JsonPointer.compile(at)));
  }

  private static StackConfig bind(JsonNode root) {
    var fields = root.deepCopy();
    // The format version is checked by the schema, and templates are merged: no information left.
    ((com.fasterxml.jackson.databind.node.ObjectNode) fields)
        .remove(List.of("version", DatasourceTemplates.KEY));
    try {
      return new ObjectMapper().treeToValue(fields, StackConfig.class);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("The schema accepts a config the model does not", e);
    }
  }

  /** Checks the values with their variables filled in; those that could not be are left out. */
  private static List<Finding> checkSchema(
      YamlDocument document, JsonNode root, Set<JsonPointer> unfilled) {
    if (root.isMissingNode()) {
      return List.of(
          new Finding(Level.ERROR, "the file is empty", document.locate(JsonPointer.empty())));
    }
    return schema().validate(root).stream()
        .filter(error ->
            !unfilled.contains(JsonPointer.compile(error.getInstanceLocation().toString())))
        .map(error -> {
          JsonPointer at = JsonPointer.compile(error.getInstanceLocation().toString());
          boolean unknownKey = "additionalProperties".equals(error.getKeyword());
          String where = at.equals(JsonPointer.empty()) ? "" : describe(at) + ": ";
          if (unknownKey && error.getProperty() != null) {
            return new Finding(
                Level.ERROR,
                where + "unknown key '" + error.getProperty() + "'",
                document.locate(at.appendProperty(error.getProperty())));
          }
          return new Finding(
              Level.ERROR, where + error.getMessage() + origin(document, at), document.locate(at));
        })
        .distinct()
        .toList();
  }

  /** The file shows only the reference, so an error about the value has to name the variable. */
  private static String origin(YamlDocument document, JsonPointer at) {
    List<String> names = Environment.namesIn(document.root().at(at).asText());
    return names.isEmpty() ? "" : " (value from " + String.join(", ", names) + ")";
  }

  /** "/services/0/name" as "services[0].name". */
  static String describe(JsonPointer pointer) {
    return pointer.toString().substring(1).replaceAll("/(\\d+)(?=/|$)", "[$1]").replace('/', '.');
  }

  private static Schema schema() {
    try (InputStream in = ConfigLoader.class.getResourceAsStream(SCHEMA)) {
      return SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
          .getSchema(in, InputFormat.JSON);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
