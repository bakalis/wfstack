package com.bakalis.wfstack.cli;

import static com.bakalis.wfstack.inspect.TestEars.archive;
import static com.bakalis.wfstack.inspect.TestEars.javaClass;
import static com.bakalis.wfstack.inspect.TestEars.messageDriven;
import static org.assertj.core.api.Assertions.assertThat;

import com.bakalis.wfstack.config.LoadedConfig;
import com.bakalis.wfstack.util.ProcessRunner;
import com.bakalis.wfstack.util.SystemProcessRunner;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

/**
 * A WAR with a message-driven bean that receives from a broker outside WildFly, through a resource
 * adapter. Needs Docker and an internet connection: mvn test -Dtest=ExternalJmsIT
 */
class ExternalJmsIT {
  /** The names decide the order of the ports. ActiveMQ 6 is the first release for jakarta. */
  private static final List<Server> SERVERS =
      List.of(
          new Server("a10", "10.1.0.Final", 8, "javax", "5.16.7"),
          new Server("b23", "23.0.2.Final", 11, "javax", "5.16.7"),
          new Server("c42", "42.0.0.Final", 21, "jakarta", "6.1.6"));

  private static final int HTTP = 28080;
  private static final int PROXY = 28090;

  /** Sends a message and shows what the bean has received, and a class from the module. */
  private static final String PAGE =
      """
      <%%@ page import="javax.naming.InitialContext, %1$s.jms.*" %%><%%
      InitialContext context = new InitialContext();
      ConnectionFactory factory = (ConnectionFactory) context.lookup("java:/jms/ItCF");
      Queue queue = (Queue) context.lookup("java:/jms/queue/ItQueue");
      Connection connection = factory.createConnection();
      try {
        Session s = connection.createSession(false, Session.AUTO_ACKNOWLEDGE);
        s.createProducer(queue).send(s.createTextMessage("from %2$s"));
      } finally {
        connection.close();
      }
      for (int i = 0; i < 100 && System.getProperty("it.message") == null; i++) {
        Thread.sleep(200);
      }
      out.print("received=" + System.getProperty("it.message") + " module="
          + Thread.currentThread().getContextClassLoader().loadClass("it.Marker").getName());
      %%>\
      """;

  private static final String SIZE_PAGE =
      """
      <%@ page import="java.io.InputStream" %><%
      InputStream in = request.getInputStream();
      byte[] buffer = new byte[65536];
      long size = 0;
      for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
        size += n;
      }
      out.print("upgrade=" + request.getHeader("Upgrade") + " size=" + size + " " + request.getRequestURI() + "?" + request.getQueryString());
      %>\
      """;

  private record Server(String name, String wildfly, int java, String ee, String activemq) {}

  // Kept between runs because of the large downloads.
  private static final Path WORK = Path.of("target/it-jms");

  @TempDir Path folder;
  private ProcessRunner docker;
  private String config;

  private String wfstack(int expectedExitCode, String... command) {
    var arguments = new ArrayList<>(List.of(command));
    arguments.addAll(List.of("-f", config, "--work-dir", WORK.toString()));
    var out = new StringWriter();
    int exitCode =
        WfstackCommand.commandLine(
                Map.of(),
                folder,
                console -> {
                  docker = new SystemProcessRunner(console);
                  return docker;
                })
            .setOut(new PrintWriter(out))
            .setErr(new PrintWriter(out))
            .execute(arguments.toArray(String[]::new));
    assertThat(exitCode).as(() -> out + serverLogs()).isEqualTo(expectedExitCode);
    return out.toString();
  }

  private String serverLogs() {
    var logs = new StringBuilder();
    for (Server server : SERVERS) {
      String container = LoadedConfig.projectName(Path.of(config)) + "-wf-" + server.name();
      var command = List.of("docker", "logs", "--tail", "60", container);
      logs.append("\n--- ").append(server.name()).append('\n');
      logs.append(docker.run(command, folder).stdout());
    }
    return logs.toString();
  }

