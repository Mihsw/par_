package com.example.demo;

import static com.example.demo.Support.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.regex.*;

/** Shared terminal/automation engine. Each instance owns one recovery session. */
public final class CommandEngine {
  private static final Map<String, String> ALIASES =
      Map.ofEntries(
          Map.entry("l", "list"),
          Map.entry("g", "get"),
          Map.entry("c", "create"),
          Map.entry("u", "update"),
          Map.entry("d", "delete"),
          Map.entry("r", "run"),
          Map.entry("z", "undo"),
          Map.entry("h", "history"),
          Map.entry("s", "settings"),
          Map.entry("?", "help"));
  private static final Set<String> BUILTINS =
      Set.of(
          "list",
          "get",
          "create",
          "update",
          "delete",
          "run",
          "undo",
          "history",
          "settings",
          "help",
          "login",
          "commands",
          "function",
          "batch",
          "shell");
  private static final Set<String> DATA =
      Set.of("list", "get", "create", "update", "delete", "undo");
  private static final Pattern VARIABLE = Pattern.compile("\\$\\{([A-Za-z][A-Za-z0-9_-]*)}");
  private static final Pattern REF = Pattern.compile("([A-Za-z0-9][A-Za-z0-9_-]{0,127})(/.*)?");
  private final Settings settings;
  private final ApiClient api;
  private final Recovery recovery;

  public CommandEngine(Settings settings) {
    this.settings = settings;
    api = new ApiClient(settings);
    recovery = new Recovery(settings);
  }

  public static String canonical(String input) {
    return ALIASES.getOrDefault(input, input);
  }

  public ObjectNode plan(ArrayNode steps) {
    return execute(steps, false, false, true);
  }

  public ObjectNode execute(ArrayNode steps, boolean apply) {
    return execute(steps, apply, false, false);
  }

  public synchronized ObjectNode execute(
      ArrayNode steps, boolean apply, boolean allowDelete, boolean dryRun) {
    String invocation = UUID.randomUUID().toString();
    long start = System.nanoTime();
    ObjectNode out;
    try {
      out = executeBatch(steps, apply, allowDelete, dryRun);
    } catch (Failure e) {
      out = e.json();
    } catch (IOException e) {
      out = err("STORAGE_ERROR", "Unable to read local function definitions").json();
    }
    out.put("schemaVersion", 1).put("invocationId", invocation);
    appendLog(invocation, out, start);
    return out;
  }

  private static boolean writes(String command) {
    return Set.of("create", "update", "delete", "undo").contains(command);
  }

  private static boolean isRef(JsonNode n) {
    return n != null && n.isObject() && n.has("$ref");
  }

  private static boolean missing(JsonNode n) {
    return n.isMissingNode() || n.isNull() || (n.isTextual() && n.asText().isBlank());
  }

  private static String requiredText(JsonNode n, String key) {
    if (!n.isTextual() || n.asText().isBlank())
      throw err("INVALID_INPUT", key + " must be a nonempty string");
    return n.asText();
  }

  private static void only(ObjectNode node, Set<String> allowed) {
    node.fieldNames()
        .forEachRemaining(
            k -> {
              if (!allowed.contains(k)) throw err("INVALID_INPUT", "Unexpected field: " + k);
            });
  }

