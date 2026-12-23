package com.bakalis.wfstack.compat;

import com.bakalis.wfstack.util.WfstackException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Set;

/** What each WildFly version accepts, from compat-matrix.yaml. */
public final class CompatMatrix {
  /** The namespace is "javax" or "jakarta"; the range names the CLI template set. */
  public record Row(int from, int to, String range, String namespace, Set<Integer> java) {}

  private final List<Row> rows;

  private CompatMatrix(List<Row> rows) {
    this.rows = rows;
  }

  public static CompatMatrix load() {
    try (InputStream in = CompatMatrix.class.getResourceAsStream("/compat-matrix.yaml")) {
      return new CompatMatrix(
          new ObjectMapper(new YAMLFactory()).readValue(in, new TypeReference<List<Row>>() {}));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static int major(String wildflyVersion) {
    return Integer.parseInt(wildflyVersion.substring(0, wildflyVersion.indexOf('.')));
  }

  public Row row(String wildflyVersion) {
    int major = major(wildflyVersion);
    return rows.stream()
        .filter(row -> row.from() <= major && major <= row.to())
        .findFirst()
        .orElseThrow(() ->
            new WfstackException(
                "WildFly " + wildflyVersion + " is not supported; use 10 or later"));
  }
}
