package com.example.demo;

import static com.example.demo.Support.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

final class ApiClient {
  static final class Budget {
    final long deadline;
    int calls, writes;

    Budget(Settings s) {
      deadline = System.nanoTime() + Duration.ofSeconds(s.number("timeoutSeconds")).toNanos();
    }

    Duration remaining() {
      long n = deadline - System.nanoTime();
      if (n <= 0) throw err("LIMIT", "Elapsed-time budget exhausted");
      return Duration.ofNanos(n);
    }
  }

  final Settings settings;
  final HttpClient http =
      HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

  ApiClient(Settings settings) {
    this.settings = settings;
  }

  static String validateBase(String value) {
    URI uri;
    try {
      uri = URI.create(value);
    } catch (Exception e) {
      throw err("INVALID_SETTING", "Invalid Plane base URL");
    }
    if (uri.getHost() == null
        || uri.getUserInfo() != null
        || uri.getRawQuery() != null
        || uri.getRawFragment() != null
        || !("https".equals(uri.getScheme())
            || ("http".equals(uri.getScheme())
                && Set.of("localhost", "127.0.0.1", "[::1]").contains(uri.getHost()))))
      throw err("INVALID_SETTING", "Use HTTPS (HTTP is allowed only for loopback tests)");
    return uri.toString().replaceAll("/+$", "");
  }

  String base() {
    return validateBase(settings.text("baseUrl"));
  }

  static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  static String query(JsonNode filters) {
    StringJoiner out = new StringJoiner("&");
    filters
        .fields()
        .forEachRemaining(
            e -> {
              if (!e.getValue().isValueNode())
                throw err("INVALID_INPUT", "Filter values must be scalar");
              out.add(encode(e.getKey()) + "=" + encode(e.getValue().asText()));
            });
    return out.length() == 0 ? "" : "?" + out;
  }

  JsonNode send(String method, String path, JsonNode body, Budget budget) {
    boolean read = method.equals("GET");
    if (settings.token().isBlank())
      throw err("AUTH_REQUIRED", "Set the token environment variable " + settings.text("tokenEnv"));
    if (!settings.token().matches("[!-~]+"))
      throw err("INVALID_TOKEN", "Token contains invalid characters");
    for (int attempt = 0; ; attempt++) {
      if (budget.calls >= settings.number("maxCalls"))
        throw err("LIMIT", "HTTP call budget exhausted");
      Duration remaining = budget.remaining();
      HttpRequest.Builder builder =
          HttpRequest.newBuilder(URI.create(base() + path))
              .timeout(remaining)
              .header("Accept", "application/json");
      if (settings.text("auth").equals("bearer"))
        builder.header("Authorization", "Bearer " + settings.token());
      else builder.header("X-API-Key", settings.token());
      if (body != null) builder.header("Content-Type", "application/json");
      HttpRequest req =
          builder
              .method(
                  method,
                  body == null
                      ? HttpRequest.BodyPublishers.noBody()
                      : HttpRequest.BodyPublishers.ofString(body.toString()))
              .build();
      budget.calls++;
      try {
        HttpResponse<String> response = response(req, budget);
        int status = response.statusCode();
        if (read
            && attempt == 0
            && (status == 429 || status == 502 || status == 503 || status == 504)) {
          String retry = response.headers().firstValue("Retry-After").orElse("1");
          long millis;
          try {
            millis = Math.multiplyExact(Long.parseLong(retry), 1000);
          } catch (Exception e) {
            try {
              millis =
                  Duration.between(
                          Instant.now(),
                          ZonedDateTime.parse(
                                  retry, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                              .toInstant())
                      .toMillis();
            } catch (Exception invalid) {
              millis = Long.MAX_VALUE;
            }
          }
          millis = Math.max(0, millis);
          if (millis <= 2000
              && millis < budget.remaining().toMillis()
              && budget.calls < settings.number("maxCalls")) {
            Thread.sleep(millis);
            continue;
          }
        }
        if (status < 200 || status >= 300)
          throw err(
              !read && status >= 500 ? "UNKNOWN_WRITE" : "HTTP_" + status,
              "Plane returned HTTP " + status);
        if (response.body().isBlank()) return NullNode.instance;
        JsonNode parsed = JSON.readTree(response.body());
        return parsed == null ? NullNode.instance : parsed;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw err(read ? "CANCELLED" : "UNKNOWN_WRITE", "Request interrupted");
      } catch (TimeoutException e) {
        throw err(read ? "LIMIT" : "UNKNOWN_WRITE", "Request timed out");
      } catch (java.io.IOException | ExecutionException e) {
        throw err(
            read ? "TRANSPORT" : "UNKNOWN_WRITE",
            "Request failed or response could not be decoded");
      }
    }
  }

  private HttpResponse<String> response(HttpRequest request, Budget budget)
      throws InterruptedException, ExecutionException, TimeoutException {
    long remaining = budget.remaining().toNanos();
    CompletableFuture<HttpResponse<String>> task =
        http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
    try {
      return task.get(remaining, TimeUnit.NANOSECONDS);
    } catch (InterruptedException | TimeoutException e) {
      task.cancel(true);
      throw e;
    }
  }

  ObjectNode list(String path, ObjectNode filters, Budget budget) {
    ArrayNode results = JSON.createArrayNode();
    ObjectNode params = filters.deepCopy();
    boolean v2 = settings.text("apiVersion").equals("v2");
    if (v2 && !params.has("cursor")) params.put("paginate", "cursor");
    boolean more = true;
    String cursor = "";
    int pages = 0;
    while (more && pages < settings.number("maxPages")) {
      JsonNode result = send("GET", path + query(params), null, budget);
      pages++;
      JsonNode items =
          result.isArray()
              ? result
              : result.has("data") ? result.path("data") : result.path("results");
      if (!items.isArray()) throw err("BAD_RESPONSE", "Expected a collection response");
      items.forEach(results::add);
      cursor = result.path("next_cursor").asText("");
      more = result.path(v2 ? "has_more" : "next_page_results").asBoolean(!cursor.isEmpty());
      if (more && (cursor.isEmpty() || cursor.equals(params.path("cursor").asText())))
        throw err("BAD_RESPONSE", "Missing or repeated continuation cursor");
      if (more) {
        params.remove("paginate");
        params.put("cursor", cursor);
      }
    }
    ObjectNode out = obj().put("pages", pages).put("truncated", more);
    if (more && !cursor.isEmpty()) out.put("nextCursor", cursor);
    return out.set("results", results);
  }
}
