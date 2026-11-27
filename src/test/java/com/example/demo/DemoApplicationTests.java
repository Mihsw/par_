package com.example.demo;

import static com.example.demo.Support.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class DemoApplicationTests {
  @TempDir Path home;
  HttpServer server;
  Map<String, String> env;
  Settings settings;
  CommandEngine engine;
  AtomicInteger calls = new AtomicInteger(), writes = new AtomicInteger();
  ObjectNode item;
  boolean truncateWrite, failCollection;

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", this::serve);
    server.start();
    env =
        Map.of(
            "PLANE_CLI_HOME",
            home.toString(),
            "PLANE_BASE_URL",
            "http://127.0.0.1:" + server.getAddress().getPort(),
            "PLANE_WORKSPACE",
            "example",
            "PLANE_PROJECT",
            "proj",
            "PLANE_API_TOKEN",
            "mock-secret");
    settings = new Settings(home, "default", env);
    engine = new CommandEngine(settings);
    item =
        obj()
            .put("id", "item-1")
            .put("name", "Before")
            .put("updated_at", "version-0")
            .put("priority", "medium")
            .put("description_html", "<p>Initial</p>")
            .put("state_id", "open");
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  void serve(HttpExchange x) throws IOException {
    calls.incrementAndGet();
    String path = x.getRequestURI().getPath(), method = x.getRequestMethod();
    if (!"mock-secret".equals(x.getRequestHeaders().getFirst("X-API-Key"))) {
      respond(x, 401, obj());
      return;
    }
    String work = "/api/v2/workspaces/example/projects/proj/work-items/";
    if (path.equals("/api/v2/workspaces/example/projects/")) {
      respond(x, 200, obj().put("has_more", false).set("results", JSON.createArrayNode()));
      return;
    }
    if (path.equals(work) && method.equals("GET")) {
      if (failCollection) {
        respond(x, 400, obj());
        return;
      }
      boolean second =
          x.getRequestURI().getQuery() != null
              && x.getRequestURI().getQuery().contains("cursor=page2");
      respond(
          x,
          200,
          obj()
              .put("has_more", !second)
              .put("next_cursor", second ? "" : "page2")
              .set("data", JSON.createArrayNode().add(item)));
      return;
    }
    if (path.equals(work + "BAD-99/")) {
      respond(x, 404, obj());
      return;
    }
    if ((path.equals(work + "item-1/") || path.equals(work + "APP-12/")) && method.equals("GET")) {
      respond(x, 200, item);
      return;
    }
    boolean create = method.equals("POST") && path.equals(work),
        patch = method.equals("PATCH") && path.equals(work + "item-1/"),
        delete = method.equals("DELETE") && path.equals(work + "item-1/");
    if (create || patch || delete) {
      writes.incrementAndGet();
      if (delete) {
        x.sendResponseHeaders(204, -1);
        x.close();
        return;
      }
      ObjectNode change = object(JSON.readTree(x.getRequestBody()));
      item.setAll(change);
      item.put("updated_at", "version-" + writes.get());
      if (truncateWrite) {
        respond(x, 503, obj());
        return;
      }
      respond(x, create ? 201 : 200, item);
      return;
    }
    respond(x, 404, obj());
  }

  static void respond(HttpExchange x, int status, JsonNode data) throws IOException {
    byte[] bytes = data.toString().getBytes(StandardCharsets.UTF_8);
    x.getResponseHeaders().set("Content-Type", "application/json");
    x.sendResponseHeaders(status, bytes.length);
    try (OutputStream stream = x.getResponseBody()) {
      stream.write(bytes);
    }
  }

  ObjectNode batch(String text, boolean apply) throws Exception {
    return engine.execute(BatchParser.batch(text, InputStream.nullInputStream(), false), apply);
  }

  @Test
  void cliMachineModeReportsMissingWithoutHttp() throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
    int code =
        DemoApplication.run(
            new String[] {"--json", "--non-interactive", "c", "work-item"},
            env,
            InputStream.nullInputStream(),
            new PrintStream(out),
            new PrintStream(err),
            null);
    assertEquals(2, code);
    JsonNode n = JSON.readTree(out.toString());
    assertEquals("INPUT_REQUIRED", n.path("code").asText());
    assertEquals("name", n.at("/missing/0/name").asText());
    assertEquals(0, calls.get());
    assertEquals(0, err.size());
  }

  @Test
  void commandDiscoveryPublishesAliases() {
    assertDoesNotThrow(
        () ->
            assertTrue(engine.commands().path("commands").findValuesAsText("alias").contains("u")));
  }

  @Test
  void mixesAliasesAndFollowsSafeCursor() throws Exception {
    JsonNode n = batch("g work-item id=APP-12 && list work-items search='a; b && c'", false);
    assertTrue(n.path("ok").asBoolean(), n.toString());
    assertEquals(2, n.at("/steps/1/data/pages").asInt());
    assertEquals(3, calls.get());
  }

  @Test
  void conditionalAndIndependentSteps() throws Exception {
    JsonNode n = batch("g work-item id=BAD-99 && get work-item id=APP-12; l projects", false);
    assertEquals("HTTP_404", n.at("/steps/0/code").asText());
    assertEquals("SKIPPED", n.at("/steps/1/code").asText());
    assertEquals("OK", n.at("/steps/2/code").asText());
    assertEquals(2, calls.get());
  }

  @Test
  void preflightDisablesWritesAndDryRunUsesNoHttp() throws Exception {
    assertEquals(
        "READ_ONLY",
        batch("g work-item id=APP-12; u work-item id=APP-12 name=After", true)
            .path("code")
            .asText());
    settings.set("writeEnabled", "true");
    assertEquals(
        "INPUT_REQUIRED",
        batch("u work-item id=APP-12 name=After; c work-item", true).path("code").asText());
    assertEquals(
        "PLANNED",
        engine
            .plan(
                BatchParser.batch(
                    "u work-item id=APP-12 name=After", InputStream.nullInputStream(), false))
            .path("code")
            .asText());
    assertEquals(0, calls.get());
  }

  @Test
  void typedFunctionAndStructuredResultReference() throws Exception {
    write(
        home.resolve("functions/rename.json"),
        JSON.readTree(
            "{\"schemaVersion\":1,\"name\":\"rename\",\"alias\":\"x\",\"inputs\":{\"newTitle\":{\"type\":\"string\"}},\"steps\":[{\"command\":\"u\",\"resource\":\"work-item\",\"args\":{\"id\":\"APP-12\",\"name\":\"${newTitle}\"}}]}"));
    settings.set("writeEnabled", "true");
    assertEquals("INPUT_REQUIRED", batch("x", true).path("code").asText());
    ArrayNode request =
        (ArrayNode)
            JSON.readTree(
                "[{\"command\":\"x\",\"args\":{\"newTitle\":\"Literal ;"
                    + " delete\"},\"as\":\"changed\"},{\"command\":\"g\",\"resource\":\"work-item\",\"onSuccess\":true,\"args\":{\"id\":{\"$ref\":\"changed/result/id\"}}}]");
    JsonNode n = engine.execute(request, true);
    assertTrue(n.path("ok").asBoolean(), n.toString());
    assertEquals("Literal ; delete", n.at("/steps/1/data/name").asText());
    assertEquals(1, writes.get());
  }

  @Test
  void storesBeforeUndoAndRefusesConflict() throws Exception {
    settings.set("writeEnabled", "true");
    JsonNode n = batch("u work-item id=APP-12 name=After", true);
    assertTrue(n.path("ok").asBoolean(), n.toString());
    String id = n.at("/steps/0/data/recoveryId").asText();
    assertEquals(
        "Before", new CommandEngine(settings).history("show", id).at("/before/name").asText());
    String version = item.path("updated_at").asText();
    item.put("updated_at", "someone-else");
    assertEquals("UNDO_CONFLICT", batch("z " + id, true).at("/steps/0/code").asText());
    assertEquals(1, writes.get());
    item.put("updated_at", version);
    assertTrue(batch("undo " + id, true).path("ok").asBoolean());
    assertEquals("Before", item.path("name").asText());
    engine.history("pin", id);
    settings.set("diskCount", "0");
    assertEquals(1, engine.history("list", "").size());
    engine.history("purge", id);
    assertEquals(0, engine.history("list", "").size());
  }

  @Test
  void quotaFailsBeforeWritingAndLogOmitsSecrets() throws Exception {
    settings.set("writeEnabled", "true");
    settings.set("diskBytes", "1");
    settings.set("logging", "detail");
    JsonNode n = batch("update work-item id=APP-12 name=private-title", true);
    assertEquals("RECOVERY_LIMIT", n.at("/steps/0/code").asText());
    assertEquals(0, writes.get());
    String log = engine.history("logs", "").toString();
    assertTrue(log.contains("update"));
    assertFalse(log.contains("private-title") || log.contains("mock-secret"));
  }

  @Test
  void unknownMutationIsNotRetriedAndHaltsBatch() throws Exception {
    settings.set("writeEnabled", "true");
    truncateWrite = true;
    JsonNode n = batch("u work-item id=APP-12 name=After; l projects", true);
    assertEquals("UNKNOWN_WRITE", n.at("/steps/0/code").asText());
    assertEquals("SKIPPED", n.at("/steps/1/code").asText());
    assertEquals(1, writes.get());
    assertEquals("unknown", engine.history("list", "").at("/0/status").asText());
  }

  @Test
  void httpLimitAppliesAcrossPaginationAndBatch() throws Exception {
    settings.set("maxCalls", "1");
    JsonNode n = batch("list work-items; l projects", false);
    assertEquals("LIMIT", n.at("/steps/0/code").asText());
    assertEquals("SKIPPED", n.at("/steps/1/code").asText());
    assertEquals(1, calls.get());
  }

  @Test
  void deleteExplicitlyGated() throws Exception {
    settings.set("writeEnabled", "true");
    assertEquals("DELETE_DISABLED", batch("d work-item id=APP-12", true).path("code").asText());
    settings.set("deleteEnabled", "true");
    JsonNode n =
        engine.execute(
            BatchParser.batch("d work-item id=APP-12", InputStream.nullInputStream(), false),
            true,
            true,
            false);
    assertTrue(n.path("ok").asBoolean(), n.toString());
    assertEquals(1, writes.get());
    assertEquals(
        "UNDO_UNAVAILABLE",
        batch("z " + n.at("/steps/0/data/recoveryId").asText(), true).at("/steps/0/code").asText());
  }

  @Test
  void missingGetIdentifierIsAnInputRequest() throws Exception {
    JsonNode result = batch("g work-item", false);
    assertEquals("INPUT_REQUIRED", result.path("code").asText());
    assertEquals("id", result.at("/missing/0/name").asText());
    assertEquals(0, calls.get());
  }

  @Test
  void createUndoRequiresDeleteApprovalAndUsesReturnedId() throws Exception {
    settings.set("writeEnabled", "true");
    settings.set("deleteEnabled", "true");
    JsonNode result = batch("c work-item name=Created", true);
    assertTrue(result.path("ok").asBoolean(), result.toString());
    String id = result.at("/steps/0/data/recoveryId").asText();
    assertEquals("DELETE_DISABLED", batch("z " + id, true).at("/steps/0/code").asText());
    JsonNode undo =
        engine.execute(
            BatchParser.batch("z " + id, InputStream.nullInputStream(), false), true, true, false);
    assertTrue(undo.path("ok").asBoolean(), undo.toString());
    assertEquals(2, writes.get());
  }

  @Test
  void sessionRecordsCanBePinnedAndExpiredDiskRecordsPrune() throws Exception {
    settings.set("writeEnabled", "true");
    settings.set("recovery", "session");
    String session =
        batch("u work-item id=APP-12 name=Session", true).at("/steps/0/data/recoveryId").asText();
    assertEquals(0, new CommandEngine(settings).history("list", "").size());
    engine.history("pin", session);
    settings.set("recovery", "disk");
    batch("u work-item id=APP-12 name=Disk", true);
    assertEquals(2, engine.history("list", "").size());
    settings.set("expiresAt", "2000-01-01T00:00:00Z");
    JsonNode remaining = new CommandEngine(settings).history("list", "");
    assertEquals(1, remaining.size());
    assertEquals(session, remaining.at("/0/id").asText());
  }

  @Test
  void truncatedListAdvertisesCursorForResume() throws Exception {
    settings.set("maxPages", "1");
    JsonNode page = batch("l work-items", false).at("/steps/0/data");
    assertTrue(page.path("truncated").asBoolean());
    assertEquals("page2", page.path("nextCursor").asText());
    JsonNode last = batch("list work-items cursor=page2", false).at("/steps/0/data");
    assertFalse(last.path("truncated").asBoolean());
    assertEquals(2, calls.get());
  }
}