  private ObjectNode executeBatch(
      ArrayNode input, boolean apply, boolean allowDelete, boolean dryRun) throws IOException {
    if (input.isEmpty()) throw err("INVALID_INPUT", "Provide at least one step");
    if (input.size() > settings.number("maxSteps")) throw err("LIMIT", "Step budget exceeded");
    Map<String, ObjectNode> functions = functions();
    List<ObjectNode> steps = new ArrayList<>();
    List<Integer> origins = new ArrayList<>();
    Set<Integer> functionSteps = new HashSet<>();
    ArrayNode missing = JSON.createArrayNode();
    for (int i = 0; i < input.size(); i++) {
      int before = steps.size();
      expand(object(input.get(i)), functions, steps, missing, i);
      while (origins.size() < steps.size()) origins.add(i);
      if (steps.size() > before && !DATA.contains(command(object(input.get(i)))))
        for (int j = before; j < steps.size(); j++) functionSteps.add(j);
    }
    if (!missing.isEmpty())
      return err("INPUT_REQUIRED", "Supply the required inputs").json().set("missing", missing);
    Set<String> prior = new HashSet<>();
    int writeCount = 0;
    for (int i = 0; i < steps.size(); i++) {
      ObjectNode step = steps.get(i);
      String cmd = command(step);
      int priorMissing = missing.size();
      validate(step, origins.get(i), missing);
      if (functionSteps.contains(i))
        for (int j = priorMissing; j < missing.size(); j++)
          object(missing.get(j)).put("functionStep", i);
      validateRefs(step, prior);
      String label = step.path("as").asText("");
      if (!label.isEmpty() && !prior.add(name(label)))
        throw err("INVALID_INPUT", "Duplicate step label: " + label);
      if (writes(cmd)) writeCount++;
    }
    if (!missing.isEmpty())
      return err("INPUT_REQUIRED", "Supply the required inputs").json().set("missing", missing);
    if (writeCount > settings.number("maxWrites")) throw err("LIMIT", "Write budget exceeded");
    if (!dryRun && writeCount > 0) {
      if (!settings.flag("writeEnabled"))
        throw err("READ_ONLY", "Enable writeEnabled in this profile before applying changes");
      if (!apply)
        throw err("APPROVAL_REQUIRED", "Use --apply to execute mutations, or --dry-run to preview");
      for (ObjectNode step : steps)
        if (command(step).equals("delete") && (!settings.flag("deleteEnabled") || !allowDelete))
          throw err("DELETE_DISABLED", "Delete requires deleteEnabled and --allow-delete");
    }
    if (dryRun) {
      ArrayNode preview = JSON.createArrayNode();
      for (ObjectNode step : steps) {
        String cmd = command(step);
        ObjectNode n =
            obj()
                .put("command", cmd)
                .put("resource", step.path("resource").asText())
                .put("writes", writes(cmd))
                .put("onSuccess", step.path("onSuccess").asBoolean());
        if (step.has("as")) n.set("as", step.get("as"));
        ObjectNode route = args(step);
        if (route.has("id")) n.set("id", route.remove("id"));
        JsonNode project = project(route);
        if (!missing(project) && !cmd.equals("undo")) n.set("project", project);
        if (cmd.equals("undo") && !step.path("resource").asText().isEmpty())
          n.put("id", step.path("resource").asText());
        if (cmd.equals("create") || cmd.equals("update")) {
          ArrayNode keys = n.putArray("bodyFields");
          payload(step, route).fieldNames().forEachRemaining(keys::add);
        }
        preview.add(n);
      }
      return obj().put("ok", true).put("code", "PLANNED").set("steps", preview);
    }
    ApiClient.Budget budget = new ApiClient.Budget(settings);
    Map<String, JsonNode> outputs = new HashMap<>();
    ArrayNode results = JSON.createArrayNode();
    boolean success = true, previous = true, halt = false;
    for (int i = 0; i < steps.size(); i++) {
      ObjectNode step = steps.get(i);
      String cmd = command(step);
      ObjectNode result = obj().put("index", i).put("command", cmd);
      long started = System.nanoTime();
      if (halt || (step.path("onSuccess").asBoolean() && !previous)) {
        result.put("ok", false).put("code", "SKIPPED");
        previous = false;
      } else
        try {
          budget.remaining();
          ObjectNode resolved = object(resolveRefs(step, outputs));
          ArrayNode required = JSON.createArrayNode();
          validate(resolved, i, required);
          if (!required.isEmpty()) throw err("INPUT_REQUIRED", "A resolved value was empty");
          JsonNode value = perform(resolved, budget, allowDelete);
          result.put("ok", true).put("code", "OK").set("data", value);
          previous = true;
          if (step.has("as")) outputs.put(step.path("as").asText(), value);
        } catch (Failure e) {
          result.setAll(e.json());
          previous = false;
          success = false;
          if (Set.of("LIMIT", "CANCELLED", "UNKNOWN_WRITE").contains(e.code)) halt = true;
        }
      result.put("durationMs", (System.nanoTime() - started) / 1_000_000);
      results.add(result);
    }
    return obj()
        .put("ok", success)
        .put("code", success ? "OK" : "STEP_FAILED")
        .put("httpCalls", budget.calls)
        .put("writeAttempts", budget.writes)
        .set("steps", results);
  }

