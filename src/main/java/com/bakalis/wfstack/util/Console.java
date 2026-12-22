package com.bakalis.wfstack.util;

import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import picocli.CommandLine.Help.Ansi;

/** All user-facing output: plain text, coloured messages and ASCII tables. */
public final class Console {
  private final PrintWriter out;
  private final PrintWriter err;
  private final Ansi ansi;
  private final boolean verbose;

  public Console(PrintWriter out, PrintWriter err, Ansi ansi, boolean verbose) {
    this.out = out;
    this.err = err;
    this.ansi = ansi;
    this.verbose = verbose;
  }

  public void println(String line) {
    out.println(printable(line));
    out.flush();
  }

  /** Writes text exactly as given, for machine-readable output. */
  public void raw(String text) {
    out.println(text);
    out.flush();
  }

  /** Information that is not part of the command's output, so it goes to stderr. */
  public void note(String message) {
    label("cyan", "note:", message);
  }

  public void warn(String message) {
    label("yellow", "warning:", message);
  }

  public void error(String message) {
    label("red", "error:", message);
  }

  public void verbose(String message) {
    if (verbose) {
      err.println(printable(message));
      err.flush();
    }
  }

  private void label(String colour, String label, String message) {
    // Only the label goes through picocli markup; messages may contain "@|" themselves.
    err.println(ansi.string("@|" + colour + " " + label + "|@") + " " + printableLines(message));
    err.flush();
  }

  /** Prints a table. Each cell is a list of lines; an empty cell is shown as "-". */
  public void table(List<String> headers, List<List<List<String>>> rows) {
    int columns = headers.size();
    int[] widths = new int[columns];
    for (int c = 0; c < columns; c++) {
      widths[c] = headers.get(c).length();
      for (var row : rows) {
        for (String line : row.get(c)) {
          widths[c] = Math.max(widths[c], printable(line).length());
        }
      }
    }
    printRow(headers, widths);
    for (var row : rows) {
      int height = row.stream().mapToInt(List::size).max().orElse(1);
      for (int i = 0; i < Math.max(height, 1); i++) {
        List<String> line = new ArrayList<>();
        for (var cell : row) {
          line.add(i < cell.size() ? printable(cell.get(i)) : i == 0 ? "-" : "");
        }
        printRow(line, widths);
      }
    }
    out.flush();
  }

  private void printRow(List<String> cells, int[] widths) {
    var line = new StringBuilder();
    for (int c = 0; c < widths.length; c++) {
      line.append(cells.get(c)).append(" ".repeat(widths[c] - cells.get(c).length() + 2));
    }
    out.println(line.toString().stripTrailing());
  }

  /** Further lines are indented, so that no part of a message can look like another message. */
  private static String printableLines(String text) {
    return text.lines().map(Console::printable).collect(Collectors.joining("\n  "));
  }

  /** Text can come from untrusted archives, so control characters must not reach the terminal. */
  private static String printable(String text) {
    return text.replaceAll("\\p{Cntrl}", "?");
  }
}
