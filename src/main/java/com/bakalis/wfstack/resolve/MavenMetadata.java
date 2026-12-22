package com.bakalis.wfstack.resolve;

import com.bakalis.wfstack.util.WfstackException;
import com.bakalis.wfstack.util.XmlNode;
import com.bakalis.wfstack.util.XmlParser;
import java.util.List;
import java.util.Optional;
import javax.xml.stream.XMLStreamException;

/** A maven-metadata.xml file, of an artifact or of one snapshot version. */
final class MavenMetadata {
  private final Optional<XmlNode> versioning;

  MavenMetadata(byte[] xml, String url) {
    try {
      versioning = new XmlParser().parse(xml).children("versioning").findFirst();
    } catch (XMLStreamException e) {
      throw new WfstackException(url + " is not valid Maven metadata", e);
    }
  }

  List<String> versions() {
    return versioning.stream()
        .flatMap(v -> v.children("versions"))
        .flatMap(v -> v.children("version"))
        .map(XmlNode::text)
        .toList();
  }

  /** The release field: the version deployed last, which need not be the highest. May be null. */
  String release() {
    return versioning.map(v -> v.childText("release")).orElse(null);
  }

  /** The timestamped version behind a snapshot, or the snapshot version if none is listed. */
  String snapshotVersion(Coordinates artifact) {
    String classifier = artifact.classifier() == null ? "" : artifact.classifier();
    var listed =
        versioning.stream()
            .flatMap(v -> v.children("snapshotVersions"))
            .flatMap(v -> v.children("snapshotVersion"))
            .filter(v -> artifact.extension().equals(v.childText("extension")))
            .filter(
                v -> classifier.equals(Optional.ofNullable(v.childText("classifier")).orElse("")))
            .map(v -> v.childText("value"))
            .filter(value -> value != null && Coordinates.isSafeVersion(value))
            .findFirst();
    return listed.orElse(artifact.version());
  }
}
