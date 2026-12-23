package com.bakalis.wfstack.inspect;

import com.bakalis.wfstack.inspect.ClassFacts.MessageDriven;
import com.bakalis.wfstack.inspect.ClassFacts.ResourceRef;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/** Reads constant pools and annotations. Classes are parsed as bytes, never loaded. */
final class ClassScanner {
  private static final int API = Opcodes.ASM9;
  private static final int CONSTANT_UTF8 = 1;
  private static final int CONSTANT_STRING = 8;

  /**
   * Server-provided EE packages renamed from javax to jakarta. A match must start a class name or
   * follow the L of a descriptor, so relocated copies such as shaded/javax/servlet do not count.
   * Packages that are also in the JDK or often bundled (annotation, transaction, xml) are left out.
   */
  private static final Pattern EE_REFERENCE =
      Pattern.compile(
          "(?:^|(?:^|[^\\w/$])L)(javax|jakarta)/"
              + "(?:ejb|persistence|servlet|jms|inject|enterprise|faces|ws/rs)/");

  private static final Pattern RELEVANT_ANNOTATION =
      Pattern.compile(
          "L.*/(?:Resources?|MessageDriven|DataSourceDefinitions?|JMSDestinationDefinitions?"
              + "|SecurityDomain|ResourceAdapter);");

  private static final Set<String> JNDI_PREFIXES = Set.of("java:", "ejb:");

  /** Class-file major version, or -1 when the bytes are not a class file. */
  static int majorVersion(byte[] bytes) {
    boolean isClass =
        bytes.length >= 8
            && (bytes[0] & 0xff) == 0xca
            && (bytes[1] & 0xff) == 0xfe
            && (bytes[2] & 0xff) == 0xba
            && (bytes[3] & 0xff) == 0xbe;
    return isClass ? (bytes[6] & 0xff) << 8 | bytes[7] & 0xff : -1;
  }

  /** Throws a RuntimeException of any kind when the class is malformed or too new for ASM. */
  ClassFacts scan(byte[] bytes) {
    var reader = new ClassReader(bytes);
    List<String> jndiConstants = new ArrayList<>();
    var stringText = new BitSet();
    for (int i = 1; i < reader.getItemCount(); i++) {
      int offset = reader.getItem(i);
      if (offset != 0 && bytes[offset - 1] == CONSTANT_STRING) {
        int textIndex = reader.readUnsignedShort(offset);
        stringText.set(textIndex);
        String value = utf8(reader, bytes, textIndex);
        if (JNDI_PREFIXES.stream().anyMatch(value::startsWith)) {
          // javac marks the variable parts of a string concatenation with \1 and \2.
          jndiConstants.add(value.replaceAll("[\\x01\\x02]", "{}"));
        }
      }
    }
    boolean javax = false;
    boolean jakarta = false;
    boolean annotated = false;
    for (int i = 1; i < reader.getItemCount(); i++) {
      int offset = reader.getItem(i);
      if (offset == 0 || bytes[offset - 1] != CONSTANT_UTF8 || stringText.get(i)) {
        continue;
      }
      String value = utf8(reader, bytes, i);
      if (value.contains("javax/") || value.contains("jakarta/")) {
        var matcher = EE_REFERENCE.matcher(value);
        while (matcher.find()) {
          javax |= matcher.group(1).equals("javax");
          jakarta |= matcher.group(1).equals("jakarta");
        }
      }
      annotated |= value.endsWith(";") && RELEVANT_ANNOTATION.matcher(value).matches();
    }
    var annotations = new AnnotationCollector();
    if (annotated) {
      reader.accept(
          annotations, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    }
    return new ClassFacts(
        reader.getClassName().replace('/', '.'),
        javax,
        jakarta,
        jndiConstants,
        annotations.resources,
        annotations.messageDriven,
        annotations.datasourceDefinitions,
        annotations.jmsDefinitions,
        annotations.securityDomains,
        annotations.resourceAdapter);
  }

  private static String utf8(ClassReader reader, byte[] bytes, int index) {
    int offset = reader.getItem(index);
    int length = reader.readUnsignedShort(offset);
    return new String(bytes, offset + 2, length, StandardCharsets.UTF_8);
  }

  private static boolean isEe(String descriptor, String nameWithoutNamespace) {
    return descriptor.equals("Ljavax/" + nameWithoutNamespace + ";")
        || descriptor.equals("Ljakarta/" + nameWithoutNamespace + ";");
  }

  private static final class AnnotationCollector extends ClassVisitor {
    final List<ResourceRef> resources = new ArrayList<>();
    final List<String> datasourceDefinitions = new ArrayList<>();
    final List<String> jmsDefinitions = new ArrayList<>();
    final List<String> securityDomains = new ArrayList<>();
    MessageDriven messageDriven;
    String resourceAdapter;
    private String className;

    AnnotationCollector() {
      super(API);
    }

    @Override
    public void visit(int v, int access, String name, String sig, String parent, String[] ifs) {
      className = name.replace('/', '.');
    }

    @Override
    public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
      if (isEe(descriptor, "ejb/MessageDriven")) {
        return new Values(this::messageDriven);
      }
      if (isEe(descriptor, "annotation/Resource")) {
        return new Values(v -> resource(v, null, null));
      }
      if (isEe(descriptor, "annotation/Resources")) {
        return new Values(v -> v.nested.forEach(n -> resource(n, null, null)));
      }
      if (isEe(descriptor, "annotation/sql/DataSourceDefinition")) {
        return new Values(v -> addName(v, datasourceDefinitions));
      }
      if (isEe(descriptor, "annotation/sql/DataSourceDefinitions")) {
        return new Values(v -> v.nested.forEach(n -> addName(n, datasourceDefinitions)));
      }
      if (isEe(descriptor, "jms/JMSDestinationDefinition")) {
        return new Values(v -> addName(v, jmsDefinitions));
      }
      if (isEe(descriptor, "jms/JMSDestinationDefinitions")) {
        return new Values(v -> v.nested.forEach(n -> addName(n, jmsDefinitions)));
      }
      if (descriptor.equals("Lorg/jboss/ejb3/annotation/ResourceAdapter;")) {
        return new Values(v -> resourceAdapter = v.simple.get("value"));
      }
      if (descriptor.endsWith("/SecurityDomain;")) {
        return new Values(v -> {
          if (v.simple.get("value") != null) {
            securityDomains.add(v.simple.get("value"));
          }
        });
      }
      return null;
    }

    @Override
    public FieldVisitor visitField(int access, String name, String type, String sig, Object value) {
      return new FieldVisitor(API) {
        @Override
        public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
          return isEe(descriptor, "annotation/Resource")
              ? new Values(v -> resource(v, name, Type.getType(type).getClassName()))
              : null;
        }
      };
    }