  private static String command(ObjectNode step) {
    return canonical(requiredText(step.path("command"), "command"));
  }

  private static void shape(ObjectNode s) {
    only(s, Set.of("command", "resource", "args", "body", "as", "onSuccess"));
    if (s.has("onSuccess") && !s.get("onSuccess").isBoolean())
      throw err("INVALID_INPUT", "onSuccess must be boolean");
    for (String k : List.of("resource", "as")) if (s.has(k)) requiredText(s.path(k), k);
    for (String k : List.of("args", "body"))
      if (s.has(k)) {
        object(s.get(k));
        if (isRef(s.get(k)))
          throw err("INVALID_INPUT", "References must be used as argument or body values");
      }
  }

  public synchronized Map<String, ObjectNode> functions() throws IOException {
    Map<String, ObjectNode> out = new TreeMap<>();
    Path folder = settings.home.resolve("functions");
    if (!Files.isDirectory(folder)) return out;
    try (DirectoryStream<Path> files = Files.newDirectoryStream(folder, "*.json")) {
      for (Path file : files) {
        ObjectNode f = read(file);
        validateFunction(f);
        String name = f.path("name").asText();
        if (out.putIfAbsent(name, f) != null)
          throw err("INVALID_FUNCTION", "Duplicate function name: " + name);
        if (f.has("alias") && out.putIfAbsent(f.path("alias").asText(), f) != null)
          throw err("INVALID_FUNCTION", "Duplicate function alias");
      }
    }
    return out;
  }

  public void validateFunction(ObjectNode f) {
    only(f, Set.of("schemaVersion", "name", "alias", "inputs", "steps"));
    if (!f.path("schemaVersion").isIntegralNumber() || f.path("schemaVersion").asInt() != 1)
      throw err("INVALID_FUNCTION", "Function schemaVersion must be 1");
    String n = name(requiredText(f.path("name"), "name"));
    if (BUILTINS.contains(n) || ALIASES.containsKey(n))
      throw err("INVALID_FUNCTION", "Function name is reserved");
    if (f.has("alias")) {
      String a = requiredText(f.path("alias"), "alias");
      if (!a.matches("[a-z]") || ALIASES.containsKey(a) || a.equals(n))
        throw err("INVALID_FUNCTION", "Alias must be an unused lowercase letter");
    }
    ObjectNode inputs = object(f.path("inputs"));
    inputs
        .fields()
        .forEachRemaining(
            e -> {
              if (!VARIABLE.matcher("${" + e.getKey() + "}").matches())
                throw err("INVALID_FUNCTION", "Invalid input name");
              ObjectNode spec = object(e.getValue());
              only(spec, Set.of("type", "default", "required"));
              String type = requiredText(spec.path("type"), "type");
              if (!Set.of("string", "number", "integer", "boolean", "array", "object")
                      .contains(type)
                  || (spec.has("required") && !spec.path("required").isBoolean()))
                throw err("INVALID_FUNCTION", "Invalid input specification");
              if (spec.has("default")) checkType(e.getKey(), type, spec.get("default"));
            });
    if (!f.path("steps").isArray() || f.path("steps").isEmpty())
      throw err("INVALID_FUNCTION", "Expected one or more function steps");
    for (JsonNode node : f.path("steps")) {
      ObjectNode s = object(node);
      shape(s);
      if (!DATA.contains(command(s)) || s.has("as") || s.has("onSuccess"))
        throw err("INVALID_FUNCTION", "Function steps must be unlabeled Plane commands");
      validateVariables(s, inputs);
    }
  }

