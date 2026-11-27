package com.example.demo;

import static com.example.demo.Support.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;

final class BatchParser {
  static ArrayNode batch(String input, InputStream stdin, boolean files) throws IOException {
    ArrayNode out = JSON.createArrayNode();
    List<String> tokens = new ArrayList<>();
    StringBuilder token = new StringBuilder();
    char quote = 0;
    boolean started = false, conditional = false;
    for (int i = 0; i < input.length(); i++) {
      char c = input.charAt(i);
      if (c == '\\' && quote != '\'') {
        if (++i == input.length()) throw err("INVALID_INPUT", "Dangling escape");
        token.append(input.charAt(i));
        started = true;
        continue;
      }
      if (quote != 0) {
        if (c == quote) quote = 0;
        else token.append(c);
        continue;
      }
      if (c == '\'' || c == '"') {
        quote = c;
        started = true;
        continue;
      }
      boolean and = c == '&' && i + 1 < input.length() && input.charAt(i + 1) == '&';
      if (c == ';' || and || Character.isWhitespace(c)) {
        if (started) {
          tokens.add(token.toString());
          token.setLength(0);
          started = false;
        }
        if (c == ';' || and) {
          out.add(step(tokens, stdin, files).put("onSuccess", conditional));
          tokens.clear();
          conditional = and;
          if (and) i++;
        }
      } else {
        token.append(c);
        started = true;
      }
    }
    if (quote != 0) throw err("INVALID_INPUT", "Unclosed quote");
    if (started) tokens.add(token.toString());
    out.add(step(tokens, stdin, files).put("onSuccess", conditional));
    return out;
  }

  static ObjectNode step(List<String> tokens, InputStream stdin, boolean files) throws IOException {
    if (tokens.isEmpty()) throw err("INVALID_INPUT", "Empty command");
    String command = tokens.get(0);
    ObjectNode out = obj().put("command", command);
    ObjectNode args = out.putObject("args");
    int i = 1;
    if (i < tokens.size() && !tokens.get(i).contains("=") && !tokens.get(i).startsWith("--"))
      out.put("resource", tokens.get(i++));
    for (; i < tokens.size(); i++) {
      String token = tokens.get(i);
      if (token.equals("--body")) {
        if (++i == tokens.size() || out.has("body"))
          throw err("INVALID_INPUT", "Expected exactly one --body value");
        String raw = tokens.get(i);
        if (raw.startsWith("@") || raw.equals("-")) {
          if (!files) throw err("INVALID_INPUT", "File or stdin bodies are not allowed here");
          out.set(
              "body",
              object(
                  raw.equals("-")
                      ? JSON.readTree(stdin)
                      : JSON.readTree(Path.of(raw.substring(1)).toFile())));
        } else out.set("body", object(JSON.readTree(raw)));
      } else {
        int split = token.indexOf('=');
        if (split < 1) throw err("INVALID_INPUT", "Expected key=value or --body");
        String key = token.substring(0, split), raw = token.substring(split + 1);
        if (args.has(key)) throw err("INVALID_INPUT", "Duplicate argument: " + key);
        JsonNode value = TextNode.valueOf(raw);
        if (raw.matches("true|false|null|-?(0|[1-9][0-9]*)(\\.[0-9]+)?")
            || raw.startsWith("[")
            || raw.startsWith("{")
            || raw.startsWith("\"")) value = JSON.readTree(raw);
        args.set(key, value);
      }
    }
    return out;
  }
}
