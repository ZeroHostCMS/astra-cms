package io.astra.spi.doctype;

/**
 * One permission line of a DocType: what holders of a tenant role may do with its documents.
 * {@code read} covers every document of the DocType, {@code readOwn} only those the user owns; code that knows only
 * {@code read} therefore refuses a user who may read nothing but their own.
 * {@code readByTools} lets an app's MCP tool that names the DocType read all of it on the user's behalf, and the user nothing
 * themselves: for documents of which a role may learn a sum and not the content. The tool decides what it tells.
 * {@code ifOwner} narrows {@code write} to documents the user owns; reads and creates are unaffected.
 * {@code submit} and {@code cancel} govern the lifecycle of submittable DocTypes; amending needs {@code create}.
 * A DocType without rules grants nothing (fail closed).
 */
public record PermissionRule(String role, boolean read, boolean create, boolean write, boolean ifOwner,
                             boolean submit, boolean cancel, boolean readOwn, boolean readByTools) {

    public PermissionRule {
        if (role == null || role.isBlank()) throw new IllegalArgumentException("permission role is required");
    }

    /** A rule without own reads; plugins built before they existed call this constructor. */
    public PermissionRule(String role, boolean read, boolean create, boolean write, boolean ifOwner, boolean submit, boolean cancel) {
        this(role, read, create, write, ifOwner, submit, cancel, false, false);
    }

    /** A rule without reads by tools only; plugins built before they existed call this constructor. */
    public PermissionRule(String role, boolean read, boolean create, boolean write, boolean ifOwner, boolean submit, boolean cancel, boolean readOwn) {
        this(role, read, create, write, ifOwner, submit, cancel, readOwn, false);
    }
}
