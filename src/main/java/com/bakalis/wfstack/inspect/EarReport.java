package com.bakalis.wfstack.inspect;

import java.util.List;

/**
 * Everything the inspector found in one EAR. Locations are paths into the archive, with "!/"
 * between nesting levels, for example {@code orders.war!/WEB-INF/web.xml}.
 *
 * <p>Resource adapters are those that message-driven beans name. Computed lookups are JNDI names
 * that are put together at runtime, with {} for the unknown parts; possible ones are other names
 * that are only seen as string constants.
 */
public record EarReport(
    String name,
    String file,
    Bytecode highestBytecode,
    NamespaceUse applicationNamespace,
    NamespaceUse libraryNamespace,
    List<ContextRoot> contextRoots,
    List<JmsDestination> jmsConsumed,
    List<JmsDestination> jmsProduced,
    List<BundledResource> bundledResources,
    List<Reference> datasourceLookups,
    List<Reference> remoteEjbLookups,
    List<Reference> securityDomains,
    List<Reference> moduleDependencies,
    List<Reference> resourceAdapters,
    List<Reference> computedLookups,
    List<Reference> possibleLookups,
    List<NativeLibrary> nativeLibraries,
    boolean needsAmd64Emulation,
    List<String> warnings) {

  /** Highest class-file version, null in the report when the EAR has no classes. */
  public record Bytecode(int classFileMajor, int javaVersion, String location) {}

  public enum Namespace {
    NONE,
    JAVAX,
    JAKARTA,
    MIXED
  }

  /** Which EE namespace is used, with one example class for each; an example is null if unused. */
  public record NamespaceUse(Namespace namespace, String javaxExample, String jakartaExample) {}

  public record ContextRoot(String path, String war) {}

  public enum DestinationType {
    QUEUE,
    TOPIC,
    UNKNOWN
  }

  public enum Certainty {
    /** Named in an annotation or a descriptor. */
    DECLARED,
    /** Only seen as a string constant. */
    POSSIBLE
  }

  /** The resource adapter is null unless a message-driven bean names one. */
  public record JmsDestination(
      String name,
      DestinationType type,
      Certainty certainty,
      String resourceAdapter,
      List<String> locations) {
    public JmsDestination(
        String name, DestinationType type, Certainty certainty, List<String> locations) {
      this(name, type, certainty, null, locations);
    }
  }

  public enum ResourceKind {
    DATASOURCE,
    JMS
  }

  /** A datasource or destination that the EAR brings along itself. */
  public record BundledResource(ResourceKind kind, String name, List<String> locations) {}

  public record Reference(String name, List<String> locations) {}

  /** Architecture is null for formats other than ELF (.dll, .dylib, .jnilib). */
  public record NativeLibrary(String location, String architecture) {}
}
