package com.bakalis.wfstack.plan;

/** The nginx container that gives all services one address. */
public record ProxyPlan(int port, String image) {
  /** Of its container, and for the logs command. */
  public static final String NAME = "proxy";

  /** Requests for this path and everything below it go to the container. */
  public record Route(String path, String container, String service) {}

  public String url(String path) {
    return "http://localhost:" + port + path;
  }
}
