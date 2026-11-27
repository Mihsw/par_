package com.example.demo;

import static com.example.demo.Support.*;
import static java.nio.file.StandardOpenOption.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;

final class Recovery {
  private final Settings settings;
  private final Path dir;
  private final Map<String, ObjectNode> session = new LinkedHashMap<>();

  Recovery(Settings s) {
    settings = s;
    dir = s.home.resolve("recovery").resolve(s.profile);
  }

  interface Action<T> {
    T run() throws IOException;
  }

  private static final Object LOCK = new Object();

  private <T> T locked(Action<T> action) {
    synchronized (LOCK) {
      try {
        directory(dir);
        try (FileChannel file = FileChannel.open(dir.resolve(".lock"), CREATE, WRITE);
            FileLock lock = file.lock()) {
          return action.run();
        }
      } catch (IOException e) {
        throw err("STORAGE_ERROR", "Could not access recovery storage");
      }
    }
  }

  private Path path(String id) {
    return dir.resolve(name(id) + ".json");
  }

  private boolean unresolved(JsonNode n) {
    return Set.of("pending", "unknown").contains(n.path("status").asText());
  }

  private List<ObjectNode> records() throws IOException {
    List<ObjectNode> out = new ArrayList<>();
    try (DirectoryStream<Path> files = Files.newDirectoryStream(dir, "*.json")) {
      for (Path file : files) out.add(read(file));
    }
    out.sort(Comparator.comparing(n -> n.path("createdAt").asText()));
    return out;
  }

  private void prune(ObjectNode incoming) throws IOException {
    long bytes = incoming == null ? 0 : JSON.writeValueAsBytes(incoming).length;
    int count = incoming == null ? 0 : 1;
    List<ObjectNode> eligible = new ArrayList<>();
    Instant now = Instant.now();
    for (ObjectNode n : records()) {
      if (n.path("pinned").asBoolean()
          || (incoming != null && n.path("id").equals(incoming.path("id")))) continue;
      Instant created = Instant.parse(n.path("createdAt").asText());
      String date = settings.text("expiresAt");
      int ttl = settings.number("ttlHours");
      boolean expired =
          (!date.isEmpty() && !now.isBefore(Instant.parse(date)))
              || (ttl > 0 && !now.isBefore(created.plus(Duration.ofHours(ttl))));
      if (expired && !unresolved(n)) {
        Files.delete(path(n.path("id").asText()));
        continue;
      }
      bytes += Files.size(path(n.path("id").asText()));
      count++;
      if (!unresolved(n)) eligible.add(n);
    }
    for (ObjectNode n : eligible) {
      if (count <= settings.number("diskCount") && bytes <= settings.number("diskBytes")) break;
      Path p = path(n.path("id").asText());
      bytes -= Files.size(p);
      count--;
      Files.delete(p);
    }
    if (incoming != null
        && (count > settings.number("diskCount") || bytes > settings.number("diskBytes")))
      throw err("RECOVERY_LIMIT", "Recovery quota exhausted; inspect or purge old records");
  }

  String begin(ObjectNode record) {
    String mode = settings.text("recovery");
    if (mode.equals("off")) return null;
    String id = UUID.randomUUID().toString();
    record.put("id", id).put("createdAt", Instant.now().toString()).put("status", "pending");
    if (mode.equals("session")) {
      while (session.size() >= settings.number("sessionCount")) {
        String candidate =
            session.entrySet().stream()
                .filter(e -> !unresolved(e.getValue()))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElseThrow(() -> err("RECOVERY_LIMIT", "Session recovery quota exhausted"));
        session.remove(candidate);
      }
      session.put(id, record.deepCopy());
    } else
      locked(
          () -> {
            if (JSON.writeValueAsBytes(record).length > settings.number("diskBytes")
                || settings.number("diskCount") == 0)
              throw err("RECOVERY_LIMIT", "Snapshot exceeds recovery quota");
            prune(record);
            write(path(id), record);
            return null;
          });
    return id;
  }

  void finish(String id, String status, JsonNode after) {
    if (id == null) return;
    if (session.containsKey(id)) {
      ObjectNode n = session.get(id);
      n.put("status", status).set("after", after);
      return;
    }
    locked(
        () -> {
          ObjectNode n = read(path(id));
          n.put("status", status).set("after", after);
          prune(n);
          write(path(id), n);
          return null;
        });
  }

  private ObjectNode disk(String id) throws IOException {
    Path p = path(id);
    if (!Files.exists(p)) throw err("NOT_FOUND", "Recovery record not found");
    return read(p);
  }

  ObjectNode get(String id) {
    name(id);
    if (session.containsKey(id)) return session.get(id).deepCopy();
    return locked(
        () -> {
          prune(null);
          return disk(id);
        });
  }

  ArrayNode list() {
    return locked(
        () -> {
          prune(null);
          ArrayNode out = JSON.createArrayNode();
          List<ObjectNode> all = records();
          all.addAll(session.values());
          for (ObjectNode n : all) {
            ObjectNode item = n.deepCopy();
            item.remove(List.of("before", "after"));
            out.add(item);
          }
          return out;
        });
  }

  void purge(String id) {
    name(id);
    if (session.containsKey(id)) {
      if (session.get(id).path("status").asText().equals("pending"))
        throw err("PENDING", "Cannot purge a pending session record");
      session.remove(id);
      return;
    }
    locked(
        () -> {
          ObjectNode n = disk(id);
          if (n.path("status").asText().equals("pending")
              && Instant.parse(n.path("createdAt").asText())
                  .plus(Duration.ofHours(1))
                  .isAfter(Instant.now()))
            throw err("PENDING", "Pending records can only be purged after one hour");
          Files.delete(path(id));
          return null;
        });
  }

  void pin(String id) {
    name(id);
    locked(
        () -> {
          prune(null);
          ObjectNode n = session.containsKey(id) ? session.get(id).deepCopy() : disk(id);
          if (n.path("pinned").asBoolean()) return null;
          if (unresolved(n)) throw err("PENDING", "Only finalized records can be pinned");
          n.put("pinned", true);
          long bytes = JSON.writeValueAsBytes(n).length;
          int count = 1;
          for (ObjectNode other : records())
            if (other.path("pinned").asBoolean()) {
              count++;
              bytes += Files.size(path(other.path("id").asText()));
            }
          if (count > settings.number("pinCount") || bytes > settings.number("pinBytes"))
            throw err("RECOVERY_LIMIT", "Pinned recovery quota exhausted");
          write(path(id), n);
          session.remove(id);
          return null;
        });
  }
}
