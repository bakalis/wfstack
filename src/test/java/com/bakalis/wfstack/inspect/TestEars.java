package com.bakalis.wfstack.inspect;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

/** Builds small synthetic archives, so no real EAR is ever committed. */
public final class TestEars {
  private TestEars() {}

  public static Archive archive() {
    return new Archive();
  }

  public static final class Archive {
    private final Map<String, byte[]> entries = new LinkedHashMap<>();

    public Archive file(String name, byte[] content) {
      entries.put(name, content);
      return this;
    }

    public Archive file(String name, String content) {
      return file(name, content.getBytes(StandardCharsets.UTF_8));
    }

    public Archive nested(String name, Archive archive) {
      return file(name, archive.bytes());
    }

    public byte[] bytes() {
      var out = new ByteArrayOutputStream();
      try (var zip = new ZipOutputStream(out)) {
        for (var entry : entries.entrySet()) {
          zip.putNextEntry(new ZipEntry(entry.getKey()));
          zip.write(entry.getValue());
        }
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      return out.toByteArray();
    }

    public Path writeTo(Path file) {
      try {
        return Files.write(file, bytes());
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  }

  /** A class of the given Java version. The customizer may add annotations and members. */
  public static byte[] javaClass(int javaVersion, String name, Consumer<ClassWriter> customizer) {
    var writer = new ClassWriter(0);
    writer.visit(
        javaVersion + 44, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", new String[0]);
    customizer.accept(writer);
    writer.visitEnd();
    return writer.toByteArray();
  }

  public static byte[] javaClass(int javaVersion, String name) {
    return javaClass(javaVersion, name, writer -> {});
  }

  public static Consumer<ClassWriter> field(String type) {
    return writer -> writer.visitField(0, "f", "L" + type + ";", null, null).visitEnd();
  }

  /** A field annotated with {@code @Resource}; pairs are attribute name, value. */
  public static Consumer<ClassWriter> resourceField(String ee, String type, String... pairs) {
    return writer -> {
      var field = writer.visitField(0, "resource", "L" + type + ";", null, null);
      var annotation = field.visitAnnotation("L" + ee + "/annotation/Resource;", true);
      attributes(annotation, pairs);
      annotation.visitEnd();
      field.visitEnd();
    };
  }

  public static Consumer<ClassWriter> annotation(String type, String... pairs) {
    return writer -> {
      var annotation = writer.visitAnnotation("L" + type + ";", true);
      attributes(annotation, pairs);
      annotation.visitEnd();
    };
  }

  /** A message-driven bean; pairs are activation property name, value. */
  public static Consumer<ClassWriter> messageDriven(String ee, String... pairs) {
    return writer -> {
      var annotation = writer.visitAnnotation("L" + ee + "/ejb/MessageDriven;", true);
      var config = annotation.visitArray("activationConfig");
      for (int i = 0; i < pairs.length; i += 2) {
        var property = config.visitAnnotation(null, "L" + ee + "/ejb/ActivationConfigProperty;");
        attributes(property, "propertyName", pairs[i], "propertyValue", pairs[i + 1]);
        property.visitEnd();
      }
      config.visitEnd();
      annotation.visitEnd();
    };
  }

  /** A static field with a compile-time constant, which lands in the constant pool as a string. */
  public static Consumer<ClassWriter> stringConstant(String value) {
    return writer ->
        writer
            .visitField(
                Opcodes.ACC_STATIC | Opcodes.ACC_FINAL, "S", "Ljava/lang/String;", null, value)
            .visitEnd();
  }

  public static byte[] elf(int machine, boolean littleEndian) {
    byte[] header = new byte[64];
    header[0] = 0x7f;
    header[1] = 'E';
    header[2] = 'L';
    header[3] = 'F';
    header[4] = 2;
    header[5] = (byte) (littleEndian ? 1 : 2);
    header[littleEndian ? 18 : 19] = (byte) machine;
    return header;
  }

  private static void attributes(AnnotationVisitor annotation, String... pairs) {
    for (int i = 0; i < pairs.length; i += 2) {
      annotation.visit(pairs[i], pairs[i + 1]);
    }
  }
}
