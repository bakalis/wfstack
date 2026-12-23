package com.bakalis.wfstack.inspect;

import com.bakalis.wfstack.inspect.EarReport.BundledResource;
import com.bakalis.wfstack.inspect.EarReport.Bytecode;
import com.bakalis.wfstack.inspect.EarReport.Certainty;
import com.bakalis.wfstack.inspect.EarReport.ContextRoot;
import com.bakalis.wfstack.inspect.EarReport.DestinationType;
import com.bakalis.wfstack.inspect.EarReport.JmsDestination;
import com.bakalis.wfstack.inspect.EarReport.Namespace;
import com.bakalis.wfstack.inspect.EarReport.NamespaceUse;
import com.bakalis.wfstack.inspect.EarReport.NativeLibrary;
import com.bakalis.wfstack.inspect.EarReport.Reference;
import com.bakalis.wfstack.inspect.EarReport.ResourceKind;
import com.bakalis.wfstack.util.XmlNode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Accumulates findings across all archives of one EAR. Output is sorted, so reports are stable. */
final class ReportBuilder {
  /** The adapter is null for all but some message-driven beans. */
  private record Destination(String name, DestinationType type, String adapter) {}

  private record Bundled(ResourceKind kind, String name) {}

  private static final Comparator<Destination> BY_NAME =
      Comparator.comparing(Destination::name)
          .thenComparing(Destination::type)
          .thenComparing(
              Destination::adapter, Comparator.nullsFirst(Comparator.<String>naturalOrder()));

  private Bytecode bytecode;
  private final String[] applicationExamples = new String[2];
  private final String[] libraryExamples = new String[2];
  private final Map<String, String> declaredContextRoots = new HashMap<>();
  private final Set<String> declaredModules = new HashSet<>();
  private String libraryDirectory = "lib";
  private final List<ContextRoot> contextRoots = new ArrayList<>();
  private final Map<Destination, Set<String>> consumed = new TreeMap<>(BY_NAME);
  private final Map<Destination, Set<String>> produced = new TreeMap<>(BY_NAME);
  private final Map<Destination, Set<String>> possible = new TreeMap<>(BY_NAME);
  private final Map<Bundled, Set<String>> bundled =
      new TreeMap<>(Comparator.comparing(Bundled::kind).thenComparing(Bundled::name));
  private final Map<String, Set<String>> datasources = new TreeMap<>();
  private final Map<String, Set<String>> remoteEjbs = new TreeMap<>();
  private final Map<String, Set<String>> securityDomains = new TreeMap<>();
  private final Map<String, Set<String>> modules = new TreeMap<>();
  private final Map<String, Set<String>> resourceAdapters = new TreeMap<>();
  private final Map<String, Set<String>> computedLookups = new TreeMap<>();
  private final Map<String, Set<String>> possibleLookups = new TreeMap<>();
  private final List<NativeLibrary> nativeLibraries = new ArrayList<>();
  private final Set<String> warnings = new TreeSet<>();

  void bytecode(int major, String location) {
    if (bytecode == null || major > bytecode.classFileMajor()) {
      bytecode = new Bytecode(major, major - 44, location);
    }
  }

  void namespaces(boolean library, ClassFacts facts, String location) {
    String[] examples = library ? libraryExamples : applicationExamples;
    if (facts.usesJavax() && examples[0] == null) {
      examples[0] = location;
    }
    if (facts.usesJakarta() && examples[1] == null) {
      examples[1] = location;
    }
  }

  void applicationXml(XmlNode root) {
    String directory = root.childText("library-directory");
    if (directory != null) {
      libraryDirectory = directory.replaceAll("^/+|/+$", "");
    }
    for (XmlNode module : root.all("module")) {
      for (XmlNode child : module.children()) {
        if (child.name().equals("web")) {
          String war = child.childText("web-uri");
          String contextRoot = child.childText("context-root");
          if (war != null && contextRoot != null) {
            declaredContextRoots.put(war, contextRoot);
          }
        } else {
          declaredModules.add(child.text());
        }
      }
    }
  }

  boolean isDeclaredModule(String entry) {
    return declaredModules.contains(entry);
  }

  boolean isInLibraryDirectory(String entry) {
    return entry.startsWith(libraryDirectory + "/");
  }

  void war(String path, String jbossWebContextRoot) {
    String root = declaredContextRoots.getOrDefault(path, jbossWebContextRoot);
    if (root == null) {
      root = path.substring(path.lastIndexOf('/') + 1).replaceFirst("(?i)\\.war$", "");
    }
    // WildFly serves ROOT.war at the top.
    contextRoot(root.equals("ROOT") ? "/" : root, path);
  }

