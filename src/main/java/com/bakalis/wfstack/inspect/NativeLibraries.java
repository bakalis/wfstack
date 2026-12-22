package com.bakalis.wfstack.inspect;

import com.bakalis.wfstack.inspect.EarReport.NativeLibrary;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Groups the builds of one native library, so "x86-64 only" can be told from "one per CPU". */
public final class NativeLibraries {
  private static final String CPU_IN_NAME = "(?i)[-_.]?(?:x86[-_]64|amd64|aarch[-_]?64|arm64)";

  private NativeLibraries() {}

  /**
   * Library name without CPU suffix, mapped to those of the two supported architectures it is built
   * for. Only Linux libraries (.so).
   */
  public static Map<String, Set<String>> architecturesByName(List<NativeLibrary> libraries) {
    Map<String, Set<String>> result = new TreeMap<>();
    for (NativeLibrary library : libraries) {
      if (ElfReader.X86_64.equals(library.architecture())
          || ElfReader.AARCH64.equals(library.architecture())) {
        String file = library.location().substring(library.location().lastIndexOf('/') + 1);
        result
            .computeIfAbsent(file.replaceAll(CPU_IN_NAME, ""), name -> new TreeSet<>())
            .add(library.architecture());
      }
    }
    return result;
  }

  static boolean needsAmd64(List<NativeLibrary> libraries) {
    return architecturesByName(libraries).values().stream()
        .anyMatch(found -> found.contains(ElfReader.X86_64) && !found.contains(ElfReader.AARCH64));
  }
}
