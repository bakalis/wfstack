package com.bakalis.wfstack.inspect;

import com.bakalis.wfstack.inspect.EarInspector.Archive;
import com.bakalis.wfstack.inspect.EarInspector.Role;
import com.bakalis.wfstack.inspect.EarReport.DestinationType;
import com.bakalis.wfstack.inspect.EarReport.ResourceKind;
import com.bakalis.wfstack.util.XmlNode;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Manifest;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Findings of one archive. References and message-driven beans are held back until the whole
 * archive is read, because annotations, standard descriptors and JBoss descriptors complete each
 * other.
 */
final class ArchiveFindings {
  private static final int FROM_ANNOTATION = 0;
  private static final int FROM_STANDARD_XML = 1;
  private static final int FROM_JBOSS_XML = 2;

  /** Names that a server provides; the others belong to the application or to WildFly itself. */
  private static final Pattern SERVER_NAME =
      Pattern.compile("java:(?:/|jboss/)(?!jaas/|.*(?:Transaction|DefaultJMS|ee/)).*");

  private final Archive archive;
  private final ReportBuilder report;
  private final Map<String, Ref> refs = new LinkedHashMap<>();
  private final Map<String, Mdb> mdbs = new LinkedHashMap<>();
  private final Map<String, String> beanAdapters = new HashMap<>();
  private String jbossWebContextRoot;

  ArchiveFindings(Archive archive, ReportBuilder report) {
    this.archive = archive;
    this.report = report;
  }

  void classFacts(ClassFacts facts, String location) {
    report.namespaces(archive.isLibrary(), facts, location);
    for (String constant : facts.jndiConstants()) {
      if (!constant.startsWith("ejb:")) {
        jndiConstant(constant, location);
      } else if (!archive.isLibrary() || constant.contains("/")) {
        // A bare "ejb:" in a library is most likely the EJB client itself.
        report.remoteEjb(constant, location);
      }
    }
    for (var resource : facts.resources()) {
      Ref ref = ref(resource.name(), location);
      ref.type = resource.type();
      ref.lookup(resource.lookup(), FROM_ANNOTATION);
    }
    if (facts.messageDriven() != null) {
      mdb(facts.messageDriven().ejbName(), location)
          .properties
          .get(FROM_ANNOTATION)
          .putAll(facts.messageDriven().properties());
      if (facts.resourceAdapter() != null) {
        beanAdapters.putIfAbsent(facts.messageDriven().ejbName(), facts.resourceAdapter());
      }
    }
    facts
        .datasourceDefinitions()
        .forEach(name -> report.bundled(ResourceKind.DATASOURCE, name, location));
    facts.jmsDefinitions().forEach(name -> report.bundled(ResourceKind.JMS, name, location));
    facts.securityDomains().forEach(name -> report.securityDomain(name, location));
  }

  private void jndiConstant(String name, String location) {
    boolean root = name.equals("java:/") || name.equals("java:jboss/");
    if (!SERVER_NAME.matcher(name).matches() || root && archive.isLibrary()) {
      return;
    }
    if (name.startsWith("java:/jms/") || name.startsWith("java:jboss/exported/jms/")) {
      report.possibleDestination(name, location);
    } else if (!name.endsWith("/") && !name.contains("{}")) {
      report.possibleLookup(name, location);
    }
    if (name.endsWith("/") || name.contains("{}")) {
      report.computedLookup(name, location);
    }
  }

  /** Modules that the "Dependencies" of a manifest name, as WildFly reads them. */
  void manifest(Manifest manifest, String location) {
    String dependencies = manifest.getMainAttributes().getValue("Dependencies");
    if (dependencies != null) {
      for (String dependency : dependencies.split(",")) {
        List<String> words = List.of(dependency.strip().split("\\s+"));
        if (!words.getFirst().isEmpty() && !words.contains("optional")) {
          report.module(words.getFirst().replaceFirst(":main$", ""), location);
        }
      }
    }
  }

  private void deploymentStructure(XmlNode root, String location) {
    Set<String> definedHere =
        root.children("module").map(m -> m.attributes().get("name")).collect(Collectors.toSet());
    root.all("dependencies").stream()
        .flatMap(dependencies -> dependencies.children("module"))
        .map(XmlNode::attributes)
        .filter(module -> module.get("name") != null)
        .filter(module -> !definedHere.contains(module.get("name")))
        .filter(module -> !"true".equals(module.get("optional")))
        .forEach(module -> {
          String slot = module.getOrDefault("slot", "main");
          report.module(module.get("name") + (slot.equals("main") ? "" : ":" + slot), location);
        });
  }

