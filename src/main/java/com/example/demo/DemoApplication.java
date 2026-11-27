package com.example.demo;

import static com.example.demo.Support.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;

public final class DemoApplication {
  private static final String HELP =
      String.join(
          "\n",
          "Plane CLI — terminal client for Plane",
          "Usage: plane [options] COMMAND [RESOURCE] [key=value] [--body JSON|@file|-]",
          "Options (before command): --profile NAME --json --non-interactive --dry-run --apply"
              + " --allow-delete",
          "Data: list/l, get/g, create/c, update/u, delete/d, run/r, undo/z",
          "Local: settings/s, history/h, function, login, commands, shell, help/?",
          "Batch: plane batch 'g work-item id=APP-12; l work-items' or plane batch --file"
              + " workflow.json",
          "Settings: plane settings set workspace my-team; plane settings show",
          "Authentication: export PLANE_API_TOKEN, then plane login. See README for examples.");
  private final Map<String, String> env;
  private final InputStream stdin;
  private final PrintStream stdout, stderr;
  private final Console console;
  private boolean json, nonInteractive, apply, allowDelete, dryRun;
  private Settings settings;
  private CommandEngine engine;

  private DemoApplication(
      Map<String, String> env,
      InputStream stdin,
      PrintStream stdout,
      PrintStream stderr,
      Console console) {
    this.env = env;
    this.stdin = stdin;
    this.stdout = stdout;
    this.stderr = stderr;
    this.console = console;
  }

  public static void main(String[] args) {
    System.exit(run(args, System.getenv(), System.in, System.out, System.err, System.console()));
  }

  public static int run(
      String[] args,
      Map<String, String> env,
      InputStream in,
      PrintStream out,
      PrintStream err,
      Console console) {
    return new DemoApplication(env, in, out, err, console).start(args);
  }

  private int start(String[] args) {
    String profile = env.getOrDefault("PLANE_PROFILE", "default");
    int at = 0;
    try {
      while (at < args.length && args[at].startsWith("--")) {
        String option = args[at++];
        switch (option) {
          case "--json":
            json = true;
            break;
          case "--non-interactive":
            nonInteractive = true;
            break;
          case "--apply":
            apply = true;
            break;
          case "--allow-delete":
            allowDelete = true;
            break;
          case "--dry-run":
            dryRun = true;
            break;
          case "--profile":
            if (at >= args.length) throw err("INVALID_INPUT", "--profile needs a name");
            profile = args[at++];
            break;
          case "--help":
            return emit(ok(TextNode.valueOf(HELP)));
          case "--version":
            return emit(ok(TextNode.valueOf("1.0.0")));
          default:
            throw err("INVALID_INPUT", "Unknown global option: " + option);
        }
      }
      if (dryRun && apply) throw err("INVALID_INPUT", "Choose --dry-run or --apply, not both");
      if (at == args.length) return emit(ok(TextNode.valueOf(HELP)));
      Path home =
          Path.of(
              env.getOrDefault(
                  "PLANE_CLI_HOME",
                  Path.of(System.getProperty("user.home"), ".plane-cli").toString()));
      settings = new Settings(home, profile, env);
      engine = new CommandEngine(settings);
      List<String> tokens = Arrays.asList(args).subList(at, args.length);
      if (tokens.get(0).equals("shell")) {
        arity(tokens, 1);
        return shell();
      }
      return emit(dispatch(tokens));
    } catch (Failure e) {
      return emit(e.json());
    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
      return emit(err("INVALID_JSON", "Could not parse JSON input or local configuration").json());
    } catch (IOException | IllegalArgumentException e) {
      return emit(err("LOCAL_ERROR", "Unable to process local input or configuration").json());
    }
  }

  private ObjectNode dispatch(List<String> tokens) throws IOException {
    String cmd = CommandEngine.canonical(tokens.get(0));
    switch (cmd) {
      case "help":
        arity(tokens, 1);
        return ok(TextNode.valueOf(HELP));
      case "commands":
        arity(tokens, 1);
        return ok(engine.commands());
      case "login":
        arity(tokens, 1);
        if (dryRun) return ok(obj().put("wouldVerify", true));
        engine.login();
        return ok(obj().put("authenticated", true).put("profile", settings.profile));
      case "settings":
        return localSettings(tokens);
      case "history":
        return localHistory(tokens);
      case "function":
        return localFunction(tokens);
      case "batch":
        if (tokens.size() == 3 && tokens.get(1).equals("--file")) {
          String path = tokens.get(2);
          JsonNode input =
              path.equals("-") ? JSON.readTree(stdin) : JSON.readTree(Path.of(path).toFile());
          if (input != null && input.isObject()) {
            if (input.size() != 2
                || !input.path("schemaVersion").isIntegralNumber()
                || input.path("schemaVersion").asInt() != 1
                || !input.has("steps"))
              throw err("INVALID_INPUT", "Use a version 1 batch document with a steps array");
            input = input.get("steps");
          }
          if (!(input instanceof ArrayNode))
            throw err("INVALID_INPUT", "Expected an array of batch steps");
          return execute((ArrayNode) input, true);
        }
        arity(tokens, 2);
        return execute(BatchParser.batch(tokens.get(1), stdin, true), true);
      default:
        return execute(JSON.createArrayNode().add(BatchParser.step(tokens, stdin, true)), true);
    }
  }

  private static void arity(List<String> args, int count) {
    if (args.size() != count)
      throw err("INVALID_INPUT", "Unexpected or missing arguments; see plane help");
  }