  private static String get(int port, String path) throws Exception {
    try (var http = HttpClient.newHttpClient()) {
      var uri = URI.create("http://localhost:" + port + path);
      return http.send(HttpRequest.newBuilder(uri).build(), BodyHandlers.ofString()).body().strip();
    }
  }

  /** onMessage(m) { System.setProperty("it.message", ((TextMessage) m).getText()); } */
  private static byte[] bean(String ee, String queue) {
    var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
    writer.visit(
        52,
        Opcodes.ACC_PUBLIC,
        "it/Receiver",
        null,
        "java/lang/Object",
        new String[] {ee + "/jms/MessageListener"});
    messageDriven(ee, "destinationType", ee + ".jms.Queue", "destination", queue).accept(writer);
    var init = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
    init.visitCode();
    init.visitVarInsn(Opcodes.ALOAD, 0);
    init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
    init.visitInsn(Opcodes.RETURN);
    init.visitMaxs(0, 0);
    init.visitEnd();
    var on =
        writer.visitMethod(
            Opcodes.ACC_PUBLIC, "onMessage", "(L" + ee + "/jms/Message;)V", null, null);
    String text = ee + "/jms/TextMessage";
    on.visitCode();
    on.visitLdcInsn("it.message");
    on.visitVarInsn(Opcodes.ALOAD, 1);
    on.visitTypeInsn(Opcodes.CHECKCAST, text);
    on.visitMethodInsn(Opcodes.INVOKEINTERFACE, text, "getText", "()Ljava/lang/String;", true);
    on.visitMethodInsn(
        Opcodes.INVOKESTATIC,
        "java/lang/System",
        "setProperty",
        "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
        false);
    on.visitInsn(Opcodes.POP);
    on.visitInsn(Opcodes.RETURN);
    on.visitMaxs(0, 0);
    on.visitEnd();
    writer.visitEnd();
    return writer.toByteArray();
  }

  /** A stateless bean with the web service method "String echo()". */
  private static byte[] webService(String ee) {
    var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
    writer.visit(52, Opcodes.ACC_PUBLIC, "it/Echo", null, "java/lang/Object", null);
    writer.visitAnnotation("L" + ee + "/ejb/Stateless;", true).visitEnd();
    writer.visitAnnotation("L" + ee + "/jws/WebService;", true).visitEnd();
    var init = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
    init.visitCode();
    init.visitVarInsn(Opcodes.ALOAD, 0);
    init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
    init.visitInsn(Opcodes.RETURN);
    init.visitMaxs(0, 0);
    init.visitEnd();
    var echo = writer.visitMethod(Opcodes.ACC_PUBLIC, "echo", "()Ljava/lang/String;", null, null);
    echo.visitCode();
    echo.visitLdcInsn("echo");
    echo.visitInsn(Opcodes.ARETURN);
    echo.visitMaxs(0, 0);
    echo.visitEnd();
    writer.visitEnd();
    return writer.toByteArray();
  }

  private void writeWar(Server server, String page) throws Exception {
    writeWar(server, page, "/it-" + server.name());
  }

  private void writeWar(Server server, String page, String contextRoot) throws Exception {
    String name = "it-" + server.name();
    Path file = folder.resolve("repo/it/" + name + "/1/" + name + "-1.war");
    Files.createDirectories(file.getParent());
    archive()
        .file(
            "META-INF/MANIFEST.MF",
            "Manifest-Version: 1.0\nDependencies: it.module, deployment.it-mq.rar\n")
        .file("index.jsp", page)
        .file("size.jsp", SIZE_PAGE)
        .file(
            "WEB-INF/jboss-web.xml",
            "<jboss-web><context-root>" + contextRoot + "</context-root></jboss-web>")
        .file("WEB-INF/classes/it/Receiver.class", bean(server.ee(), "IT." + server.name()))
        .writeTo(file);
  }