  void descriptor(String fileName, XmlNode root, String location) {
    if (fileName.endsWith("-ds.xml")) {
      bundledDatasources(root, location);
      return;
    }
    if (fileName.endsWith("-jms.xml")) {
      bundledDestinations(root, location);
      return;
    }
    switch (fileName) {
      case "application.xml" -> {
        if (archive.role() == Role.EAR) {
          report.applicationXml(root);
        }
        standardDescriptor(root, location);
      }
      case "web.xml", "ejb-jar.xml" -> standardDescriptor(root, location);
      case "jboss-web.xml" -> {
        jbossWebContextRoot = root.childText("context-root");
        jbossDescriptor(root, location);
      }
      case "jboss-webservices.xml" -> {
        // The web services of an EJB JAR get a path of their own; in a WAR they use the WAR's.
        String contextRoot = root.childText("context-root");
        if (archive.role() == Role.MODULE && contextRoot != null) {
          report.contextRoot(contextRoot, archive.path());
        }
      }
      case "jboss-app.xml", "jboss-ejb3.xml" -> jbossDescriptor(root, location);
      case "persistence.xml" -> {
        for (String element : List.of("jta-data-source", "non-jta-data-source")) {
          root.all(element).stream()
              .map(XmlNode::text)
              .filter(name -> !name.isEmpty())
              .forEach(name -> report.datasource(name, location));
        }
      }
      case "jboss-deployment-structure.xml" -> deploymentStructure(root, location);
      case "jboss-ejb-client.xml" -> report.remoteEjb(fileName, location);
      default -> {}
    }
  }

  private void standardDescriptor(XmlNode root, String location) {
    references(root, location, FROM_STANDARD_XML);
    messageDrivenBeans(root, location, FROM_STANDARD_XML);
    for (XmlNode definition : root.all("data-source")) {
      if (definition.childText("name") != null) {
        report.bundled(ResourceKind.DATASOURCE, definition.childText("name"), location);
      }
    }
    for (XmlNode definition : root.all("jms-destination")) {
      if (definition.childText("name") != null) {
        report.bundled(ResourceKind.JMS, definition.childText("name"), location);
      }
    }
  }

  private void jbossDescriptor(XmlNode root, String location) {
    references(root, location, FROM_JBOSS_XML);
    messageDrivenBeans(root, location, FROM_JBOSS_XML);
    for (XmlNode binding : root.all("mdb")) {
      String adapter = binding.childText("resource-adapter-name");
      if (adapter != null) {
        // The descriptor wins over the annotation.
        beanAdapters.put(binding.childText("ejb-name"), adapter);
        report.resourceAdapter(adapter, location);
      }
    }
    for (XmlNode domain : root.all("security-domain")) {
      if (!domain.text().isEmpty()) {
        report.securityDomain(domain.text(), location);
      }
    }
  }

  private void references(XmlNode root, String location, int source) {
    reference(root, "resource-ref", "res-ref-name", "res-type", location, source);
    reference(
        root,
        "resource-env-ref",
        "resource-env-ref-name",
        "resource-env-ref-type",
        location,
        source);
    reference(
        root,
        "message-destination-ref",
        "message-destination-ref-name",
        "message-destination-type",
        location,
        source);
  }

  private void reference(
      XmlNode root, String element, String nameTag, String typeTag, String location, int source) {
    for (XmlNode node : root.all(element)) {
      String name = node.childText(nameTag);
      if (name == null) {
        continue;
      }
      Ref ref = ref(name, location);
      if (node.childText(typeTag) != null) {
        ref.type = node.childText(typeTag);
      }
      if (node.childText("message-destination-usage") != null) {
        ref.usage = node.childText("message-destination-usage");
      }
      ref.lookup(node.childText("jndi-name", "lookup-name", "mapped-name"), source);
    }
  }

  private void messageDrivenBeans(XmlNode root, String location, int source) {
    for (XmlNode bean : root.all("message-driven")) {
      String name = bean.childText("ejb-name");
      if (name == null) {
        continue;
      }
      var properties = mdb(name, location).properties.get(source);
      if (bean.childText("mapped-name") != null) {
        properties.put("mappedName", bean.childText("mapped-name"));
      }
      if (bean.childText("message-destination-type") != null) {
        properties.put("destinationType", bean.childText("message-destination-type"));
      }
      for (XmlNode property : bean.all("activation-config-property")) {
        String key = property.childText("activation-config-property-name");
        String value = property.childText("activation-config-property-value");
        if (key != null && value != null) {
          properties.put(key, value);
        }
      }
    }
  }

