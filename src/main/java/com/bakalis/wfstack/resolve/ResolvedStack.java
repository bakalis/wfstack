package com.bakalis.wfstack.resolve;

import com.bakalis.wfstack.config.StackConfig;
import java.util.SortedMap;

/**
 * The config plus one artifact per service and per driver. Drivers are keyed by name, or by name
 * and Java version ("oracle:java8") when an override applies. Libraries are the JARs of modules and
 * the RARs, keyed by type and the text in the config ("jar:./lib/a.jar").
 */
public record ResolvedStack(
    StackConfig config,
    SortedMap<String, ResolvedArtifact> services,
    SortedMap<String, ResolvedArtifact> drivers,
    SortedMap<String, ResolvedArtifact> libraries) {

  static String libraryKey(String extension, String source) {
    return extension + ":" + source;
  }

  public ResolvedArtifact library(String extension, String source) {
    return libraries.get(libraryKey(extension, source));
  }
}