  private static void validateVariables(JsonNode node, ObjectNode inputs) {
    if (node.isTextual()) {
      Matcher match = VARIABLE.matcher(node.asText());
      if (match.matches() && !inputs.has(match.group(1)))
        throw err("INVALID_FUNCTION", "Unknown input: " + match.group(1));
    } else if (node.isContainerNode()) node.forEach(n -> validateVariables(n, inputs));
  }

  private static void checkType(String key, String type, JsonNode value) {
    if (isRef(value)) return;
    boolean valid;
    switch (type) {
      case "string":
        valid = value.isTextual();
        break;
      case "number":
        valid = value.isNumber();
        break;
      case "integer":
        valid = value.isIntegralNumber();
        break;
      case "boolean":
        valid = value.isBoolean();
        break;
      case "array":
        valid = value.isArray();
        break;
      default:
        valid = value.isObject();
    }
    if (!valid) throw err("INVALID_INPUT", key + " must have type " + type);
  }

  private void expand(
      ObjectNode raw,
      Map<String, ObjectNode> functions,
      List<ObjectNode> out,
      ArrayNode missing,
      int index) {
    shape(raw);
    String cmd = command(raw);
    String target = cmd.equals("run") ? raw.path("resource").asText() : cmd;
    ObjectNode f = functions.get(target);
    if (f == null) {
      if (!DATA.contains(cmd))
        throw err("UNKNOWN_COMMAND", "Unknown Plane command or function: " + target);
      out.add(raw.deepCopy().put("command", cmd));
    } else {
      if (raw.has("body") || (!cmd.equals("run") && raw.has("resource")))
        throw err("INVALID_INPUT", "Functions accept named arguments only");
      ObjectNode args = raw.has("args") ? object(raw.get("args")) : obj(),
          specs = object(f.get("inputs")),
          bound = obj();
      args.fieldNames()
          .forEachRemaining(
              k -> {
                if (!specs.has(k)) throw err("INVALID_INPUT", "Unknown function input: " + k);
              });
      int previous = missing.size();
      specs
          .fields()
          .forEachRemaining(
              e -> {
                String k = e.getKey();
                JsonNode spec = e.getValue(), value = args.path(k);
                String type = spec.path("type").asText();
                if (isRef(value))
                  throw err(
                      "INVALID_INPUT",
                      "Function arguments must be supplied before execution; references are"
                          + " supported in Plane steps");
                if (missing(value)) value = spec.path("default");
                if (missing(value)) {
                  if (spec.path("required").asBoolean(true))
                    addMissing(missing, index, k, type, "args");
                  value = NullNode.instance;
                } else checkType(k, type, value);
                bound.set(k, value);
              });
      if (missing.size() != previous) return;
      int i = 0;
      for (JsonNode n : f.get("steps")) {
        ObjectNode expanded = object(bind(n, bound));
        shape(expanded);
        expanded.put("onSuccess", i > 0 || raw.path("onSuccess").asBoolean());
        if (++i == f.get("steps").size() && raw.has("as")) expanded.set("as", raw.get("as"));
        out.add(expanded);
        if (out.size() > settings.number("maxSteps"))
          throw err("LIMIT", "Expanded step budget exceeded");
      }
    }
    if (out.size() > settings.number("maxSteps"))
      throw err("LIMIT", "Expanded step budget exceeded");
  }

  private static JsonNode bind(JsonNode n, ObjectNode values) {
    if (n.isTextual()) {
      Matcher m = VARIABLE.matcher(n.asText());
      if (m.matches()) return values.path(m.group(1)).deepCopy();
    }
    if (n.isObject()) {
      ObjectNode copy = obj();
      n.fields().forEachRemaining(e -> copy.set(e.getKey(), bind(e.getValue(), values)));
      return copy;
    }
    if (n.isArray()) {
      ArrayNode copy = JSON.createArrayNode();
      n.forEach(v -> copy.add(bind(v, values)));
      return copy;
    }
    return n;
  }

  private static Matcher ref(JsonNode n) {
    ObjectNode o = object(n);
    only(o, Set.of("$ref"));
    Matcher m = REF.matcher(requiredText(o.path("$ref"), "$ref"));
    if (!m.matches())
      throw err("INVALID_INPUT", "Use a named step followed by an optional JSON Pointer");
    return m;
  }

