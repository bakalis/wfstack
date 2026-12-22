package com.bakalis.wfstack.resolve;

import com.bakalis.wfstack.config.StackConfig;
import java.util.SortedMap;

/**
 * The config plus one artifact per service and per driver. Drivers are keyed by name, or by name
 * and Java version ("oracle:java8") when an override applies.
 */
public record ResolvedStack(
    StackConfig config,
    SortedMap<String, ResolvedArtifact> services,
    SortedMap<String, ResolvedArtifact> drivers) {}
