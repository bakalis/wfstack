package com.bakalis.wfstack.generate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class CliEscaperTest {
  @Test
  void quotesAnOracleDescriptorUrl() {
    String url =
        "jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS=(PROTOCOL=TCP)(HOST=ora)(PORT=1521))"
            + "(CONNECT_DATA=(SERVICE_NAME=BILL)))";
    assertThat(CliEscaper.quote(url)).isEqualTo('"' + url + '"');
  }

  @Test
  void escapesQuotesAndBackslashes() {
    assertThat(CliEscaper.quote("a\"b\\c")).isEqualTo("\"a\\\"b\\\\c\"");
  }

  @Test
  void turnsReferencesIntoWildflyExpressions() {
    assertThat(CliEscaper.quote("jdbc:x://${env:HOST}/db"))
        .isEqualTo("\"jdbc:x://${env.HOST}/db\"");
    assertThat(CliEscaper.expressions("/a:add(v=\"${env:V}\")"))
        .isEqualTo("/a:add(v=\"${env.V}\")");
  }

  @Test
  void rejectsLineBreaksWhichWouldStartANewCommand() {
    assertThatThrownBy(() -> CliEscaper.quote("x\n:shutdown"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