  private static void validateRefs(JsonNode n, Set<String> prior) {
    if (isRef(n)) {
      Matcher m = ref(n);
      if (!prior.contains(m.group(1)))
        throw err("INVALID_INPUT", "Reference must target a previous named step: " + m.group(1));
    } else if (n.isContainerNode()) n.forEach(v -> validateRefs(v, prior));
  }

  private static JsonNode resolveRefs(JsonNode n, Map<String, JsonNode> output) {
    if (isRef(n)) {
      Matcher m = ref(n);
      JsonNode value = output.get(m.group(1));
      if (value != null && m.group(2) != null) value = value.at(m.group(2));
      if (value == null || value.isMissingNode())
        throw err("UNRESOLVED_REFERENCE", "No result at " + n.path("$ref").asText());
      return value.deepCopy();
    }
    if (n.isObject()) {
      ObjectNode copy = obj();
      n.fields().forEachRemaining(e -> copy.set(e.getKey(), resolveRefs(e.getValue(), output)));
      return copy;
    }
    if (n.isArray()) {
      ArrayNode copy = JSON.createArrayNode();
      n.forEach(v -> copy.add(resolveRefs(v, output)));
      return copy;
    }
    return n;
  }

  private static void addMissing(ArrayNode out, int i, String key, String type, String location) {
    out.add(obj().put("step", i).put("name", key).put("type", type).put("location", location));
  }

  private static void require(ArrayNode out, int i, String key, String location, JsonNode value) {
    if (missing(value)) addMissing(out, i, key, "string", location);
    else if (!isRef(value)) requiredText(value, key);
  }

  private ObjectNode args(ObjectNode step) {
    return step.has("args") ? object(step.get("args")).deepCopy() : obj();
  }

  private ObjectNode payload(ObjectNode step, ObjectNode args) {
    ObjectNode body = step.has("body") ? object(step.get("body")).deepCopy() : obj();
    args.fields()
        .forEachRemaining(
            e -> {
              if (body.has(e.getKey()))
                throw err("INVALID_INPUT", "Duplicate body field: " + e.getKey());
              body.set(e.getKey(), e.getValue());
            });
    if (body.has("title")) {
      if (body.has("name")) throw err("INVALID_INPUT", "Use name or title, not both");
      body.set("name", body.remove("title"));
    }
    return body;
  }

  private JsonNode project(ObjectNode args) {
    JsonNode p = args.remove("project");
    return p == null ? TextNode.valueOf(settings.text("project")) : p;
  }

  private static boolean itemKey(JsonNode id) {
    return id != null && id.asText().matches("[A-Za-z][A-Za-z0-9_]*-[0-9]+");
  }

