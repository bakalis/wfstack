package com.bakalis.wfstack.util;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.PrintWriter;
import java.io.StringWriter;
import org.junit.jupiter.api.Test;
import picocli.CommandLine.Help.Ansi;

class ConsoleTest {
  @Test
  void keepsLineBreaksInMessagesButNoOtherControlCharacters() {
    var err = new StringWriter();
    var console = new Console(new PrintWriter(err), new PrintWriter(err), Ansi.OFF, false);

    console.error("first\r\nerror: forged \u001b[31m");

    assertThat(err.toString().lines()).containsExactly("error: first", "  error: forged ?[31m");
  }
}
