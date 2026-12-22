package com.bakalis.wfstack.generate;

import com.bakalis.wfstack.plan.StackPlan;
import java.nio.file.Path;
import java.util.List;
import java.util.SortedMap;

/** The generated build folder. Images are keyed by container name. */
public record BuildLayout(
    StackPlan plan,
    Path composeFile,
    List<BaseImage> baseImages,
    SortedMap<String, String> images) {

  /** A WildFly image to build before the containers' own images. */
  public record BaseImage(String name, String platform, Path folder) {
    public String folderName() {
      return "./" + folder.getFileName();
    }
  }
}
