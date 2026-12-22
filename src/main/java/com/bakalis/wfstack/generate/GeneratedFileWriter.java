package com.bakalis.wfstack.generate;

import com.bakalis.wfstack.util.WfstackException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

/** Writes the build folder: text with \n line endings and UTF-8 on every OS. */
final class GeneratedFileWriter {
  private static final String MARKER = ".generated-by-wfstack";

  private final Path root;

  /** Empties the folder first, but only if an earlier run created it. */
  GeneratedFileWriter(Path root) {
    this.root = root;
    try {
      if (Files.exists(root)) {
        if (!Files.exists(root.resolve(MARKER)) && !isEmpty(root)) {
          throw new WfstackException(
              root
                  + " was not created by wfstack, so it is not overwritten; use another --work-dir");
        }
        delete(root);
      }
      Files.createDirectories(root);
      Files.writeString(root.resolve(MARKER), "");
    } catch (IOException e) {
      throw new WfstackException("Cannot prepare " + root + ": " + e.getMessage(), e);
    }
  }

  private static boolean isEmpty(Path folder) throws IOException {
    try (var files = Files.list(folder)) {
      return files.findAny().isEmpty();
    }
  }

  private static void delete(Path folder) throws IOException {
    try (var files = Files.walk(folder)) { // Does not follow links.
      for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(file);
      }
    }
  }

  Path write(String path, String content) {
    Path file = root.resolve(path);
    try {
      Files.createDirectories(file.getParent());
      return Files.writeString(file, content.replace("\r\n", "\n"));
    } catch (IOException e) {
      throw new WfstackException("Cannot write " + file + ": " + e.getMessage(), e);
    }
  }

  Path createFolder(String path) {
    try {
      return Files.createDirectories(root.resolve(path));
    } catch (IOException e) {
      throw new WfstackException("Cannot create " + root.resolve(path) + ": " + e.getMessage(), e);
    }
  }

  void copy(Path source, String path) {
    Path target = root.resolve(path);
    try {
      Files.createDirectories(target.getParent());
      Files.copy(source, target);
    } catch (IOException e) {
      throw new WfstackException("Cannot copy " + source + " to " + target + ": " + e, e);
    }
  }
}
