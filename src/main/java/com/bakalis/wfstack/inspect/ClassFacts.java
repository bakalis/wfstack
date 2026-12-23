package com.bakalis.wfstack.inspect;

import java.util.List;
import java.util.Map;

/** What one class file says about its needs. The resource adapter may be null. */
record ClassFacts(
    String className,
    boolean usesJavax,
    boolean usesJakarta,
    List<String> jndiConstants,
    List<ResourceRef> resources,
    MessageDriven messageDriven,
    List<String> datasourceDefinitions,
    List<String> jmsDefinitions,
    List<String> securityDomains,
    String resourceAdapter) {

  /** A {@code @Resource} injection. The lookup is null when only the reference is named. */
  record ResourceRef(String name, String type, String lookup) {}

  /** Null in the facts when the class is not an annotated message-driven bean. */
  record MessageDriven(String ejbName, Map<String, String> properties) {}
}
