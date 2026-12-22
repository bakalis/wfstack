package com.bakalis.wfstack.util;

import java.io.ByteArrayInputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/** Parses XML without ever resolving DTDs or external entities. */
public final class XmlParser {
  private static final int MAX_DEPTH = 200;

  private final XMLInputFactory factory;

  public XmlParser() {
    factory = XMLInputFactory.newDefaultFactory();
    factory.setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, true);
    factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
    factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
  }

  public XmlNode parse(byte[] xml) throws XMLStreamException {
    XMLStreamReader reader = factory.createXMLStreamReader(new ByteArrayInputStream(xml));
    Deque<Open> stack = new ArrayDeque<>();
    try {
      while (reader.hasNext()) {
        switch (reader.next()) {
          case XMLStreamConstants.START_ELEMENT -> {
            if (stack.size() == MAX_DEPTH) {
              throw new XMLStreamException("nested deeper than " + MAX_DEPTH + " elements");
            }
            stack.push(new Open(reader));
          }
          case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> {
            if (!stack.isEmpty()) {
              stack.peek().text.append(reader.getText());
            }
          }
          case XMLStreamConstants.END_ELEMENT -> {
            XmlNode node = stack.pop().close();
            if (stack.isEmpty()) {
              return node;
            }
            stack.peek().children.add(node);
          }
          default -> {}
        }
      }
    } finally {
      reader.close();
    }
    throw new XMLStreamException("no root element");
  }

  private static final class Open {
    final String name;
    final Map<String, String> attributes = new HashMap<>();
    final List<XmlNode> children = new ArrayList<>();
    final StringBuilder text = new StringBuilder();

    Open(XMLStreamReader reader) {
      name = reader.getLocalName();
      for (int i = 0; i < reader.getAttributeCount(); i++) {
        attributes.put(reader.getAttributeLocalName(i), reader.getAttributeValue(i));
      }
    }

    XmlNode close() {
      return new XmlNode(
          name, Map.copyOf(attributes), List.copyOf(children), text.toString().strip());
    }
  }
}