  private void validate(ObjectNode step, int i, ArrayNode out) {
    shape(step);
    String cmd = command(step), resource = step.path("resource").asText();
    ObjectNode args = args(step);
    if (cmd.equals("undo")) {
      only(args, Set.of("id"));
      if (step.has("body") || (!resource.isEmpty() && args.has("id")))
        throw err("INVALID_INPUT", "Use undo RECORD or undo id=RECORD");
      JsonNode id = resource.isEmpty() ? args.path("id") : TextNode.valueOf(resource);
      require(out, i, "id", "args", id);
      if (!missing(id) && !isRef(id)) name(id.asText());
      return;
    }
    if (!Set.of("project", "projects", "state", "states", "work-item", "work-items")
        .contains(resource))
      throw err("INVALID_INPUT", "Resource must be projects, states, or work-items");
    String r = kind(resource);
    if (writes(cmd) && !r.equals("work-items"))
      throw err("INVALID_INPUT", "Only work items can be mutated");
    if (settings.text("workspace").isBlank())
      throw err("INVALID_SETTING", "Set workspace or PLANE_WORKSPACE first");
    name(settings.text("workspace"));
    JsonNode project = project(args), id = args.remove("id");
    if (cmd.equals("list") || cmd.equals("create")) {
      if (id != null) throw err("INVALID_INPUT", "This command does not accept id");
    } else {
      require(out, i, "id", "args", id == null ? MissingNode.getInstance() : id);
      if (id != null && !missing(id) && !isRef(id)) name(id.asText());
    }
    if (!r.equals("projects")
        && !(r.equals("work-items")
            && cmd.equals("get")
            && settings.text("apiVersion").equals("v2")
            && (itemKey(id) || isRef(id))
            && missing(project))) require(out, i, "project", "args", project);
    if (!missing(project) && !isRef(project)) name(requiredText(project, "project"));
    if (Set.of("get", "list", "delete").contains(cmd) && step.has("body"))
      throw err("INVALID_INPUT", "This command does not accept a body");
    if (cmd.equals("delete")) only(args, Set.of());
    if (cmd.equals("list") || cmd.equals("get")) {
      if (args.has("paginate"))
        throw err("INVALID_INPUT", "Pagination mode is managed by the client");
      args.fields()
          .forEachRemaining(
              e -> {
                if (!e.getValue().isValueNode() && !isRef(e.getValue()))
                  throw err("INVALID_INPUT", "Filter values must be scalar");
              });
    }
    if (cmd.equals("create")) require(out, i, "name", "body", payload(step, args).path("name"));
    if (cmd.equals("update")) {
      ObjectNode patch = payload(step, args);
      if (patch.isEmpty()) throw err("INVALID_INPUT", "Supply at least one update field");
      if (settings.text("recovery").equals("off")) return;
      only(patch, protectedFields());
      if (patch.has("state") && patch.has("state_id"))
        throw err("INVALID_INPUT", "Use state or state_id, not both");
    }
  }

  private Set<String> protectedFields() {
    return settings.text("apiVersion").equals("v2")
        ? Set.of("name", "description_html", "priority", "state", "state_id")
        : Set.of("name", "description_html", "priority", "state");
  }

  private static String kind(String r) {
    return r.endsWith("s") ? r : r + "s";
  }

  private String workspace() {
    return "/api/"
        + settings.text("apiVersion")
        + "/workspaces/"
        + name(settings.text("workspace"))
        + "/";
  }

  private String scope() {
    return api.base() + workspace();
  }

  private JsonNode perform(ObjectNode step, ApiClient.Budget budget, boolean allowDelete) {
    String cmd = command(step);
    ObjectNode args = args(step);
    if (cmd.equals("undo"))
      return undo(step.path("resource").asText(args.path("id").asText()), budget, allowDelete);
    String r = kind(step.path("resource").asText()), project = project(args).asText();
    JsonNode idNode = args.remove("id");
    String id = idNode == null ? "" : idNode.asText();
    String collection =
        r.equals("projects")
            ? workspace() + "projects/"
            : project.isBlank()
                ? workspace() + r + "/"
                : workspace() + "projects/" + name(project) + "/" + r + "/";
    String path = collection + (id.isEmpty() ? "" : name(id) + "/");
    if (cmd.equals("get")) return api.send("GET", path + ApiClient.query(args), null, budget);
    if (cmd.equals("list")) return api.list(collection, args, budget);
    ObjectNode body = cmd.equals("delete") ? null : payload(step, args);
    return mutate(cmd, collection, path, body, budget, null);
  }

  private ObjectNode pick(JsonNode response, Collection<String> fields) {
    ObjectNode copy = obj();
    for (String field : fields) {
      if (!response.has(field))
        throw err("UNSAFE_SNAPSHOT", "Plane did not return required recovery field: " + field);
      copy.set(field, response.get(field));
    }
    return copy;
  }

