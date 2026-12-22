package com.bakalis.wfstack.docker;

import com.bakalis.wfstack.util.ProcessRunner.Result;
import org.jboss.dmr.ModelNode;

/** Reads what jboss-cli prints for an operation, which has the same form in every version. */
final class DmrParser {
  /** The result is null when it is undefined. The failure is null on success. */
  record Answer(boolean success, String result, String failure) {}

  private DmrParser() {}

  static Answer parse(Result output) {
    String text = output.stdout();
    // Java and the CLI may print warnings before the answer.
    int start = text.indexOf("{");
    if (start >= 0) {
      try {
        ModelNode node = ModelNode.fromString(text.substring(start));
        if (node.get("outcome").asString().equals("success")) {
          ModelNode result = node.get("result");
          return new Answer(true, result.isDefined() ? result.asString() : null, null);
        }
        return new Answer(false, null, node.get("failure-description").asString());
      } catch (IllegalArgumentException e) {
        // Falls through: the output is something else, such as a stack trace.
      }
    }
    String message = (text + output.stderr()).strip();
    return new Answer(false, null, message.isEmpty() ? "no answer" : message);
  }
}
