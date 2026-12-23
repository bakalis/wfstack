package com.bakalis.wfstack.config;

import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** A YAML file as a JSON tree that remembers the line and column of every value. */
final class YamlDocument {
  private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
  private static final Pattern RESOURCE = Pattern.compile("/(networks|volumes)/[^/]+");
  private static final Pattern VARIABLE =
      Pattern.compile(
          "(/(runtimes|services|components)/[^/]+)?/environment/[^/]+|/services/[^/]+/systemProperties/[^/]+"
              + "|/resourceAdapters/.+/properties/[^/]+|/resourceAdapters/[^/]+/properties/[^/]+");

  private final String fileName;
  private final Map<JsonPointer, JsonLocation> locations = new HashMap<>();
  private final JsonNode root;

  /** Throws a JsonProcessingException with a location when the text is not valid YAML. */
  YamlDocument(String fileName, String yaml) throws IOException {
    this.fileName = fileName;
    var factory =
        YAMLFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
    try (JsonParser parser = factory.createParser(yaml)) {
      root = parser.nextToken() == null ? NODES.missingNode() : read(parser, JsonPointer.empty());
    }
  }

  JsonNode root() {
    return root;
  }

  /** Location of a value, or of the nearest parent that is in the file. */
  String locate(JsonPointer pointer) {
    for (JsonPointer at = pointer; at != null; at = at.head()) {
      if (locations.containsKey(at)) {
        return format(fileName, locations.get(at));
      }
    }
    return fileName;
  }

  static String format(String fileName, JsonProcessingException e) {
    return e.getLocation() == null ? fileName : format(fileName, e.getLocation());
  }

  private static String format(String fileName, JsonLocation location) {
    return fileName + ":" + location.getLineNr() + ":" + location.getColumnNr();
  }

  private JsonNode read(JsonParser parser, JsonPointer pointer) throws IOException {
    locations.putIfAbsent(pointer, parser.currentTokenLocation());
    // Variables and properties are text, so 1.10 and true stay exactly as written.
    if (parser.currentToken().isScalarValue()
        && parser.currentToken() != JsonToken.VALUE_NULL
        && VARIABLE.matcher(pointer.toString()).matches()) {
      return NODES.textNode(parser.getText());
    }
    // The parser gives an empty text for "backend:" with nothing after it.
    if (parser.currentToken() == JsonToken.VALUE_STRING
        && parser.getText().isEmpty()
        && RESOURCE.matcher(pointer.toString()).matches()) {
      return NODES.nullNode();
    }
    switch (parser.currentToken()) {
      case START_OBJECT -> {
        var object = NODES.objectNode();
        while (parser.nextToken() == JsonToken.FIELD_NAME) {
          String name = parser.currentName();
          JsonPointer child = pointer.appendProperty(name);
          // Point at the key: for a nested object the value starts on the next line.
          locations.put(child, parser.currentTokenLocation());
          parser.nextToken();
          object.set(name, read(parser, child));
        }
        return object;
      }
      case START_ARRAY -> {
        var array = NODES.arrayNode();
        while (parser.nextToken() != JsonToken.END_ARRAY) {
          array.add(read(parser, pointer.appendIndex(array.size())));
        }
        return array;
      }
      case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> {
        // An unquoted artifact version such as 1.10 must not turn into the number 1.1.
        if (pointer.tail() != null
            && pointer.last().getMatchingProperty().equals("version")
            && !pointer.head().equals(JsonPointer.empty())) {
          return NODES.textNode(parser.getText());
        }
        return parser.currentToken() == JsonToken.VALUE_NUMBER_INT
            ? NODES.numberNode(parser.getBigIntegerValue())
            : NODES.numberNode(parser.getDecimalValue());
      }
      case VALUE_TRUE -> {
        return NODES.booleanNode(true);
      }
      case VALUE_FALSE -> {
        return NODES.booleanNode(false);
      }
      case VALUE_NULL -> {
        return NODES.nullNode();
      }
      default -> {
        return NODES.textNode(parser.getText());
      }
    }
  }
}
