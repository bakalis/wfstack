package com.bakalis.wfstack.config;

import com.bakalis.wfstack.config.StackConfig.Component;
import com.bakalis.wfstack.plan.ComponentType;
import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Replaces ${component:NAME.address} and the like with where the component can be reached. */
final class ComponentReferences {
  private static final String START = "${component:";
  private static final Pattern REFERENCE =
      Pattern.compile("\\$\\{component:([a-z0-9-]+)\\.(address|host|port)}");

  private final Map<String, Component> components;
  private final BiConsumer<JsonPointer, String> problems;

  ComponentReferences(Map<String, Component> components, BiConsumer<JsonPointer, String> problems) {
    this.components = components;
    this.problems = problems;
  }

  JsonNode resolve(JsonNode node, JsonPointer at) {
    if (node.isObject()) {
      var object = JsonNodeFactory.instance.objectNode();
      node.properties()
          .forEach(
              e -> object.set(e.getKey(), resolve(e.getValue(), at.appendProperty(e.getKey()))));
      return object;
    }
    if (node.isArray()) {
      var array = JsonNodeFactory.instance.arrayNode();
      node.forEach(item -> array.add(resolve(item, at.appendIndex(array.size()))));
      return array;
    }
    if (!node.isTextual() || !node.asText().contains(START)) {
      return node;
    }
    String text =
        REFERENCE
            .matcher(node.asText())
            .replaceAll(
                match -> Matcher.quoteReplacement(value(at, match.group(1), match.group(2))));
    if (text.contains(START)) {
      problems.accept(
          at, "malformed reference; write it as ${component:NAME.address}, .host or .port");
    }
    return JsonNodeFactory.instance.textNode(text);
  }

  private String value(JsonPointer at, String name, String part) {
    Component component = components.get(name);
    if (component == null) {
      problems.accept(at, "no component named '" + name + "'");
      return "";
    }
    if (part.equals("host")) {
      return name;
    }
    Integer port = ComponentType.of(component).port(component);
    if (port == null) {
      problems.accept(at, "component '" + name + "' has no port setting");
      return "";
    }
    return part.equals("port") ? port.toString() : name + ":" + port;
  }
}
