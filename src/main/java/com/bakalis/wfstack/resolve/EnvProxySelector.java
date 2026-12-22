package com.bakalis.wfstack.resolve;

import com.bakalis.wfstack.util.Urls;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Java's own proxy settings first, then the HTTPS_PROXY, HTTP_PROXY and NO_PROXY variables. */
final class EnvProxySelector extends ProxySelector {
  private final Map<String, String> shell;
  private final ProxySelector javaSettings;

  EnvProxySelector(Map<String, String> shell, ProxySelector javaSettings) {
    this.shell = shell;
    this.javaSettings = javaSettings;
  }

  @Override
  public List<Proxy> select(URI uri) {
    List<Proxy> fromJava = javaSettings == null ? List.of() : javaSettings.select(uri);
    if (fromJava.stream().anyMatch(proxy -> proxy.type() != Proxy.Type.DIRECT)) {
      return fromJava;
    }
    String proxy = variable(uri.getScheme().toLowerCase(Locale.ROOT) + "_proxy");
    if (proxy == null || proxy.isBlank() || Urls.isLoopback(uri) || isExcluded(uri.getHost())) {
      return List.of(Proxy.NO_PROXY);
    }
    URI address = URI.create(proxy.contains("://") ? proxy : "http://" + proxy);
    int port = address.getPort() == -1 ? 80 : address.getPort();
    return List.of(
        new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(address.getHost(), port)));
  }

  private boolean isExcluded(String host) {
    String excluded = variable("no_proxy");
    if (excluded != null) {
      for (String entry : excluded.split(",")) {
        String domain = entry.strip().replaceFirst("^\\*?\\.", "");
        if (domain.equals("*")
            || (!domain.isEmpty() && (host.equals(domain) || host.endsWith("." + domain)))) {
          return true;
        }
      }
    }
    return false;
  }

  private String variable(String lowerCase) {
    String value = shell.get(lowerCase);
    return value != null ? value : shell.get(lowerCase.toUpperCase(Locale.ROOT));
  }

  @Override
  public void connectFailed(URI uri, SocketAddress address, IOException e) {}
}