  private ObjectNode mutate(
      String cmd,
      String collection,
      String path,
      ObjectNode body,
      ApiClient.Budget budget,
      ObjectNode expected) {
    boolean protect = !settings.text("recovery").equals("off");
    ObjectNode before = obj();
    JsonNode current = null;
    Set<String> fields = new TreeSet<>();
    if ((protect && !cmd.equals("create")) || expected != null) {
      current = api.send("GET", path, null, budget);
      if (expected != null) {
        JsonNode expectedValues = expected.path("values");
        List<String> keys = new ArrayList<>();
        expectedValues.fieldNames().forEachRemaining(keys::add);
        if (!pick(current, keys).equals(expectedValues)
            || !current.path("updated_at").equals(expected.path("version")))
          throw err("UNDO_CONFLICT", "Work item changed since the recorded mutation");
      }
      if (cmd.equals("update")) {
        body.fieldNames().forEachRemaining(fields::add);
        if (settings.text("apiVersion").equals("v2") && fields.remove("state"))
          fields.add("state_id");
        before = pick(current, fields);
      } else if (protect) {
        Set<String> keys = new TreeSet<>(protectedFields());
        if (settings.text("apiVersion").equals("v2")) keys.remove("state");
        before = pick(current, keys);
      }
      path = collection + name(requiredText(current.path("id"), "Plane work item id")) + "/";
    }
    if (budget.calls + 1 > settings.number("maxCalls")
        || budget.writes >= settings.number("maxWrites"))
      throw err("LIMIT", "Insufficient budget for mutation");
    ObjectNode record =
        obj()
            .put("operation", cmd)
            .put("scope", scope())
            .put("path", path)
            .put("collection", collection);
    record.set("before", before);
    String recoveryId = recovery.begin(record);
    JsonNode result;
    try {
      budget.writes++;
      result =
          api.send(
              cmd.equals("create") ? "POST" : cmd.equals("update") ? "PATCH" : "DELETE",
              path,
              body,
              budget);
    } catch (Failure failure) {
      try {
        recovery.finish(
            recoveryId,
            failure.code.equals("UNKNOWN_WRITE") ? "unknown" : "failed",
            NullNode.instance);
      } catch (Failure storage) {
        /* pending record retained */
      }
      throw recoveryId == null
          ? failure
          : err(failure.code, failure.getMessage() + "; recovery record " + recoveryId);
    }
    ObjectNode out = obj();
    out.set("result", result);
    if (recoveryId == null) return out;
    out.put("recoveryId", recoveryId);
    try {
      ObjectNode after = obj();
      if (!cmd.equals("delete")) {
        if (cmd.equals("create"))
          path = collection + name(requiredText(result.path("id"), "Plane work item id")) + "/";
        // Use the mutation response, not a later read that might observe someone else's write.
        JsonNode post = result;
        after.put("path", path);
        after.set(
            "version", TextNode.valueOf(requiredText(post.path("updated_at"), "Plane updated_at")));
        after.set("values", cmd.equals("create") ? obj() : pick(post, fields));
      }
      recovery.finish(recoveryId, "applied", after);
    } catch (Failure e) {
      try {
        recovery.finish(recoveryId, "unknown", NullNode.instance);
      } catch (Failure ignored) {
      }
      out.put(
          "warning",
          "Plane accepted the write, but verified undo is unavailable for this recovery record");
    }
    return out;
  }

  private JsonNode undo(String id, ApiClient.Budget budget, boolean allowDelete) {
    ObjectNode n = recovery.get(id);
    if (!n.path("status").asText().equals("applied") || !n.path("scope").asText().equals(scope()))
      throw err(
          "UNDO_UNAVAILABLE",
          "Recovery record is not applied or does not match this Plane workspace");
    String op = n.path("operation").asText();
    if (op.equals("delete"))
      throw err(
          "UNDO_UNAVAILABLE",
          "Deleted work items cannot be recreated with their original identity and history");
    if (op.equals("create") && (!allowDelete || !settings.flag("deleteEnabled")))
      throw err("DELETE_DISABLED", "Undoing a create requires deleteEnabled and --allow-delete");
    ObjectNode after = object(n.path("after"));
    String collection = n.path("collection").asText(), path = after.path("path").asText();
    if (!collection.startsWith(workspace())
        || !path.startsWith(collection)
        || !path.substring(collection.length()).matches("[A-Za-z0-9_-]+/"))
      throw err("UNDO_UNAVAILABLE", "Recovery path is invalid");
    return mutate(
        op.equals("create") ? "delete" : "update",
        collection,
        path,
        op.equals("create") ? null : object(n.path("before")),
        budget,
        after);
  }