  private ObjectNode localSettings(List<String> t) throws IOException {
    if (t.size() == 1 || (t.size() == 2 && t.get(1).equals("show"))) return ok(settings.show());
    if (t.get(1).equals("set")) {
      arity(t, 4);
      if (dryRun) return ok(obj().put("wouldSet", t.get(2)));
      settings.set(t.get(2), t.get(3));
      return ok(settings.show());
    }
    throw err("INVALID_INPUT", "Use settings show or settings set KEY VALUE");
  }

  private ObjectNode localHistory(List<String> t) {
    String action = t.size() == 1 ? "list" : t.get(1);
    if (Set.of("show", "pin", "purge").contains(action)) arity(t, 3);
    else if (t.size() > 2) throw err("INVALID_INPUT", "Unexpected history arguments");
    if (dryRun && Set.of("pin", "purge").contains(action))
      return ok(obj().put("wouldChange", action));
    return ok(engine.history(action, t.size() > 2 ? t.get(2) : ""));
  }

  private ObjectNode localFunction(List<String> t) throws IOException {
    if (t.size() == 1 || (t.size() == 2 && t.get(1).equals("list")))
      return ok(engine.commands().path("functions"));
    arity(t, 3);
    String action = t.get(1);
    if (action.equals("validate")) {
      engine.validateFunction(read(Path.of(t.get(2))));
      return ok(obj().put("valid", true));
    }
    if (action.equals("init")) {
      String name = name(t.get(2));
      ObjectNode f = obj().put("schemaVersion", 1).put("name", name);
      f.putObject("inputs").putObject("id").put("type", "string").put("required", true);
      f.putArray("steps")
          .addObject()
          .put("command", "get")
          .put("resource", "work-item")
          .putObject("args")
          .put("id", "${id}");
      engine.validateFunction(f);
      Path p = settings.home.resolve("functions").resolve(name + ".json");
      if (Files.exists(p) || engine.functions().containsKey(name))
        throw err("ALREADY_EXISTS", "Function already exists");
      if (!dryRun) write(p, f);
      return ok(obj().put("path", p.toString()).put("created", !dryRun));
    }
    throw err("INVALID_INPUT", "Use function list, init NAME, or validate FILE");
  }

  private ObjectNode execute(ArrayNode input, boolean prompt) {
    ObjectNode result = engine.execute(input, apply, allowDelete, dryRun);
    int rounds = 0;
    while (prompt
        && !json
        && !nonInteractive
        && console != null
        && result.path("code").asText().equals("INPUT_REQUIRED")
        && rounds++ < 5) {
      for (JsonNode need : result.path("missing")) {
        int stepIndex = need.path("step").asInt();
        if (need.has("functionStep")) return result;
        ObjectNode step = object(input.get(stepIndex));
        String cmd = CommandEngine.canonical(step.path("command").asText());
        String key = need.path("name").asText(),
            type = need.path("type").asText(),
            field = need.path("location").asText();
        if (field.equals("body") && !Set.of("create", "c").contains(cmd)) return result;
        String value = console.readLine("Step %d — %s (%s): ", stepIndex + 1, key, type);
        if (value == null || value.isBlank()) return result;
        try {
          ObjectNode values = step.has(field) ? object(step.get(field)) : step.putObject(field);
          ObjectNode alternate = step.has("args") ? object(step.get("args")) : obj();
          if (field.equals("body") && alternate.has(key)) alternate.remove(key);
          if (field.equals("body") && alternate.has("title")) alternate.remove("title");
          if (field.equals("body")) values.remove("title");
          values.set(key, type.equals("string") ? TextNode.valueOf(value) : JSON.readTree(value));
        } catch (IOException e) {
          return err("INVALID_INPUT", "Expected a JSON " + type).json();
        }
      }
      result = engine.execute(input, apply, allowDelete, dryRun);
    }
    return result;
  }

  private int shell() {
    if (json || nonInteractive || console == null)
      throw err("TTY_REQUIRED", "Shell requires a terminal; use batch --file - for machine input");
    stderr.println("Plane shell — type help or exit. Global flags apply for this session.");
    String line;
    while ((line = console.readLine("plane> ")) != null) {
      line = line.trim();
      if (line.equals("exit") || line.equals("quit")) break;
      if (line.isEmpty()) continue;
      try {
        String cmd = CommandEngine.canonical(line.split("\\s+", 2)[0]);
        if (Set.of("help", "history", "settings", "commands", "function", "login").contains(cmd))
          emit(dispatch(Arrays.asList(line.split("\\s+"))));
        else {
          ArrayNode steps = BatchParser.batch(line, stdin, true);
          emit(execute(steps, true));
        }
      } catch (Failure e) {
        emit(e.json());
      } catch (IOException e) {
        emit(err("LOCAL_ERROR", "Unable to process input").json());
      }
    }
    return 0;
  }

  private static ObjectNode ok(JsonNode data) {
    return obj().put("ok", true).put("code", "OK").set("data", data);
  }

  private int emit(ObjectNode result) {
    if (!result.has("schemaVersion")) result.put("schemaVersion", 1);
    boolean success = result.path("ok").asBoolean();
    if (json) stdout.println(result);
    else if (success && result.path("data").isTextual())
      stdout.println(result.path("data").asText());
    else {
      PrintStream dest = success || result.has("steps") ? stdout : stderr;
      dest.println(result.toPrettyString());
    }
    if (success) return 0;
    String code = result.path("code").asText();
    if (code.equals("INPUT_REQUIRED")) return 2;
    if (code.equals("STEP_FAILED")) return 3;
    return 1;
  }
}
