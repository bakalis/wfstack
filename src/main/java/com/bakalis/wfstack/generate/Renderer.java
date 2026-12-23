package com.bakalis.wfstack.generate;

import io.pebbletemplates.pebble.PebbleEngine;
import io.pebbletemplates.pebble.error.PebbleException;
import io.pebbletemplates.pebble.extension.AbstractExtension;
import io.pebbletemplates.pebble.extension.Filter;
import io.pebbletemplates.pebble.loader.StringLoader;
import io.pebbletemplates.pebble.template.EvaluationContext;
import io.pebbletemplates.pebble.template.PebbleTemplate;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/** Renders the templates under /templates. */
final class Renderer {
  private static final Pattern CONTROL_LINE =
      Pattern.compile("(?m)^[ \\t]*(\\{%[^\\n]*%})[ \\t]*\\n");

  private final PebbleEngine engine;

  Renderer() {
    engine =
        new PebbleEngine.Builder()
            .loader(new StringLoader())
            .autoEscaping(false)
            // Pebble would also remove the line break after a value; see source().
            .newLineTrimming(false)
            .strictVariables(true)
            // Templates read the plan and nothing else.
            .methodAccessValidator(
                (object, method) -> object instanceof Record || object instanceof Map.Entry)
            .extension(new CliFilters())
            .build();
  }

  /** The template's text, where a line that holds only a control tag produces no line. */
  private static String source(String template) {
    String path = "/templates/" + template + ".peb";
    try (InputStream in = Renderer.class.getResourceAsStream(path)) {
      String text = new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
      return CONTROL_LINE.matcher(text).replaceAll("$1");
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  String render(String template, Map<String, Object> values) {
    var out = new StringWriter();
    try {
      engine.getTemplate(source(template)).evaluate(out, values);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out.toString();
  }

  private static final class CliFilters extends AbstractExtension {
    @Override
    public Map<String, Filter> getFilters() {
      return Map.of(
          "cli", filter(input -> CliEscaper.quote((String) input)),
          "cliList", filter(input -> CliEscaper.quoteAll((List<?>) input)),
          "cliLine", filter(input -> CliEscaper.expressions((String) input)),
          "nginx", filter(input -> nginx((String) input)),
          "nginxFolder", filter(input -> nginx(input + "/")));
    }

    /** Context roots come from the EARs, so they must not be able to end the string. */
    private static String nginx(String text) {
      return '"' + text.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }

    private static Filter filter(UnaryOperator<Object> function) {
      return new Filter() {
        @Override
        public Object apply(
            Object input,
            Map<String, Object> arguments,
            PebbleTemplate self,
            EvaluationContext context,
            int line)
            throws PebbleException {
          return function.apply(input);
        }

        @Override
        public List<String> getArgumentNames() {
          return List.of();
        }
      };
    }
  }
}