  private void bundledDatasources(XmlNode root, String location) {
    for (String element : List.of("datasource", "xa-datasource")) {
      for (XmlNode datasource : root.all(element)) {
        String name = datasource.attributes().get("jndi-name");
        report.bundled(ResourceKind.DATASOURCE, name == null ? "(unnamed)" : name, location);
      }
    }
  }

  private void bundledDestinations(XmlNode root, String location) {
    for (String element : List.of("jms-queue", "jms-topic")) {
      for (XmlNode destination : root.all(element)) {
        var entries = destination.children("entry").map(e -> e.attributes().get("name")).toList();
        String fallback = destination.attributes().getOrDefault("name", "(unnamed)");
        for (String entry : entries.isEmpty() ? List.of(fallback) : entries) {
          report.bundled(ResourceKind.JMS, entry == null ? fallback : entry, location);
        }
      }
    }
  }

  /** Called once every file of the archive has been read. */
  void finish() {
    if (archive.role() == Role.WAR) {
      report.war(archive.fileName(), jbossWebContextRoot);
    }
    refs.forEach(this::finishRef);
    mdbs.forEach(this::finishMdb);
  }

  private void finishRef(String name, Ref ref) {
    boolean datasource =
        "javax.sql.DataSource".equals(ref.type) || "javax.sql.XADataSource".equals(ref.type);
    if (!datasource && destinationType(ref.type) == null) {
      return;
    }
    if (ref.lookup == null) {
      if (!archive.isLibrary()) {
        report.warnOnce(
            ref.location + ": reference '" + name + "' (" + ref.type + ") names no JNDI target");
      }
      return;
    }
    if (datasource) {
      report.datasource(ref.lookup, ref.location);
      return;
    }
    DestinationType type = destinationType(ref.type);
    if (ref.usage.startsWith("Consumes")) {
      report.consumed(ref.lookup, type, null, ref.location);
    }
    if (ref.usage.endsWith("Produces")) {
      report.produced(ref.lookup, type, ref.location);
    }
  }

  private void finishMdb(String name, Mdb mdb) {
    Map<String, String> merged = new HashMap<>();
    mdb.properties.forEach(merged::putAll);
    String adapter = beanAdapters.getOrDefault(name, beanAdapters.get("*"));
    if (adapter != null) {
      report.resourceAdapter(adapter, mdb.location);
    }
    String destination = merged.get("destinationLookup");
    if (destination == null) {
      destination = merged.getOrDefault("destination", merged.get("mappedName"));
    }
    if (destination == null) {
      report.warnOnce(mdb.location + ": message-driven bean '" + name + "' names no destination");
      return;
    }
    DestinationType type = destinationType(merged.get("destinationType"));
    report.consumed(
        destination, type == null ? DestinationType.UNKNOWN : type, adapter, mdb.location);
  }

  /** Null when the type is not a JMS destination. */
  private static DestinationType destinationType(String type) {
    return switch (type) {
      case "javax.jms.Queue", "jakarta.jms.Queue" -> DestinationType.QUEUE;
      case "javax.jms.Topic", "jakarta.jms.Topic" -> DestinationType.TOPIC;
      case "javax.jms.Destination", "jakarta.jms.Destination" -> DestinationType.UNKNOWN;
      case null, default -> null;
    };
  }

  private Ref ref(String name, String location) {
    return refs.computeIfAbsent(name.replaceFirst("^java:comp/env/", ""), key -> new Ref(location));
  }

  private Mdb mdb(String name, String location) {
    return mdbs.computeIfAbsent(name, key -> new Mdb(location));
  }

  private static final class Ref {
    final String location;
    String type;
    String lookup;
    String usage = "Produces";
    private int lookupSource;

    Ref(String location) {
      this.location = location;
    }

    /** A JBoss descriptor wins over a standard one, which wins over the annotation. */
    void lookup(String value, int source) {
      if (value != null && (lookup == null || source >= lookupSource)) {
        lookup = value;
        lookupSource = source;
      }
    }
  }

  private static final class Mdb {
    final String location;
    final List<Map<String, String>> properties =
        List.of(new HashMap<>(), new HashMap<>(), new HashMap<>());

    Mdb(String location) {
      this.location = location;
    }
  }
}
