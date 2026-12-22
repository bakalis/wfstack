package com.bakalis.wfstack.util;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** A parsed XML element. Names are local names: descriptors differ in namespace by EE version. */
public record XmlNode(
    String name, Map<String, String> attributes, List<XmlNode> children, String text) {

  /** Every element below this one with the given name, at any depth. */
  public List<XmlNode> all(String name) {
    List<XmlNode> found = new ArrayList<>();
    for (XmlNode child : children) {
      if (child.name.equals(name)) {
        found.add(child);
      }
      found.addAll(child.all(name));
    }
    return found;
  }

  public Stream<XmlNode> children(String name) {
    return children.stream().filter(child -> child.name.equals(name));
  }

  /** Text of the first direct child that has one of these names and is not empty, else null. */
  public String childText(String... names) {
    for (String name : names) {
      var text = children(name).map(XmlNode::text).filter(t -> !t.isEmpty()).findFirst();
      if (text.isPresent()) {
        return text.get();
      }
    }
    return null;
  }
}
