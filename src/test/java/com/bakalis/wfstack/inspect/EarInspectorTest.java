package com.bakalis.wfstack.inspect;

import static com.bakalis.wfstack.inspect.TestEars.annotation;
import static com.bakalis.wfstack.inspect.TestEars.archive;
import static com.bakalis.wfstack.inspect.TestEars.elf;
import static com.bakalis.wfstack.inspect.TestEars.field;
import static com.bakalis.wfstack.inspect.TestEars.javaClass;
import static com.bakalis.wfstack.inspect.TestEars.messageDriven;
import static com.bakalis.wfstack.inspect.TestEars.resourceField;
import static com.bakalis.wfstack.inspect.TestEars.stringConstant;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.bakalis.wfstack.inspect.EarReport.BundledResource;
import com.bakalis.wfstack.inspect.EarReport.Certainty;
import com.bakalis.wfstack.inspect.EarReport.ContextRoot;
import com.bakalis.wfstack.inspect.EarReport.DestinationType;
import com.bakalis.wfstack.inspect.EarReport.JmsDestination;
import com.bakalis.wfstack.inspect.EarReport.Namespace;
import com.bakalis.wfstack.inspect.EarReport.Reference;
import com.bakalis.wfstack.inspect.EarReport.ResourceKind;
import com.bakalis.wfstack.util.WfstackException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class EarInspectorTest {
  @TempDir Path folder;

  private EarReport inspect(TestEars.Archive ear) {
    return new EarInspector().inspect(ear.writeTo(folder.resolve("test.ear")));
  }

  private EarReport inspectEjbClass(byte[] bytes) {
    return inspect(archive().nested("ejb.jar", archive().file("a/A.class", bytes)));
  }

  // --- bytecode ---

  @Test
  void reportsHighestBytecodeAndWhereItIs() {
    var war =
        archive()
            .file("WEB-INF/classes/a/Old.class", javaClass(8, "a/Old"))
            .nested("WEB-INF/lib/new.jar", archive().file("b/New.class", javaClass(17, "b/New")));

    var bytecode = inspect(archive().nested("app.war", war)).highestBytecode();

    assertThat(bytecode.javaVersion()).isEqualTo(17);
    assertThat(bytecode.classFileMajor()).isEqualTo(61);
    assertThat(bytecode.location()).isEqualTo("app.war!/WEB-INF/lib/new.jar!/b/New.class");
  }

  @Test
  void ignoresMultiReleaseVariantsAndModuleInfo() {
    var jar =
        archive()
            .file("a/A.class", javaClass(8, "a/A"))
            .file("META-INF/versions/21/a/A.class", javaClass(21, "a/A"))
            .file("module-info.class", javaClass(11, "module-info"));

    var bytecode = inspect(archive().nested("lib/a.jar", jar)).highestBytecode();

    assertThat(bytecode.javaVersion()).isEqualTo(8);
  }

  // --- namespace ---

  @ParameterizedTest
  @ValueSource(
      strings = {
        "ejb/Stateless",
        "persistence/Entity",
        "servlet/Filter",
        "jms/Queue",
        "inject/Inject"
      })
  void detectsNamespaces(String type) {
    assertThat(inspectEjbClass(javaClass(8, "a/A", field("javax/" + type))))
        .returns(Namespace.JAVAX, r -> r.applicationNamespace().namespace());
    assertThat(inspectEjbClass(javaClass(17, "a/A", field("jakarta/" + type))))
        .returns(Namespace.JAKARTA, r -> r.applicationNamespace().namespace());
  }

  @Test
  void keepsLibraryNamespaceApart() {
    var ear =
        archive()
            .nested(
                "ejb.jar",
                archive().file("a/A.class", javaClass(17, "a/A", field("jakarta/ejb/X"))))
            .nested(
                "lib/both.jar",
                archive()
                    .file("b/B.class", javaClass(8, "b/B", field("javax/servlet/Filter")))
                    .file("b/C.class", javaClass(8, "b/C", field("jakarta/servlet/Filter"))));

    var report = inspect(ear);

    assertThat(report.applicationNamespace().namespace()).isEqualTo(Namespace.JAKARTA);
    assertThat(report.libraryNamespace().namespace()).isEqualTo(Namespace.MIXED);
    assertThat(report.libraryNamespace().javaxExample()).isEqualTo("lib/both.jar!/b/B.class");
  }

  @Test
  void doesNotMistakeJdkPackagesRelocatedCopiesOrStringsForEe() {
    var ear =
        archive()
            .nested(
                "ejb.jar",
                archive()
                    .file("a/A.class", javaClass(8, "a/A", field("javax/sql/DataSource")))
                    .file("a/B.class", javaClass(8, "a/B", field("shaded/javax/servlet/Filter")))
                    .file(
                        "a/C.class", javaClass(8, "a/C", stringConstant("javax/servlet/Filter"))));

    assertThat(inspect(ear).applicationNamespace().namespace()).isEqualTo(Namespace.NONE);
  }

  // --- context roots ---

  @Test
  void findsContextRootsByPrecedence() {
    String jbossWeb = "<jboss-web><context-root>from-jboss</context-root></jboss-web>";
    var ear =
        archive()
            // Deliberately before application.xml: entry order must not matter.
            .nested("one.war", archive().file("WEB-INF/jboss-web.xml", jbossWeb))
            .nested("two.war", archive().file("WEB-INF/jboss-web.xml", jbossWeb))
            .nested("three.war", archive().file("index.html", ""))
            .file(
                "META-INF/application.xml",
                """
                <application xmlns="http://java.sun.com/xml/ns/javaee"><module><web>
                  <web-uri>one.war</web-uri><context-root>/api</context-root>
                </web></module></application>\
                """);

    assertThat(inspect(ear).contextRoots())
        .containsExactly(
            new ContextRoot("/api", "one.war"),
            new ContextRoot("/from-jboss", "two.war"),
            new ContextRoot("/three", "three.war"));
  }

  @Test
  void findsContextRootsOfWebServicesInEjbJars() {
    String descriptor =
        """
        <webservices xmlns="http://www.jboss.com/xml/ns/javaee"><context-root>%s</context-root>
        </webservices>\
        """;
    String inJar = "META-INF/jboss-webservices.xml";
    var ear =
        archive()
            .nested("users.jar", archive().file(inJar, descriptor.formatted("/users/")))
            .nested("plain.jar", archive().file(inJar, "<webservices/>"))
            // WildFly uses neither of these.
            .nested("lib/x.jar", archive().file(inJar, descriptor.formatted("/library")))
            .nested(
                "shop.war",
                archive().file("WEB-INF/jboss-webservices.xml", descriptor.formatted("/other")));

    assertThat(inspect(ear).contextRoots())
        .containsExactlyInAnyOrder(
            new ContextRoot("/users", "users.jar"), new ContextRoot("/shop", "shop.war"));
  }

  @Test
  void inspectsModulesThatArePackedAsFolders() {
    var ear =
        archive()
            .file(
                "shop.war/WEB-INF/jboss-web.xml", "<j><context-root>/shop-root</context-root></j>")
            .file("shop.war/WEB-INF/classes/a/A.class", javaClass(8, "a/A", field("javax/ejb/X")))
            .file(
                "shop.war/WEB-INF/lib/b.jar",
                archive().file("b/B.class", javaClass(11, "b/B", field("jakarta/ejb/X"))).bytes());

    var report = inspect(ear);

    assertThat(report.contextRoots()).containsExactly(new ContextRoot("/shop-root", "shop.war"));
    assertThat(report.applicationNamespace().namespace()).isEqualTo(Namespace.JAVAX);
    assertThat(report.libraryNamespace().namespace()).isEqualTo(Namespace.JAKARTA);
    assertThat(report.highestBytecode().location())
        .isEqualTo("shop.war!/WEB-INF/lib/b.jar!/b/B.class");
    assertThat(report.warnings()).isEmpty();
  }

  // --- JMS ---

  @ParameterizedTest
  @ValueSource(strings = {"javax", "jakarta"})
  void findsDestinationsOfAnnotatedMessageDrivenBeans(String ee) {
    var bean =
        messageDriven(
            ee,
            "destinationLookup",
            "java:/jms/queue/OrdersQueue",
            "destinationType",
            ee + ".jms.Queue");

    assertThat(inspectEjbClass(javaClass(8, "a/Mdb", bean)).jmsConsumed())
        .containsExactly(
            new JmsDestination(
                "java:/jms/queue/OrdersQueue",
                DestinationType.QUEUE,
                Certainty.DECLARED,
                List.of("ejb.jar!/a/A.class")));
  }

  @Test
  void jbossDescriptorOverridesStandardDescriptorForMessageDrivenBeans() {
    String bean =
        """
        <ejb-jar><enterprise-beans><message-driven><ejb-name>Mdb</ejb-name><activation-config>
          <activation-config-property>
            <activation-config-property-name>destination</activation-config-property-name>
            <activation-config-property-value>%s</activation-config-property-value>
          </activation-config-property>
        </activation-config></message-driven></enterprise-beans></ejb-jar>\
        """;
    var jar =
        archive()
            .file("META-INF/jboss-ejb3.xml", bean.formatted("topic/Real"))
            .file("META-INF/ejb-jar.xml", bean.formatted("topic/Default"))
            .file(
                "a/Mdb.class",
                javaClass(
                    8, "a/Mdb", messageDriven("javax", "destinationType", "javax.jms.Topic")));

    assertThat(inspect(archive().nested("ejb.jar", jar)).jmsConsumed())
        .extracting(JmsDestination::name, JmsDestination::type)
        .containsExactly(tuple("topic/Real", DestinationType.TOPIC));
  }

  @Test
  void findsProducedDestinationsInResourceAnnotations() {
    var ear =
        archive()
            .nested(
                "ejb.jar",
                archive()
                    .file(
                        "a/A.class",
                        javaClass(
                            8,
                            "a/A",
                            resourceField(
                                "javax", "javax/jms/Topic", "lookup", "java:/jms/topic/Events")))
                    .file(
                        "a/B.class",
                        javaClass(
                            8,
                            "a/B",
                            resourceField(
                                "jakarta", "jakarta/jms/Queue", "mappedName", "java:/q/Jobs"))));

    assertThat(inspect(ear).jmsProduced())
        .extracting(JmsDestination::name, JmsDestination::type, JmsDestination::certainty)
        .containsExactly(
            tuple("java:/jms/topic/Events", DestinationType.TOPIC, Certainty.DECLARED),
            tuple("java:/q/Jobs", DestinationType.QUEUE, Certainty.DECLARED));
  }

  @Test
  void joinsStandardReferencesWithTheirJbossTargets() {
    var war =
        archive()
            .file(
                "WEB-INF/web.xml",
                """
                <web-app>
                  <resource-env-ref>
                    <resource-env-ref-name>jms/Out</resource-env-ref-name>
                    <resource-env-ref-type>javax.jms.Queue</resource-env-ref-type>
                  </resource-env-ref>
                  <message-destination-ref>
                    <message-destination-ref-name>jms/In</message-destination-ref-name>
                    <message-destination-type>javax.jms.Topic</message-destination-type>
                    <message-destination-usage>Consumes</message-destination-usage>
                    <lookup-name>java:/jms/topic/In</lookup-name>
                  </message-destination-ref>
                  <resource-ref>
                    <res-ref-name>jdbc/Main</res-ref-name>
                    <res-type>javax.sql.DataSource</res-type>
                  </resource-ref>
                </web-app>\
                """)
            .file(
                "WEB-INF/jboss-web.xml",
                """
                <jboss-web>
                  <resource-env-ref>
                    <resource-env-ref-name>jms/Out</resource-env-ref-name>
                    <jndi-name>java:/jms/queue/Out</jndi-name>
                  </resource-env-ref>
                  <resource-ref>
                    <res-ref-name>jdbc/Main</res-ref-name>
                    <jndi-name>java:/jdbc/Main</jndi-name>
                  </resource-ref>
                </jboss-web>\
                """);

    var report = inspect(archive().nested("app.war", war));

    assertThat(report.jmsProduced())
        .extracting(JmsDestination::name)
        .containsExactly("java:/jms/queue/Out");
    assertThat(report.jmsConsumed())
        .extracting(JmsDestination::name)
        .containsExactly("java:/jms/topic/In");
    assertThat(report.datasourceLookups())
        .extracting(Reference::name)
        .containsExactly("java:/jdbc/Main");
    assertThat(report.warnings()).isEmpty();
  }

  @Test
  void reportsJmsStringConstantsAsPossibleUnlessAlreadyDeclared() {
    var jar =
        archive()
            .file("a/A.class", javaClass(8, "a/A", stringConstant("java:/jms/queue/Seen")))
            .file("a/B.class", javaClass(8, "a/B", stringConstant("java:/jms/queue/Known")))
            .file(
                "a/C.class",
                javaClass(
                    8,
                    "a/C",
                    messageDriven("javax", "destinationLookup", "java:/jms/queue/Known")));

    assertThat(inspect(archive().nested("ejb.jar", jar)).jmsProduced())
        .extracting(JmsDestination::name, JmsDestination::certainty)
        .containsExactly(tuple("java:/jms/queue/Seen", Certainty.POSSIBLE));
  }

  // --- datasources and bundled resources ---

  @Test
  void findsDatasourceLookups() {
    var jar =
        archive()
            .file(
                "a/A.class",
                javaClass(
                    8,
                    "a/A",
                    resourceField("javax", "javax/sql/DataSource", "lookup", "java:/jdbc/A")))
            .file(
                "META-INF/persistence.xml",
                """
                <persistence><persistence-unit name="p">
                  <jta-data-source>java:/jdbc/B</jta-data-source>
                  <non-jta-data-source>java:/jdbc/C</non-jta-data-source>
                </persistence-unit></persistence>\
                """);

    assertThat(inspect(archive().nested("ejb.jar", jar)).datasourceLookups())
        .extracting(Reference::name)
        .containsExactly("java:/jdbc/A", "java:/jdbc/B", "java:/jdbc/C");
  }

  @Test
  void warnsAboutReferencesWithoutTarget() {
    var bytes = javaClass(8, "a/A", resourceField("javax", "javax/sql/DataSource"));

    assertThat(inspectEjbClass(bytes).warnings())
        .singleElement()
        .asString()
        .contains("a.A/resource")
        .contains("names no JNDI target");
  }

  @Test
  void findsBundledDefinitions() {
    var ear =
        archive()
            .file(
                "META-INF/app-ds.xml",
                "<datasources><datasource jndi-name='java:/ds/File'/></datasources>")
            .file(
                "META-INF/app-jms.xml",
                """
                <messaging-deployment><server><jms-destinations><jms-queue name="Q">
                  <entry name="java:/jms/queue/Q"/>
                </jms-queue></jms-destinations></server></messaging-deployment>\
                """)
            .file(
                "META-INF/application.xml",
                """
                <application><data-source><name>java:app/ds/Xml</name></data-source>
                </application>\
                """)
            .nested(
                "ejb.jar",
                archive()
                    .file(
                        "a/A.class",
                        javaClass(
                            8,
                            "a/A",
                            annotation(
                                "javax/annotation/sql/DataSourceDefinition",
                                "name",
                                "java:app/ds/Annotated"))));

    assertThat(inspect(ear).bundledResources())
        .extracting(BundledResource::kind, BundledResource::name)
        .containsExactly(
            tuple(ResourceKind.DATASOURCE, "java:/ds/File"),
            tuple(ResourceKind.DATASOURCE, "java:app/ds/Annotated"),
            tuple(ResourceKind.DATASOURCE, "java:app/ds/Xml"),
            tuple(ResourceKind.JMS, "java:/jms/queue/Q"));
  }

  // --- remote EJB, security, modules ---

  @Test
  void findsRemoteEjbLookups() {
    var ear =
        archive()
            .file("META-INF/jboss-ejb-client.xml", "<jboss-ejb-client/>")
            .nested(
                "ejb.jar",
                archive()
                    .file(
                        "a/A.class",
                        javaClass(11, "a/A", stringConstant("ejb:billing/ejb/\u0001!b.Remote"))))
            .nested(
                "lib/client.jar",
                archive().file("c/C.class", javaClass(8, "c/C", stringConstant("ejb:"))));

    assertThat(inspect(ear).remoteEjbLookups())
        .extracting(Reference::name)
        .containsExactly("ejb:billing/ejb/{}!b.Remote", "jboss-ejb-client.xml");
  }

  @Test
  void findsSecurityDomains() {
    var ear =
        archive()
            .nested(
                "app.war",
                archive()
                    .file(
                        "WEB-INF/jboss-web.xml",
                        "<jboss-web><security-domain>java:/jaas/web</security-domain></jboss-web>"))
            .nested(
                "ejb.jar",
                archive()
                    .file(
                        "META-INF/jboss-ejb3.xml",
                        """
                        <jboss xmlns:s="urn:security:1.1"><assembly-descriptor><s:security>
                          <s:security-domain>descriptor</s:security-domain>
                        </s:security></assembly-descriptor></jboss>\
                        """)
                    .file(
                        "a/A.class",
                        javaClass(
                            8,
                            "a/A",
                            annotation(
                                "org/jboss/ejb3/annotation/SecurityDomain",
                                "value",
                                "annotated"))));

    assertThat(inspect(ear).securityDomains())
        .extracting(Reference::name)
        .containsExactly("annotated", "descriptor", "web");
  }

  @Test
  void findsModuleDependenciesButNotExclusions() {
    var ear =
        archive()
            .file(
                "META-INF/jboss-deployment-structure.xml",
                """
                <jboss-deployment-structure><deployment>
                  <dependencies><module name="org.wanted"/></dependencies>
                  <exclusions><module name="org.excluded"/></exclusions>
                </deployment></jboss-deployment-structure>\
                """);

    assertThat(inspect(ear).moduleDependencies())
        .extracting(Reference::name)
        .containsExactly("org.wanted");
  }

  // --- native libraries ---

  @Test
  void needsEmulationWhenALibraryExistsOnlyForAmd64() {
    var ear =
        archive()
            .nested(
                "lib/netty.jar",
                archive().file("META-INF/native/libepoll_x86_64.so", elf(62, true)));

    var report = inspect(ear);

    assertThat(report.needsAmd64Emulation()).isTrue();
    assertThat(report.nativeLibraries())
        .extracting(EarReport.NativeLibrary::architecture)
        .containsExactly("x86-64");
  }

  @Test
  void needsNoEmulationWhenAnArm64BuildIsBundledToo() {
    var ear =
        archive()
            .nested("lib/a.jar", archive().file("native/libepoll_x86_64.so", elf(62, true)))
            .nested("lib/b.jar", archive().file("native/libepoll_aarch_64.so", elf(183, true)))
            .nested(
                "lib/c.jar",
                archive()
                    .file("linux-x86-64/libjni.so", elf(62, true))
                    .file("linux-aarch64/libjni.so", elf(183, true))
                    .file("win/jni.dll", "MZ"));

    assertThat(inspect(ear).needsAmd64Emulation()).isFalse();
  }

  @Test
  void readsBigEndianElf() {
    assertThat(ElfReader.architecture(elf(22, false))).isEqualTo("s390x");
  }

  // --- untrusted input ---

  @Test
  void neverResolvesExternalEntities() throws Exception {
    Path secret = Files.writeString(folder.resolve("secret.txt"), "top-secret");
    var ear =
        archive()
            .file(
                "META-INF/persistence.xml",
                """
                <!DOCTYPE p [<!ENTITY x SYSTEM "%s">]>
                <p><jta-data-source>java:/&x;</jta-data-source></p>\
                """
                    .formatted(secret.toUri()));

    assertThat(inspect(ear).toString()).doesNotContain("top-secret");
  }

  @Test
  void acceptsDescriptorsWithADoctype() {
    var ear =
        archive()
            .nested(
                "app.war",
                archive()
                    .file(
                        "WEB-INF/jboss-web.xml",
                        """
                        <!DOCTYPE jboss-web PUBLIC "-//JBoss//DTD Web Application 5.0//EN"
                          "http://unreachable.invalid/jboss-web.dtd">
                        <jboss-web><context-root>/old</context-root></jboss-web>\
                        """));

    assertThat(inspect(ear).contextRoots()).containsExactly(new ContextRoot("/old", "app.war"));
  }

  @Test
  void warnsAndGoesOnWhenPartsAreBroken() {
    byte[] truncated = java.util.Arrays.copyOf(javaClass(8, "a/A", field("javax/ejb/X")), 40);
    var ear =
        archive()
            .file("META-INF/application.xml", "<application>")
            .file("lib/broken.jar", "not a zip")
            .nested(
                "ejb.jar",
                archive()
                    .file("a/A.class", truncated)
                    .file("a/B.class", "not a class")
                    .file("a/C.class", javaClass(11, "a/C")));

    var report = inspect(ear);

    assertThat(report.warnings())
        .hasSize(4)
        .anyMatch(w -> w.startsWith("META-INF/application.xml is not valid XML"))
        .anyMatch(w -> w.startsWith("lib/broken.jar could not be read"))
        .anyMatch(w -> w.startsWith("ejb.jar!/a/A.class could not be analysed"))
        .contains("ejb.jar!/a/B.class is not a valid class file");
    assertThat(report.highestBytecode().javaVersion()).isEqualTo(11);
  }

  @Test
  void failsWhenTheEarItselfIsUnreadable() throws Exception {
    Path file = Files.writeString(folder.resolve("bad.ear"), "not a zip");

    assertThatThrownBy(() -> new EarInspector().inspect(file))
        .isInstanceOf(WfstackException.class)
        .hasMessageContaining("bad.ear");
  }

  // --- WAR files, resource adapters, names built at runtime ---

  @Test
  void readsAWarThatIsDeployedByItself() {
    var war =
        archive()
            .file("WEB-INF/classes/a/A.class", javaClass(8, "a/A", field("javax/servlet/Filter")))
            .nested("WEB-INF/lib/x.jar", archive().file("b/B.class", javaClass(11, "b/B")))
            .file(
                "META-INF/MANIFEST.MF",
                "Manifest-Version: 1.0\nDependencies: a.b export, c.d:2, e.f optional\n")
            .writeTo(folder.resolve("shop-1.0.war"));

    var report = new EarInspector().inspect("shop", war, "shop.war");

    assertThat(report.file()).isEqualTo("shop.war");
    assertThat(report.contextRoots())
        .containsExactly(new EarReport.ContextRoot("/shop", "shop.war"));
    assertThat(report.applicationNamespace().namespace()).isEqualTo(EarReport.Namespace.JAVAX);
    assertThat(report.highestBytecode().location()).isEqualTo("WEB-INF/lib/x.jar!/b/B.class");
    assertThat(report.moduleDependencies())
        .extracting(EarReport.Reference::name)
        .containsExactly("a.b", "c.d:2");
    assertThat(new EarInspector().inspect("shop", war, "ROOT.war").contextRoots().getFirst().path())
        .isEqualTo("/");
  }

  @Test
  void leavesOutModulesThatAreOptionalOrDefinedInTheEar() {
    var ear =
        archive()
            .file(
                "META-INF/jboss-deployment-structure.xml",
                """
                <jboss-deployment-structure><deployment><dependencies>
                  <module name="a.b" slot="3"/><module name="c.d" slot="main"/>
                  <module name="e.f" optional="true"/><module name="deployment.own"/>
                </dependencies></deployment><module name="deployment.own"/></jboss-deployment-structure>
                """)
            .writeTo(folder.resolve("x.ear"));
    assertThat(new EarInspector().inspect(ear).moduleDependencies())
        .extracting(EarReport.Reference::name)
        .containsExactly("a.b:3", "c.d");
  }

  @Test
  void findsTheResourceAdapterOfABean() {
    var annotated =
        messageDriven("javax", "destination", "A.IN")
            .andThen(annotation("org/jboss/ejb3/annotation/ResourceAdapter", "value", "mq.rar"));
    var jar =
        archive()
            .file("a/A.class", javaClass(8, "a/A", annotated))
            .file("a/B.class", javaClass(8, "a/B", messageDriven("javax", "destination", "B.IN")))
            .file(
                "META-INF/jboss-ejb3.xml",
                """
                <ejb-jar><assembly-descriptor><mdb><ejb-name>B</ejb-name>
                <resource-adapter-name>other.rar</resource-adapter-name></mdb></assembly-descriptor></ejb-jar>
                """);
    var ear = archive().nested("beans.jar", jar).writeTo(folder.resolve("x.ear"));

    var report = new EarInspector().inspect(ear);

    assertThat(report.jmsConsumed())
        .extracting(EarReport.JmsDestination::name, EarReport.JmsDestination::resourceAdapter)
        .containsExactly(tuple("A.IN", "mq.rar"), tuple("B.IN", "other.rar"));
    assertThat(report.resourceAdapters())
        .extracting(EarReport.Reference::name)
        .containsExactly("mq.rar", "other.rar");
  }

  @Test
  void tellsNamesThatAreBuiltAtRuntime() {
    var library =
        archive()
            .file("a/A.class", javaClass(8, "a/A", stringConstant("java:/jdbc/")))
            .file(
                "a/B.class",
                javaClass(11, "a/B", stringConstant("java:jboss/datasources/\u0001DS")))
            .file("a/C.class", javaClass(8, "a/C", stringConstant("java:/mail/Default")))
            .file("a/D.class", javaClass(8, "a/D", stringConstant("java:/")))
            .file("a/E.class", javaClass(8, "a/E", stringConstant("java:comp/env/")))
            .file("a/F.class", javaClass(8, "a/F", stringConstant("java:/TransactionManager")));
    var ear = archive().nested("lib/x.jar", library).writeTo(folder.resolve("x.ear"));

    var report = new EarInspector().inspect(ear);

    assertThat(report.computedLookups())
        .extracting(EarReport.Reference::name)
        .containsExactly("java:/jdbc/", "java:jboss/datasources/{}DS");
    assertThat(report.possibleLookups())
        .extracting(EarReport.Reference::name)
        .containsExactly("java:/mail/Default");
  }
}
