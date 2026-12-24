package io.astra.server;

import io.astra.spi.ai.McpTool;
import io.astra.spi.app.AstraApp;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;
import java.util.Map;

/** Test-only app: a DocType with {@code read: own} rules and a tool that reads it for every owner. */
@ApplicationScoped
public class ErrandTestApp implements AstraApp {

    @Override public String id() { return "io.astra.test.errand"; }

    @Override public String version() { return "0.0.0"; }

    @Override public List<String> doctypeResources() { return List.of("META-INF/astra/doctypes/test-errand.doctype.yaml"); }

    @ApplicationScoped
    public static class ErrandTool implements McpTool {

        @Override public String name() { return "test_errands"; }

        @Override public String description() { return "Test-only."; }

        @Override public Map<String, Object> inputSchema() { return Map.of("type", "object", "properties", Map.of()); }

        @Override public List<String> reads() { return List.of("TestErrand"); }

        @Override public Object call(Map<String, Object> arguments) { return Map.of("ran", true); }
    }
}