  private void writeStack() throws Exception {
    archive()
        .file("it/Marker.class", javaClass(8, "it/Marker"))
        .writeTo(folder.resolve("marker.jar"));
    // Read by docker compose too. Without it the adapters cannot connect.
    Files.writeString(folder.resolve(".env"), "MQ_SCHEME=tcp\n");
    var text =
        new StringBuilder(
            """
            version: 1
            localRepository: repo
            nexus: { repositories: ['https://repo1.maven.org/maven2/'] }
            ports: { http: %d, management: 29990, debug: 38787 }
            proxy: { port: %d }
            components:
              broker:
                type: container
                image: apache/activemq-classic:5.18.6
                port: 61616
                ready: [bash, -c, 'exec 3<>/dev/tcp/localhost/61616']
            modules:
              marker: { name: it.module, jars: [./marker.jar] }
            resourceAdapters:
            """
                .formatted(HTTP, PROXY));
    for (Server server : SERVERS) {
      text.append(
          """
            %1$s:
              artifact: org.apache.activemq:activemq-rar:%2$s
              fileName: it-mq.rar
              defaultForBeans: true
              properties: { ServerUrl: '${env:MQ_SCHEME}://${component:broker.address}' }
              connectionFactories:
                - name: ItCF
                  jndi: java:/jms/ItCF
                  class: org.apache.activemq.ra.ActiveMQManagedConnectionFactory
                  pool: { min: 0, max: 5 }
              adminObjects:
                - name: ItQueue
                  jndi: java:/jms/queue/ItQueue
                  class: org.apache.activemq.command.ActiveMQQueue
                  properties: { PhysicalName: IT.%1$s }
          """
              .formatted(server.name(), server.activemq()));
    }
    text.append("runtimes:\n");
    for (Server server : SERVERS) {
      text.append(
          "  %1$s: { wildfly: %2$s, java: %3$d, javaOpts: '-Xmx512m', modules: [marker], resourceAdapters: [%1$s] }\n"
              .formatted(server.name(), server.wildfly(), server.java()));
    }
    text.append("services:\n");
    for (Server server : SERVERS) {
      writeWar(server, PAGE.formatted(server.ee(), server.name()));
      text.append(
          "  - { name: %1$s, type: war, artifact: 'it:it-%1$s', version: 1, runtime: %1$s }\n"
              .formatted(server.name()));
    }
    // An EAR without a WAR: the path of its web service is in the EJB JAR.
    for (Server server : SERVERS) {
      String name = "ws-" + server.name();
      Path ear = folder.resolve("repo/it/" + name + "/1/" + name + "-1.ear");
      Files.createDirectories(ear.getParent());
      var jar =
          archive()
              .file("it/Echo.class", webService(server.ee()))
              .file(
                  "META-INF/jboss-webservices.xml",
                  "<webservices xmlns=\"http://www.jboss.com/xml/ns/javaee\"><context-root>/soap/"
                      + server.name()
                      + "</context-root></webservices>");
      archive().nested("beans.jar", jar).writeTo(ear);
      text.append(
          "  - { name: %1$s, artifact: 'it:%1$s', version: 1, runtime: %2$s }\n"
              .formatted(name, server.name()));
    }
    config = Files.writeString(folder.resolve("jms-it.yaml"), text).toString();
  }

  @AfterEach
  void removeContainers() {
    if (config != null) {
      wfstack(0, "down", "--volumes");
    }
  }

