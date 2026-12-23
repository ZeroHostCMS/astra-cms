package io.astra.apps.stms.copilot;

import io.astra.apps.stms.DispatchProblems;
import io.astra.apps.stms.Replanner;
import io.astra.apps.stms.Values;
import io.astra.apps.stms.solver.PlanDiff;
import io.astra.apps.stms.solver.PlanResult.RouteRow;
import io.astra.spi.ai.McpTool;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.i18n.Catalog;
import io.astra.spi.i18n.Message;
import io.astra.spi.i18n.Messages;
import io.astra.spi.i18n.RequestLocale;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * The dispatch copilot: a dispatcher's instruction goes to the configured {@link LlmClient}, the tool
 * calls it returns run against the real solver in the caller's tenant, and the answer is written from what actually
 * happened (score before and after, stops that moved), never from the model's own text.
 */
@ApplicationScoped
public class DispatchCopilot {

    private static final Logger LOG = Logger.getLogger(DispatchCopilot.class);

    /** The tools the model may call; the copilot itself is not one of them. */
    static final Set<String> TOOLS = Set.of("stms_vehicle_unavailable", "stms_add_urgent_stop", "stms_traffic_delay",
            "stms_change_time_window", "stms_set_weights", "stms_optimize_route", "stms_explain_plan");

    @ConfigProperty(name = "astra.stms.llm", defaultValue = "mock") String llmId;
    @Inject Instance<LlmClient> llms;
    @Inject Instance<McpTool> tools;
    @Inject Replanner replanner;
    @Inject DocumentService docs;
    @Inject Messages messages;

    public Map<String, Object> run(String planName, String instruction) {
        if (instruction == null || instruction.isBlank()) throw DocValidationException.of("stms.copilot.instruction-required");
        if (instruction.length() > 2_000) throw DocValidationException.of("stms.copilot.instruction-too-long");
        LlmClient llm = llm();
        Document before = replanner.plan(planName);
        if (llm.simulated()) {
            LOG.warnf("STMS copilot answered by the MOCK LLM '%s' (scripted demo responses, no model called) for plan %s",
                    llm.id(), planName);
        }
        List<ToolCall> calls = llm.toolCalls(instruction, Map.of("plan", planName, "hub", before.getString("hub")));

        List<Map<String, Object>> results = ScopedValue.where(Replanner.SOURCE, "Copilot").call(() -> execute(calls));
        Document after = replanner.plan(planName);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("llm", llm.id());
        if (llm.simulated()) out.put("llm_note", messages.text(Message.of("stms.copilot.mock-note")));
        out.put("plan", planName);
        out.put("instruction", instruction);
        out.put("tool_calls", calls.stream().map(ToolCall::toBlock).toList());
        out.put("results", results);
        out.put("score_before", before.getString("score"));
        out.put("score_after", after.getString("score"));
        out.put("feasible", Values.flag(after.get("feasible")));
        out.put("distance_km_before", before.get("distance_km"));
        out.put("distance_km_after", after.get("distance_km"));
        // the net effect of all calls together, for a before/after route view
        List<RouteRow> routesBefore = DispatchProblems.routes(before);
        List<RouteRow> routesAfter = DispatchProblems.routes(after);
        PlanDiff diff = PlanDiff.between(routesBefore, routesAfter);
        out.put("moved_stops", diff.moved().stream().map(PlanDiff.Move::toMap).toList());
        out.put("resequenced", diff.resequenced());
        out.put("routes_before", routesBefore.stream().map(RouteRow::toMap).toList());
        out.put("routes_after", routesAfter.stream().map(RouteRow::toMap).toList());
        out.put("explanation", explain(llm, calls, results, before, after, RequestLocale.locale()));

        if (!calls.isEmpty()) {
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("plan", planName);
            event.put("event_type", "Copilot");
            event.put("source", "Copilot");
            event.put("detail", Map.of("instruction", instruction, "llm", llm.id(),
                    "tool_calls", calls.stream().map(ToolCall::name).toList()));
            event.put("score_before", before.getString("score"));
            event.put("score_after", after.getString("score"));
            docs.insert("DispatchEvent", event, "stms-copilot");
        }
        return out;
    }

