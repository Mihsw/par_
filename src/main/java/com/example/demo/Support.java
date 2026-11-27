package com.example.demo;

import static java.nio.file.StandardOpenOption.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

final class Support {
  static final ObjectMapper JSON =
      new ObjectMapper()
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

  static ObjectNode obj() {
    return JSON.createObjectNode();
  }

  static ObjectNode object(JsonNode n) {
    if (!(n instanceof ObjectNode)) throw err("INVALID_INPUT", "Expected a JSON object");
    return (ObjectNode) n;
  }

  static Failure err(String code, String message) {
    return new Failure(code, message);
  }

  static final class Failure extends RuntimeException {
    final String code;

    Failure(String code, String message) {
      super(message);
      this.code = code;
    }

    ObjectNode json() {
      return obj().put("ok", false).put("code", code).put("message", getMessage());
    }
  }

  static ObjectNode read(Path path) throws IOException {
    return object(JSON.readTree(path.toFile()));
  }

  static void directory(Path path) throws IOException {
    if (path.getFileSystem().supportedFileAttributeViews().contains("posix"))
      Files.createDirectories(
          path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    else Files.createDirectories(path);
  }

  static void write(Path path, JsonNode value) throws IOException {
    directory(path.getParent());
    Path tmp = Files.createTempFile(path.getParent(), ".pending-", ".tmp");
    try {
      if (tmp.getFileSystem().supportedFileAttributeViews().contains("posix"))
        Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
      Files.write(tmp, JSON.writeValueAsBytes(value), TRUNCATE_EXISTING);
      try (FileChannel ch = FileChannel.open(tmp, WRITE)) {
        ch.force(true);
      }
      Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(tmp);
    }
  }

  static String name(String value) {
    if (!value.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}"))
      throw err("INVALID_INPUT", "Invalid resource, profile, or function identifier");
    return value;
  }
}