  public synchronized JsonNode history(String action, String id) {
    switch (action) {
      case "list":
        return recovery.list();
      case "show":
        return recovery.get(id);
      case "pin":
        recovery.pin(id);
        return obj().put("id", id);
      case "purge":
        recovery.purge(id);
        return obj().put("id", id);
      case "logs":
        return logs();
      default:
        throw err("INVALID_INPUT", "Use history list, show, pin, purge, or logs");
    }
  }

  public JsonNode login() {
    return api.send("GET", workspace() + "projects/", null, new ApiClient.Budget(settings));
  }

  private Path logPath() {
    return settings.home.resolve("logs").resolve(settings.profile + ".jsonl");
  }

  private ArrayNode logs() {
    ArrayNode rows = JSON.createArrayNode();
    Path file = logPath();
    if (!Files.exists(file)) return rows;
    try (java.util.stream.Stream<String> lines = Files.lines(file)) {
      Iterator<String> it = lines.iterator();
      while (it.hasNext()) rows.add(JSON.readTree(it.next()));
      return rows;
    } catch (IOException e) {
      throw err("STORAGE_ERROR", "Unable to read command log");
    }
  }

  private void appendLog(String id, ObjectNode result, long start) {
    String mode = settings.text("logging");
    if (mode.equals("off")) return;
    ObjectNode entry =
        obj()
            .put("time", Instant.now().toString())
            .put("invocationId", id)
            .put("profile", settings.profile)
            .put("code", result.path("code").asText())
            .put("durationMs", (System.nanoTime() - start) / 1_000_000);
    if (result.path("steps").isArray()) {
      ArrayNode steps = entry.putArray("steps");
      result
          .path("steps")
          .forEach(
              s -> {
                ObjectNode n =
                    obj()
                        .put("command", s.path("command").asText())
                        .put("code", s.path("code").asText(result.path("code").asText()));
                if (mode.equals("detail")) n.put("durationMs", s.path("durationMs").asLong());
                steps.add(n);
              });
    }
    try {
      directory(logPath().getParent());
      Files.writeString(
          logPath(),
          entry + System.lineSeparator(),
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
    } catch (IOException e) {
      result.put("logWarning", "Unable to append command log");
    }
  }

  public ObjectNode commands() throws IOException {
    ObjectNode out = obj().put("schemaVersion", 1);
    ArrayNode list = out.putArray("commands");
    for (String cmd : new TreeSet<>(BUILTINS)) {
      ObjectNode n = list.addObject().put("name", cmd).put("writesPlane", writes(cmd));
      ALIASES.forEach(
          (a, c) -> {
            if (c.equals(cmd)) n.put("alias", a);
          });
      if (DATA.contains(cmd)) {
        ArrayNode inputs = n.putArray("inputs");
        if (cmd.equals("undo"))
          inputs.add(obj().put("name", "id").put("type", "string").put("required", true));
        else {
          ArrayNode resources = n.putArray("resources").add("work-items");
          if (!writes(cmd)) resources.add("projects").add("states");
          inputs.add(
              obj()
                  .put("name", "project")
                  .put("type", "string")
                  .put("required", "for project-scoped requests without a profile default"));
          if (Set.of("get", "update", "delete").contains(cmd))
            inputs.add(obj().put("name", "id").put("type", "string").put("required", true));
          if (cmd.equals("create"))
            inputs.add(obj().put("name", "name").put("type", "string").put("required", true));
          if (cmd.equals("update")) {
            ArrayNode fields = n.putArray("protectedPatchFields");
            new TreeSet<>(protectedFields()).forEach(fields::add);
          }
        }
      }
    }
    ArrayNode defs = out.putArray("functions");
    functions()
        .forEach(
            (k, v) -> {
              if (k.equals(v.path("name").asText())) {
                ObjectNode d = v.deepCopy();
                d.remove("steps");
                defs.add(d);
              }
            });
    return out;
  }
}