    private LlmClient llm() {
        for (LlmClient c : llms) if (c.id().equals(llmId)) return c;
        throw DocValidationException.of("stms.copilot.no-client", "client", llmId);
    }

    /** Runs the calls in order and stops at the first failure, which is reported with the results so far. */
    private List<Map<String, Object>> execute(List<ToolCall> calls) {
        List<Map<String, Object>> results = new ArrayList<>();
        for (ToolCall call : calls) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("tool_use_id", call.id());
            r.put("tool", call.name());
            try {
                if (!TOOLS.contains(call.name())) throw DocValidationException.of("stms.copilot.tool-not-allowed", "tool", call.name());
                McpTool tool = tools.stream().filter(t -> t.name().equals(call.name())).findFirst()
                        .orElseThrow(() -> DocValidationException.of("stms.copilot.tool-unknown", "tool", call.name()));
                r.put("ok", true);
                r.put("result", tool.call(new LinkedHashMap<>(call.input())));
            } catch (DocValidationException | IllegalArgumentException e) {
                r.put("ok", false);
                r.put("error", messages.text(Message.of(e)));
                results.add(r);
                break;
            }
            results.add(r);
        }
        return results;
    }

    /** What happened, in the caller's language; every sentence is in the app's message catalog. */
    @SuppressWarnings("unchecked")
    static String explain(LlmClient llm, List<ToolCall> calls, List<Map<String, Object>> results, Document before, Document after, Locale locale) {
        List<Message> said = new ArrayList<>();
        if (llm.simulated()) said.add(Message.of("stms.explain.simulated"));
        if (calls.isEmpty()) {
            said.add(Message.of("stms.explain.no-match"));
            return text(said, locale);
        }
        long solveMs = 0;
        for (Map<String, Object> r : results) {
            if (!Boolean.TRUE.equals(r.get("ok"))) {
                said.add(Message.of("stms.explain.step-failed", "tool", r.get("tool"), "error", r.get("error")));
                continue;
            }
            Map<String, Object> res = (Map<String, Object>) r.get("result");
            // explain_plan only echoes the plan's last solve time; count the solves the calls actually ran
            if (!"stms_explain_plan".equals(r.get("tool")) && res.get("solve_ms") instanceof Number n) solveMs += n.longValue();
            List<Map<String, Object>> moved = res.get("moved") instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
            Map<String, Object> detail = res.get("detail") instanceof Map<?, ?> d ? (Map<String, Object>) d : Map.of();
            switch (String.valueOf(r.get("tool"))) {
                case "stms_vehicle_unavailable" -> {
                    Object plate = detail.get("vehicle");
                    // forced: the stops that were on the unavailable vehicle; the rest the solver chose to move
                    List<Map<String, Object>> forced = moved.stream().filter(m -> plate != null && plate.equals(m.get("from"))).toList();
                    Map<String, Integer> to = new TreeMap<>();
                    forced.forEach(m -> to.merge(String.valueOf(m.get("to")), 1, Integer::sum));
                    long others = moved.size() - forced.size();
                    Message solver = solverChanges(others, res.get("resequenced"), Message.of("stms.explain.moved-remaining", "count", others));
                    said.add(forced.isEmpty() ? Message.of("stms.explain.vehicle-idle", "vehicle", plate, "solver", solver)
                            : Message.of("stms.explain.vehicle-out", "vehicle", plate, "count", forced.size(), "to", to.entrySet().stream()
                                    .map(e -> e.getKey() + ": " + e.getValue()).collect(Collectors.joining(", ")), "solver", solver));
                }
                case "stms_add_urgent_stop" -> {
                    Object stop = res.get("stop");
                    Map<String, Object> placed = moved.stream().filter(m -> stop.equals(m.get("stop"))).findFirst().orElse(Map.of());
                    long others = moved.stream().filter(m -> !stop.equals(m.get("stop"))).count();
                    Message solver = solverChanges(others, res.get("resequenced"), Message.of("stms.explain.moved-others", "count", others));
                    Object label = detail.get("label");
                    String demand = fmt(detail.get("demand_kg"), locale);
                    Object window = detail.get("window");
                    said.add(placed.get("to") == null
                            ? Message.of("stms.explain.urgent", "stop", stop, "label", label, "demand", demand, "window", window, "solver", solver)
                            : Message.of("stms.explain.urgent-placed", "stop", stop, "label", label, "demand", demand, "window", window,
                                    "vehicle", placed.get("to"), "start", placed.get("start"), "solver", solver));
                }
                case "stms_traffic_delay" -> said.add(Message.of("stms.explain.traffic", "label", detail.get("label"),
                        "factor", fmt(detail.get("factor"), locale), "radius", fmt(detail.get("radius_km"), locale),
                        "solver", solverChanges(moved.size(), res.get("resequenced"), Message.of("stms.explain.moved", "count", moved.size()))));
                case "stms_change_time_window" -> said.add(Message.of("stms.explain.window", "stop", detail.get("stop"),
                        "before", detail.get("window_before"), "after", detail.get("window_after")));
                case "stms_set_weights" -> {
                    Map<String, Object> w = (Map<String, Object>) detail.get("weights");
                    said.add(Message.of("stms.explain.weights", "distance", w.get("distance"), "priority", w.get("priority"), "balance", w.get("balance"),
                            "solver", solverChanges(moved.size(), res.get("resequenced"), Message.of("stms.explain.moved", "count", moved.size()))));
                }
                case "stms_optimize_route" -> said.add(Message.of("stms.explain.optimized"));
                case "stms_explain_plan" -> {
                    Map<String, Object> p = (Map<String, Object>) res.get("priority_stops");
                    if (p != null && ((Number) p.get("total")).intValue() > 0) {
                        said.add(Message.of("stms.explain.priority", "served", p.get("served_by_deadline"), "total", p.get("total"), "deadline", p.get("deadline")));
                    }
                }
                default -> { }
            }
        }
        said.add(Message.of("stms.explain.score", "before", before.getString("score"), "after", after.getString("score"),
                "feasible", Values.flag(after.get("feasible")) ? Message.of("stms.explain.feasible") : Message.of("stms.explain.infeasible"),
                "km_before", fmt(before.get("distance_km"), locale), "km_after", fmt(after.get("distance_km"), locale), "millis", solveMs));
        return text(said, locale);
    }

    /**
     * What the solver changed on its own initiative, beyond what the event forced: {@code reassigned} stops it moved to
     * another vehicle (worded by {@code moved}) and {@code resequenced} stops it kept on their vehicle but put in
     * another order.
     */
    static Message solverChanges(long reassigned, Object resequenced, Message moved) {
        long reseq = resequenced instanceof Number n ? n.longValue() : 0;
        if (reassigned <= 0 && reseq <= 0) return Message.of("stms.explain.solver-none");
        if (reseq <= 0) return Message.of("stms.explain.solver-moved", "moved", moved);
        if (reassigned <= 0) return Message.of("stms.explain.solver-resequenced", "count", reseq);
        return Message.of("stms.explain.solver-both", "moved", moved, "count", reseq);
    }

    private static String text(List<Message> said, Locale locale) {
        return said.stream().map(m -> Catalog.installed().format(m, locale)).collect(Collectors.joining(" "));
    }

    private static String fmt(Object n, Locale locale) {
        if (n instanceof Number num) return String.format(locale, "%.1f", num.doubleValue());
        return String.valueOf(n);
    }
}
