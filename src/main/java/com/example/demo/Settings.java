package com.example.demo;

import static com.example.demo.Support.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;

public final class Settings {
  public final Path home;
  public final String profile;
  private final ObjectNode values;
  private final Map<String, String> env;
  private static final ObjectNode DEFAULTS =
      obj()
          .put("baseUrl", "https://api.plane.so")
          .put("workspace", "")
          .put("project", "")
          .put("apiVersion", "v2")
          .put("auth", "api-key")
          .put("tokenEnv", "PLANE_API_TOKEN")
          .put("writeEnabled", false)
          .put("deleteEnabled", false)
          .put("maxSteps", 25)
          .put("maxWrites", 5)
          .put("maxCalls", 50)
          .put("maxPages", 3)
          .put("timeoutSeconds", 30)
          .put("logging", "metadata")
          .put("recovery", "disk")
          .put("sessionCount", 10)
          .put("diskCount", 100)
          .put("diskBytes", 10485760)
          .put("ttlHours", 168)
          .put("expiresAt", "")
          .put("pinCount", 25)
          .put("pinBytes", 10485760);

  public Settings(Path home, String profile, Map<String, String> env) throws IOException {
    this.home = home.toAbsolutePath();
    this.profile = name(profile);
    this.env = Map.copyOf(env);
    values = DEFAULTS.deepCopy();
    if (Files.exists(file()))
      read(file())
          .fields()
          .forEachRemaining(
              e -> {
                validate(e.getKey(), e.getValue());
                values.set(e.getKey(), e.getValue());
              });
    Map.of(
            "PLANE_BASE_URL",
            "baseUrl",
            "PLANE_WORKSPACE",
            "workspace",
            "PLANE_PROJECT",
            "project",
            "PLANE_API_VERSION",
            "apiVersion")
        .forEach(
            (k, v) -> {
              if (env.containsKey(k)) {
                TextNode value = TextNode.valueOf(env.get(k));
                validate(v, value);
                values.set(v, value);
              }
            });
  }

  private Path file() {
    return home.resolve("profiles").resolve(profile + ".json");
  }

  public ObjectNode show() {
    return values.deepCopy();
  }

  public String text(String key) {
    return values.path(key).asText();
  }

  public int number(String key) {
    return values.path(key).asInt();
  }

  public boolean flag(String key) {
    return values.path(key).asBoolean();
  }

  String token() {
    return env.getOrDefault(text("tokenEnv"), "");
  }

  public void set(String key, String raw) throws IOException {
    JsonNode expected = DEFAULTS.get(key);
    if (expected == null)
      throw err("INVALID_SETTING", "Unknown setting; secrets are not stored here");
    JsonNode val = expected.isTextual() ? TextNode.valueOf(raw) : JSON.readTree(raw);
    validate(key, val);
    ObjectNode saved = Files.exists(file()) ? read(file()) : obj();
    saved.set(key, val);
    write(file(), saved);
    String override =
        Map.of(
                "baseUrl",
                "PLANE_BASE_URL",
                "workspace",
                "PLANE_WORKSPACE",
                "project",
                "PLANE_PROJECT",
                "apiVersion",
                "PLANE_API_VERSION")
            .get(key);
    if (override == null || !env.containsKey(override)) values.set(key, val);
  }

  private static void validate(String key, JsonNode val) {
    JsonNode expected = DEFAULTS.get(key);
    if (expected == null
        || val == null
        || expected.getNodeType() != val.getNodeType()
        || (val.isNumber()
            && (!val.isIntegralNumber() || !val.canConvertToInt() || val.asInt() < 0)))
      throw err("INVALID_SETTING", "Invalid value for " + key);
    String s = val.asText();
    if (key.equals("baseUrl")) ApiClient.validateBase(s);
    if (Set.of("project", "workspace").contains(key) && !s.isEmpty()) name(s);
    if ((key.equals("apiVersion") && !Set.of("v1", "v2").contains(s))
        || (key.equals("auth") && !Set.of("api-key", "bearer").contains(s))
        || (key.equals("logging") && !Set.of("off", "metadata", "detail").contains(s))
        || (key.equals("recovery") && !Set.of("off", "session", "disk").contains(s))
        || (key.equals("tokenEnv") && !s.matches("[A-Za-z_][A-Za-z0-9_]*")))
      throw err("INVALID_SETTING", "Invalid value for " + key);
    if (key.equals("expiresAt") && !s.isEmpty())
      try {
        Instant.parse(s);
      } catch (RuntimeException e) {
        throw err("INVALID_SETTING", "expiresAt requires an ISO-8601 instant");
      }
  }
}
