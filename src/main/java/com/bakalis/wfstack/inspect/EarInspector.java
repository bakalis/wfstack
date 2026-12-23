package com.bakalis.wfstack.inspect;

import com.bakalis.wfstack.util.WfstackException;
import com.bakalis.wfstack.util.XmlParser;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.Manifest;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import javax.xml.stream.XMLStreamException;

/** Walks an EAR and every archive inside it, and collects what the server has to provide. */
public final class EarInspector {
  private static final int MAX_NESTING = 6;
  private static final int MAX_IN_MEMORY = 32 * 1024 * 1024;
  private static final long MAX_NESTED_ARCHIVE = 2L * 1024 * 1024 * 1024;

  private static final Pattern NESTED_ARCHIVE = Pattern.compile("(?i).*\\.(?:war|jar|rar)");
  private static final Pattern NATIVE =
      Pattern.compile("(?i).*\\.(?:so(?:\\.\\d+)*|dylib|dll|jnilib)");
  private static final Pattern DESCRIPTOR =
      Pattern.compile(
          "(?:META-INF|WEB-INF|WEB-INF/classes/META-INF)/(?:application|jboss-app|web|jboss-web"
              + "|ejb-jar|jboss-ejb3|persistence|jboss-deployment-structure|jboss-ejb-client|jboss-webservices)\\.xml"
              + "|.*-(?:ds|jms)\\.xml");
  private static final Pattern UNPACKED_MODULE = Pattern.compile("(?i)([^/]+\\.(?:war|jar))/.+");

  private final ClassScanner classScanner = new ClassScanner();
  private final XmlParser xmlParser = new XmlParser();

  /** Inspects an EAR or WAR and names the report after the file. */
  public EarReport inspect(Path file) {
    return inspect(file.getFileName().toString().replaceFirst("(?i)\\.[ew]ar$", ""), file);
  }

  public EarReport inspect(String name, Path file) {
    return inspect(name, file, file.getFileName().toString());
  }

  /** The last name is the one in the server, which decides the context root of a WAR. */
  public EarReport inspect(String name, Path ear, String deployedAs) {
    var findings = new ReportBuilder();
    try (var zip = new ZipFile(ear.toFile())) {
      boolean war = deployedAs.toLowerCase(Locale.ROOT).endsWith(".war");
      scan(zip, "", new Archive("", war ? Role.WAR : Role.EAR, 0, deployedAs), findings);
    } catch (IOException | IllegalArgumentException e) {
      throw new WfstackException("Cannot read " + ear + ": " + e.getMessage(), e);
    }
    return findings.build(name, deployedAs);
  }

  enum Role {
    EAR,
    WAR,
    MODULE,
    LIBRARY
  }

  /** An archive being scanned. The path is empty for the outermost one. */
  record Archive(String path, Role role, int depth, String fileName) {
    Archive(String path, Role role, int depth) {
      this(path, role, depth, path);
    }

    String locate(String entry) {
      return path.isEmpty() ? entry : path + "!/" + entry;
    }

    boolean isLibrary() {
      return role == Role.LIBRARY;
    }
  }

  /**
   * Scans one archive. The prefix is empty, or the folder that holds an unpacked module; entry
   * names are always taken relative to it.
   */
  private void scan(ZipFile zip, String prefix, Archive archive, ReportBuilder findings)
      throws IOException {
    List<ZipEntry> nested = new ArrayList<>();
    Set<String> unpacked = new TreeSet<>();
    var archiveFindings = new ArchiveFindings(archive, findings);
    for (var entries = zip.entries(); entries.hasMoreElements(); ) {
      ZipEntry entry = entries.nextElement();
      if (entry.isDirectory() || !entry.getName().startsWith(prefix)) {
        continue;
      }
      String name = entry.getName().substring(prefix.length());
      var unpackedModule = UNPACKED_MODULE.matcher(name);
      if (archive.role() == Role.EAR && unpackedModule.matches()) {
        unpacked.add(unpackedModule.group(1));
      } else if (NESTED_ARCHIVE.matcher(name).matches()) {
        nested.add(entry);
      } else if (name.endsWith(".class")) {
        scanClass(zip, entry, name, archive, archiveFindings, findings);
      } else if (NATIVE.matcher(name).matches()) {
        try (InputStream in = zip.getInputStream(entry)) {
          String architecture = ElfReader.architecture(in.readNBytes(ElfReader.HEADER_BYTES));
          findings.nativeLibrary(archive.locate(name), architecture);
        }
      } else if (name.equals("META-INF/MANIFEST.MF")) {
        scanManifest(zip, entry, archive.locate(name), archiveFindings, findings);
      } else if (DESCRIPTOR.matcher(name).matches()) {
        scanDescriptor(zip, entry, name, archive, archiveFindings, findings);
      } else if (name.endsWith("META-INF/jboss-ejb-client.properties")) {
        findings.remoteEjb("jboss-ejb-client.properties", archive.locate(name));
      }
    }
    archiveFindings.finish();
    // Modules last: application.xml decides their role and context root.
    for (ZipEntry entry : nested) {
      scanNested(zip, entry, entry.getName().substring(prefix.length()), archive, findings);
    }
    for (String module : unpacked) {
      var moduleArchive = new Archive(module, role(module, archive, findings), archive.depth() + 1);
      scan(zip, module + "/", moduleArchive, findings);
    }
  }