    @Override
    public MethodVisitor visitMethod(int access, String name, String type, String sig, String[] e) {
      Type[] parameters = Type.getArgumentTypes(type);
      if (parameters.length != 1 || !name.startsWith("set") || name.length() == 3) {
        return null;
      }
      String property = Character.toLowerCase(name.charAt(3)) + name.substring(4);
      return new MethodVisitor(API) {
        @Override
        public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
          return isEe(descriptor, "annotation/Resource")
              ? new Values(v -> resource(v, property, parameters[0].getClassName()))
              : null;
        }
      };
    }

    private void resource(Values values, String member, String memberType) {
      String type = values.simple.getOrDefault("type", memberType);
      String name = values.simple.getOrDefault("name", className + "/" + member);
      String lookup = values.simple.getOrDefault("lookup", values.simple.get("mappedName"));
      if (type != null) {
        resources.add(new ResourceRef(name, type, lookup));
      }
    }

    private void messageDriven(Values values) {
      Map<String, String> properties = new HashMap<>();
      if (values.simple.containsKey("mappedName")) {
        properties.put("mappedName", values.simple.get("mappedName"));
      }
      for (Values property : values.nested) {
        String name = property.simple.get("propertyName");
        String value = property.simple.get("propertyValue");
        if (name != null && value != null) {
          properties.put(name, value);
        }
      }
      String simpleName = className.substring(className.lastIndexOf('.') + 1);
      messageDriven = new MessageDriven(values.simple.getOrDefault("name", simpleName), properties);
    }

    private static void addName(Values values, List<String> target) {
      if (values.simple.get("name") != null) {
        target.add(values.simple.get("name"));
      }
    }
  }

  /** Collects an annotation's string and class values, and any annotations nested inside it. */
  private static final class Values extends AnnotationVisitor {
    final Map<String, String> simple = new HashMap<>();
    final List<Values> nested = new ArrayList<>();
    private final Consumer<Values> whenDone;

    Values(Consumer<Values> whenDone) {
      super(API);
      this.whenDone = whenDone;
    }

    @Override
    public void visit(String name, Object value) {
      String text = value instanceof Type type ? type.getClassName() : value.toString();
      if (name != null && !text.isEmpty()) {
        simple.put(name, text);
      }
    }

    @Override
    public AnnotationVisitor visitAnnotation(String name, String descriptor) {
      return new Values(nested::add);
    }

    @Override
    public AnnotationVisitor visitArray(String name) {
      return new AnnotationVisitor(API) {
        @Override
        public void visit(String ignored, Object value) {
          Values.this.visit(name, value);
        }

        @Override
        public AnnotationVisitor visitAnnotation(String ignored, String descriptor) {
          return new Values(nested::add);
        }
      };
    }

    @Override
    public void visitEnd() {
      whenDone.accept(this);
    }
  }
}
