package com.bakalis.wfstack.resolve;

import com.bakalis.wfstack.util.Console;
import com.bakalis.wfstack.util.Urls;
import com.bakalis.wfstack.util.WfstackException;
import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandler;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.HttpResponse.BodySubscribers;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** All HTTP of the tool. */
final class NexusClient {
  private static final Duration TIMEOUT = Duration.ofSeconds(30);
  private static final int MAX_REDIRECTS = 5;

  private final List<Repository> repositories;
  private final Console console;
  private final HttpClient http;

  NexusClient(List<Repository> repositories, Map<String, String> shell, Console console) {
    this.repositories = List.copyOf(repositories);
    this.console = console;
    this.http =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(TIMEOUT)
            // Redirects are followed in send(), which decides where the credentials may go.
            .followRedirects(HttpClient.Redirect.NEVER)
            .proxy(new EnvProxySelector(shell, ProxySelector.getDefault()))
            .build();
  }

  /** The URLs, in the order to ask them. */
  List<String> repositories() {
    return repositories.stream().map(Repository::url).toList();
  }

  /** Content of a small file, or empty when the repository answers 404. */
  Optional<byte[]> fetch(String repository, String path) {
    return send(repository, path, BodyHandlers.ofByteArray());
  }

  /** Downloads to the target file. Returns false when the repository answers 404. */
  boolean download(String repository, String path, Path target) {
    BodyHandler<Path> toFile =
        info ->
            info.statusCode() == 200
                ? BodySubscribers.ofFile(target)
                : BodySubscribers.replacing(target);
    return send(repository, path, toFile).isPresent();
  }

  private <T> Optional<T> send(String repository, String path, BodyHandler<T> bodyHandler) {
    Credentials credentials =
        repositories.stream()
            .filter(r -> r.url().equals(repository))
            .findFirst()
            .map(Repository::credentials)
            .orElse(null);
    URI origin = URI.create(repository + path);
    URI uri = origin;
    for (int redirects = 0; redirects <= MAX_REDIRECTS; redirects++) {
      HttpResponse<T> response =
          sendOnce(uri, Urls.sameServer(origin, uri) ? credentials : null, bodyHandler);
      int status = response.statusCode();
      if (status == 200) {
        return Optional.of(response.body());
      }
      if (status == 404) {
        return Optional.empty();
      }
      var location = response.headers().firstValue("Location");
      if (status < 300 || status >= 400 || location.isEmpty()) {
        throw new WfstackException(describe(status, uri));
      }
      URI next = uri.resolve(location.get());
      if ("https".equals(uri.getScheme()) && !"https".equals(next.getScheme())) {
        throw new WfstackException(uri + " redirects from https to " + next.getScheme());
      }
      uri = next;
    }
    throw new WfstackException("Too many redirects for " + origin);
  }

  private <T> HttpResponse<T> sendOnce(
      URI uri, Credentials credentials, BodyHandler<T> bodyHandler) {
    var request = HttpRequest.newBuilder(uri).timeout(TIMEOUT);
    if (credentials != null) {
      request.header("Authorization", credentials.basicAuth());
    }
    try {
      HttpResponse<T> response = http.send(request.build(), bodyHandler);
      // Redirect targets can carry a signature in the query, so it is not printed.
      console.verbose("GET " + withoutQuery(uri) + " -> " + response.statusCode());
      return response;
    } catch (IOException e) {
      String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
      throw new WfstackException("Cannot reach " + withoutQuery(uri) + ": " + reason, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new WfstackException("Interrupted while reading " + withoutQuery(uri), e);
    }
  }

  private static String describe(int status, URI uri) {
    String hint = status == 401 || status == 403 ? "; check nexus.credentials" : "";
    return "HTTP " + status + " from " + withoutQuery(uri) + hint;
  }

  private static String withoutQuery(URI uri) {
    return uri.toString().replaceFirst("\\?.*$", "");
  }
}
