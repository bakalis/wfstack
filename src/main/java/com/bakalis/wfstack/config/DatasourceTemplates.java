package com.bakalis.wfstack.config;

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * Fills in the settings that a datasource takes from its template. This happens before the schema
 * is checked, so a merged datasource is checked like one that is written out.
 */
final class DatasourceTemplates {
  static final String KEY = "datasourceTemplates";
  private static final String TEMPLATE = "template";
  private static final String NAME = "{name}";

  private final BiConsumer<JsonPointer, String> problems;
  private final Set<JsonPointer> unmerged = new HashSet<>();

  DatasourceTemplates(BiConsumer<JsonPointer, String> problems) {
    this.problems = problems;
  }

  /** Datasources that name an unknown template, which is reported. */
  Set<JsonPointer> unmerged() {
    return unmerged;
  }

  /** The tree may have any shape, because the schema has not been checked yet. */
  JsonNode merge(JsonNode root) {
    JsonNode result = root.deepCopy();
    JsonNode services = result.path("services");
    for (int s = 0; s < services.size(); s++) {
      JsonNode datasources = services.path(s).path("datasources");
      for (int d = 0; d < datasources.size(); d++) {
        if (datasources.path(d) instanceof ObjectNode datasource
            && datasource.path(TEMPLATE).isTextual()) {
          var at = JsonPointer.compile("/services/" + s + "/datasources/" + d);
          merge(datasource, result.path(KEY), at);
        }
      }
    }
    return result;
  }

  private void merge(ObjectNode datasource, JsonNode templates, JsonPointer at) {
    String name = datasource.remove(TEMPLATE).asText();
    if (!(templates.path(name) instanceof ObjectNode template)) {
      problems.accept(at.appendProperty(TEMPLATE), "no datasource template named '" + name + "'");
      unmerged.add(at);
      return;
    }
    ObjectNode shared = template.deepCopy();
    for (String setting : List.of("jndi", "url")) {
      if (shared.path(setting).isTextual()) {
        String text = shared.get(setting).asText();
        shared.put(setting, text.replace(NAME, datasource.path("name").asText()));
      }
    }
    shared
        .properties()
        .forEach(entry -> {
          JsonNode own = datasource.get(entry.getKey());
          if (own == null) {
            datasource.set(entry.getKey(), entry.getValue());
          } else if (own instanceof ObjectNode ownSettings
              && entry.getValue() instanceof ObjectNode sharedSettings) {
            // The pool: min may come from one place and max from the other.
            datasource.set(entry.getKey(), sharedSettings.setAll(ownSettings));
          }
        });
  }
}
