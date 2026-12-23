package com.bakalis.wfstack.config;

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.util.function.BiFunction;

/** Copies a tree of config values, with every text passed through a function. Keys stay. */
final class TextValues {
  private TextValues() {}

  static JsonNode replace(JsonNode root, BiFunction<JsonPointer, String, JsonNode> replacement) {
    return replace(root, JsonPointer.empty(), replacement);
  }

  private static JsonNode replace(
      JsonNode node, JsonPointer at, BiFunction<JsonPointer, String, JsonNode> replacement) {
    if (node.isObject()) {
      var object = JsonNodeFactory.instance.objectNode();
      node.properties()
          .forEach(e ->
              object.set(
                  e.getKey(), replace(e.getValue(), at.appendProperty(e.getKey()), replacement)));
      return object;
    }
    if (node.isArray()) {
      var array = JsonNodeFactory.instance.arrayNode();
      node.forEach(item -> array.add(replace(item, at.appendIndex(array.size()), replacement)));
      return array;
    }
    return node.isTextual() ? replacement.apply(at, node.asText()) : node;
  }
}
