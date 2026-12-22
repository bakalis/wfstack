package com.bakalis.wfstack.util;

import java.net.URI;

public final class Urls {
  private Urls() {}

  public static boolean isLoopback(URI uri) {
    String host = uri.getHost();
    return host != null
        && (host.equalsIgnoreCase("localhost") || host.equals("127.0.0.1") || host.equals("[::1]"));
  }

  /** True when anything sent to this address could be read on the network. */
  public static boolean isUnencrypted(URI uri) {
    return "http".equalsIgnoreCase(uri.getScheme()) && !isLoopback(uri);
  }

  public static boolean sameServer(URI a, URI b) {
    return a.getScheme().equalsIgnoreCase(b.getScheme())
        && a.getHost().equalsIgnoreCase(b.getHost())
        && a.getPort() == b.getPort();
  }

  /** Null when the address can be used as a repository, else what is wrong with it. */
  public static String repositoryProblem(String url) {
    URI uri;
    try {
      uri = URI.create(url);
    } catch (IllegalArgumentException e) {
      return "is not a valid URL";
    }
    boolean http =
        "http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme());
    if (!http || uri.getHost() == null) {
      return "must be an absolute http or https URL";
    }
    return uri.getUserInfo() == null ? null : "must not contain a user or password";
  }
}