  void contextRoot(String root, String path) {
    // One form for each path, so that they can be compared.
    String normal = "/" + root.replaceFirst("^/+", "").replaceFirst("/+$", "");
    contextRoots.add(new ContextRoot(normal, path));
  }

  void consumed(String name, DestinationType type, String adapter, String location) {
    add(consumed, new Destination(name, type, adapter), location);
  }

  void produced(String name, DestinationType type, String location) {
    add(produced, new Destination(name, type, null), location);
  }

  void possibleDestination(String name, String location) {
    DestinationType type =
        name.contains("/queue/")
            ? DestinationType.QUEUE
            : name.contains("/topic/") ? DestinationType.TOPIC : DestinationType.UNKNOWN;
    add(possible, new Destination(name, type, null), location);
  }

  void bundled(ResourceKind kind, String name, String location) {
    add(bundled, new Bundled(kind, name), location);
  }

  void datasource(String jndi, String location) {
    add(datasources, jndi, location);
  }

  void remoteEjb(String name, String location) {
    add(remoteEjbs, name, location);
  }

  void securityDomain(String name, String location) {
    add(securityDomains, name.replaceFirst("^java:/jaas/", ""), location);
  }

  void module(String name, String location) {
    add(modules, name, location);
  }

  void resourceAdapter(String name, String location) {
    add(resourceAdapters, name, location);
  }

  void computedLookup(String name, String location) {
    add(computedLookups, name, location);
  }

  void possibleLookup(String name, String location) {
    add(possibleLookups, name, location);
  }

  void nativeLibrary(String location, String architecture) {
    nativeLibraries.add(new NativeLibrary(location, architecture));
  }

  void warnOnce(String warning) {
    warnings.add(warning);
  }

  private static <K> void add(Map<K, Set<String>> target, K key, String location) {
    target.computeIfAbsent(key, k -> new TreeSet<>()).add(location);
  }

  EarReport build(String name, String file) {
    Set<String> declared = new HashSet<>();
    consumed.keySet().forEach(destination -> declared.add(destination.name()));
    produced.keySet().forEach(destination -> declared.add(destination.name()));
    possible.keySet().removeIf(destination -> declared.contains(destination.name()));
    possibleLookups.keySet().removeAll(declared);
    possibleLookups.keySet().removeAll(datasources.keySet());
    bundled.keySet().forEach(resource -> possibleLookups.remove(resource.name()));

    List<JmsDestination> producedList = new ArrayList<>(destinations(produced, Certainty.DECLARED));
    producedList.addAll(destinations(possible, Certainty.POSSIBLE));
    contextRoots.sort(Comparator.comparing(ContextRoot::path).thenComparing(ContextRoot::war));
    nativeLibraries.sort(Comparator.comparing(NativeLibrary::location));
    return new EarReport(
        name,
        file,
        bytecode,
        namespaceUse(applicationExamples),
        namespaceUse(libraryExamples),
        List.copyOf(contextRoots),
        destinations(consumed, Certainty.DECLARED),
        List.copyOf(producedList),
        bundled.entrySet().stream()
            .map(e ->
                new BundledResource(
                    e.getKey().kind(), e.getKey().name(), List.copyOf(e.getValue())))
            .toList(),
        references(datasources),
        references(remoteEjbs),
        references(securityDomains),
        references(modules),
        references(resourceAdapters),
        references(computedLookups),
        references(possibleLookups),
        List.copyOf(nativeLibraries),
        NativeLibraries.needsAmd64(nativeLibraries),
        List.copyOf(warnings));
  }

  private static NamespaceUse namespaceUse(String[] examples) {
    Namespace namespace;
    if (examples[0] == null) {
      namespace = examples[1] == null ? Namespace.NONE : Namespace.JAKARTA;
    } else {
      namespace = examples[1] == null ? Namespace.JAVAX : Namespace.MIXED;
    }
    return new NamespaceUse(namespace, examples[0], examples[1]);
  }

  private static List<JmsDestination> destinations(
      Map<Destination, Set<String>> source, Certainty certainty) {
    return source.entrySet().stream()
        .map(e ->
            new JmsDestination(
                e.getKey().name(),
                e.getKey().type(),
                certainty,
                e.getKey().adapter(),
                List.copyOf(e.getValue())))
        .toList();
  }

  private static List<Reference> references(Map<String, Set<String>> source) {
    return source.entrySet().stream()
        .map(e -> new Reference(e.getKey(), List.copyOf(e.getValue())))
        .toList();
  }
}