  @Test
  void beansReceiveThroughAResourceAdapter() throws Exception {
    writeStack();

    assertThat(wfstack(0, "up"))
        .contains("Resource adapter a10 in wf-a10: OK", "http://localhost:28080/it-a10")
        .doesNotContain("[C14]", "[C7]");

    for (int i = 0; i < SERVERS.size(); i++) {
      String name = SERVERS.get(i).name();
      assertThat(get(HTTP + i, "/it-" + name + "/"))
          .as(() -> serverLogs())
          .isEqualTo("received=from " + name + " module=it.Marker");
    }

    writeWar(SERVERS.getFirst(), "second");
    checkProxy();

    // The adapter and the module are in the image, also when the applications are not.
    assertThat(wfstack(0, "up", "--dev")).contains("Resource adapter c42 in wf-c42: OK");
    assertThat(get(HTTP, "/it-a10/")).isEqualTo("second");

    writeWar(SERVERS.getFirst(), "third");
    wfstack(0, "redeploy", "a10");
    assertThat(get(HTTP, "/it-a10/")).isEqualTo("third");
    // Its server was replaced by `up --dev`, and the proxy was not.
    assertThat(get(PROXY, "/it-a10/")).isEqualTo("third");

    writeWar(SERVERS.getFirst(), "moved", "/moved/here");
    wfstack(0, "redeploy", "a10");
    assertThat(getWhenReloaded("/moved/here/")).isEqualTo("moved");
    assertThat(get(PROXY, "/it-a10/")).startsWith("No service has this path");
    assertThat(wfstack(0, "up"))
        .contains("Proxy: OK", "http://localhost:28090/moved/here goes to a10 on wf-a10");
    assertThat(get(PROXY, "/moved/here/")).isEqualTo("moved");
  }

  /** nginx answers with the old routes for a moment after it is told to reload. */
  private static String getWhenReloaded(String path) throws Exception {
    String body = get(PROXY, path);
    for (int i = 0; i < 20 && body.startsWith("No service"); i++) {
      Thread.sleep(100);
      body = get(PROXY, path);
    }
    return body;
  }

  /** Java's client does not allow these headers. The page tells which ones reached WildFly. */
  private static String webSocketRequest(String path) throws Exception {
    try (var socket = new Socket("localhost", PROXY)) {
      socket.setSoTimeout(10_000);
      String request =
          "GET "
              + path
              + " HTTP/1.1\r\nHost: x\r\nConnection: Upgrade\r\nUpgrade: WebSocket\r\n\r\n";
      socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
      var answer = new StringBuilder();
      var in = socket.getInputStream();
      while (answer.indexOf("size=") < 0) {
        int next = in.read();
        if (next < 0) {
          break;
        }
        answer.append((char) next);
      }
      return answer.append((char) in.read()).toString();
    }
  }

  private void checkProxy() throws Exception {
    assertThat(get(PROXY, "/")).startsWith("No service has this path");
    assertThat(webSocketRequest("/it-a10/size.jsp")).contains("upgrade=websocket size=0");
    assertThat(get(PROXY, "/it-a10x/")).startsWith("No service has this path");
    try (var http = HttpClient.newHttpClient()) {
      for (Server server : SERVERS) {
        String name = server.name();
        String root = "http://localhost:" + PROXY + "/it-" + name;
        assertThat(get(PROXY, "/it-" + name + "/"))
            .isEqualTo("received=from " + name + " module=it.Marker");
        assertThat(get(PROXY, "/soap/" + name + "/Echo?wsdl")).contains("definitions", "echo");
        var redirect =
            http.send(HttpRequest.newBuilder(URI.create(root)).build(), BodyHandlers.ofString());
        assertThat(redirect.headers().firstValue("Location")).hasValue(root + "/");
        // Larger than nginx accepts by default, and with a path that must not be decoded.
        var upload =
            HttpRequest.newBuilder(URI.create(root + "/size.jsp;v=a%2Fb?q=%20x"))
                .POST(BodyPublishers.ofByteArray(new byte[5_000_000]))
                .build();
        assertThat(http.send(upload, BodyHandlers.ofString()).body().strip())
            .isEqualTo("upgrade=null size=5000000 /it-" + name + "/size.jsp;v=a%2Fb?q=%20x");
      }
    }
  }
}