  private void scanNested(
      ZipFile zip, ZipEntry entry, String name, Archive parent, ReportBuilder findings)
      throws IOException {
    String location = parent.locate(name);
    if (parent.depth() == MAX_NESTING) {
      findings.warnOnce(location + " is nested too deep and was not inspected");
      return;
    }
    Path copy = Files.createTempFile("wfstack-", ".zip");
    try {
      if (!copy(zip, entry, copy)) {
        findings.warnOnce(location + " is larger than 2 GB unpacked and was not inspected");
        return;
      }
      var archive = new Archive(location, role(name, parent, findings), parent.depth() + 1);
      try (var nestedZip = new ZipFile(copy.toFile())) {
        scan(nestedZip, "", archive, findings);
      } catch (IOException | IllegalArgumentException e) {
        findings.warnOnce(location + " could not be read completely: " + e.getMessage());
      }
    } finally {
      Files.deleteIfExists(copy);
    }
  }

  private static Role role(String name, Archive parent, ReportBuilder findings) {
    if (parent.role() != Role.EAR) {
      return Role.LIBRARY;
    }
    if (name.toLowerCase(Locale.ROOT).endsWith(".war")) {
      return Role.WAR;
    }
    boolean module = findings.isDeclaredModule(name) || !name.contains("/");
    return module && !findings.isInLibraryDirectory(name) ? Role.MODULE : Role.LIBRARY;
  }

  private static boolean copy(ZipFile zip, ZipEntry entry, Path target) throws IOException {
    try (InputStream in = zip.getInputStream(entry);
        OutputStream out = Files.newOutputStream(target)) {
      byte[] buffer = new byte[64 * 1024];
      long total = 0;
      for (int read; (read = in.read(buffer)) != -1; ) {
        total += read;
        if (total > MAX_NESTED_ARCHIVE) {
          return false;
        }
        out.write(buffer, 0, read);
      }
      return true;
    }
  }

  private void scanClass(
      ZipFile zip,
      ZipEntry entry,
      String name,
      Archive archive,
      ArchiveFindings archiveFindings,
      ReportBuilder findings)
      throws IOException {
    // Older JVMs ignore these, so they say nothing about the Java version the EAR needs.
    if (name.startsWith("META-INF/versions/") || name.endsWith("module-info.class")) {
      return;
    }
    byte[] bytes = read(zip, entry, archive.locate(name), findings);
    if (bytes == null) {
      return;
    }
    String location = archive.locate(name);
    int major = ClassScanner.majorVersion(bytes);
    if (major < 0) {
      findings.warnOnce(location + " is not a valid class file");
      return;
    }
    findings.bytecode(major, location);
    try {
      archiveFindings.classFacts(classScanner.scan(bytes), location);
    } catch (RuntimeException e) {
      findings.warnOnce(location + " could not be analysed: " + e.getMessage());
    }
  }

  private static void scanManifest(
      ZipFile zip,
      ZipEntry entry,
      String location,
      ArchiveFindings archiveFindings,
      ReportBuilder findings)
      throws IOException {
    byte[] bytes = read(zip, entry, location, findings);
    if (bytes == null) {
      return;
    }
    try {
      archiveFindings.manifest(new Manifest(new ByteArrayInputStream(bytes)), location);
    } catch (IOException e) {
      findings.warnOnce(location + " is not a valid manifest: " + e.getMessage());
    }
  }

  private void scanDescriptor(
      ZipFile zip,
      ZipEntry entry,
      String name,
      Archive archive,
      ArchiveFindings archiveFindings,
      ReportBuilder findings)
      throws IOException {
    byte[] bytes = read(zip, entry, archive.locate(name), findings);
    if (bytes == null) {
      return;
    }
    String location = archive.locate(name);
    try {
      archiveFindings.descriptor(
          name.substring(name.lastIndexOf('/') + 1), xmlParser.parse(bytes), location);
    } catch (XMLStreamException e) {
      findings.warnOnce(location + " is not valid XML: " + e.getMessage().replaceAll("\\s+", " "));
    }
  }

  private static byte[] read(ZipFile zip, ZipEntry entry, String location, ReportBuilder findings)
      throws IOException {
    try (InputStream in = zip.getInputStream(entry)) {
      byte[] bytes = in.readNBytes(MAX_IN_MEMORY + 1);
      if (bytes.length > MAX_IN_MEMORY) {
        findings.warnOnce(location + " is larger than 32 MB; skipped");
        return null;
      }
      return bytes;
    }
  }
}
