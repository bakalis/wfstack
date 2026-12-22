package com.bakalis.wfstack.resolve;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

record Credentials(String user, String password) {
  String basicAuth() {
    byte[] pair = (user + ":" + password).getBytes(StandardCharsets.UTF_8);
    return "Basic " + Base64.getEncoder().encodeToString(pair);
  }

  @Override
  public String toString() {
    return "Credentials[hidden]";
  }
}
