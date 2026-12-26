package io.astra.spi.ai;

import java.util.List;
import java.util.Map;

/**
 * Extension point: a tool an app offers to AI agents through the kernel's MCP server. The kernel
 * authenticates the caller, binds the tenant, checks {@link #reads()} against the caller's DocType
 * permissions, logs the call, and masks fields marked {@code pii} in what the tool returns.
 */
public interface McpTool {

    /** Tool name, snake_case, unique across apps, for example {@code track_waybill}. */
    String name();

    /** What the tool does, written for the model that decides when to call it. */
    String description();

    /** JSON Schema of the arguments object. */
    Map<String, Object> inputSchema();

    /**
     * DocTypes the tool reads; the caller needs full read permission on all of them, reading only their own is not enough.
     * A role with {@code read: tools} may call the tool too, but may not read the documents: a tool that returns their
     * content, and not only what it calculated from them, has to leave it out for such a caller. A figure over a set that the caller chooses
     * can give away a single document just as well: ask for a set of one, or compare two sets.
     */
    List<String> reads();

    /**
     * DocTypes the tool creates documents of, as the caller: the kernel refuses the call of somebody who may not create
     * them. Documents an app creates are otherwise not checked against anybody's permissions. A tool that only reads
     * keeps the default.
     */
    default List<String> creates() {
        return List.of();
    }

    /**
     * Whether a successful call may commit a write. The kernel then answers with {@code X-Tx-LSN}, the WAL position
     * after the call, so the client can demand read-your-writes from replicas. Read-only tools keep the default.
     */
    default boolean writes() {
        return false;
    }

    /**
     * Runs the tool in the caller's tenant. Return plain maps and lists; documents should be returned
     * as {@code {doctype, name, data}} maps so that their PII fields can be masked.
     */
    Object call(Map<String, Object> arguments);
}
