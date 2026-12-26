package io.astra.doctype.permission;

import io.astra.doctype.registry.DocTypeRegistry;
import io.astra.spi.doc.Document;
import io.astra.spi.doctype.DocTypeDefinition;
import io.astra.spi.doctype.PermissionRule;
import io.astra.spi.i18n.LocalizedException;
import io.astra.spi.i18n.Message;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Evaluates DocType permission rules against a user's roles in the current tenant. Rules are unioned:
 * any matching rule that grants an action grants it. No matching rule means no access.
 */
@ApplicationScoped
public class DocPermissions {

    public enum Action { READ, CREATE, WRITE, SUBMIT, CANCEL }

    /**
     * What a role set may do with one DocType; {@code readScope} and {@code write} are {@code all}, {@code own} or
     * {@code none}. {@code read} is true when the user may read at least their own documents.
     */
    public record Effective(boolean read, String readScope, boolean create, String write, boolean submit, boolean cancel) { }

    @Inject DocTypeRegistry registry;

    /** Requires the action on any document. {@link Action#READ} here means every document: own reads do not satisfy it. */
    public void require(String doctype, Set<String> roles, Action action) {
        if (!allows(registry.require(doctype), roles, action, false)) {
            throw new AccessDeniedException(switch (action) {
                case READ -> Message.of("permission.read", "doctype", doctype);
                case CREATE -> Message.of("permission.create", "doctype", doctype);
                case WRITE -> Message.of("permission.write", "doctype", doctype);
                case SUBMIT -> Message.of("permission.submit", "doctype", doctype);
                case CANCEL -> Message.of("permission.cancel", "doctype", doctype);
            });
        }
    }

    /**
     * Requires that an app's tool may read every document for the user: they may themselves, or a rule says {@code read: tools}.
     * Only for tools, which answer with what they calculated; whoever hands out documents must ask {@link #require}.
     */
    public void requireReadByTool(String doctype, Set<String> roles) {
        if (registry.require(doctype).permissions().stream().anyMatch(rule -> rule.readByTools() && roles.contains(rule.role()))) return;
        require(doctype, roles, Action.READ);
    }

    /**
     * Read check for callers that filter by owner: empty when the user may read every document, otherwise the only
     * owner whose documents they may read. Everything else must ask {@link #require} for full read permission.
     */
    public Optional<String> requireReadOwner(String doctype, Set<String> roles, String userId) {
        DocTypeDefinition def = registry.require(doctype);
        if (userId != null && readsOnlyOwn(def, roles)) return Optional.of(userId);
        require(doctype, roles, Action.READ);
        return Optional.empty();
    }

    /**
     * Whether a user who may read only their own documents must not learn that this one exists. False for a user
     * without any read rule: what they may do is refused openly, action by action.
     */
    public boolean hides(String doctype, Set<String> roles, String userId, Document existing) {
        return readsOnlyOwn(registry.require(doctype), roles) && (userId == null || !userId.equals(existing.owner()));
    }

    /** Write check for an existing document: rules with {@code if-owner} apply only to the owner. */
    public void requireWrite(String doctype, Set<String> roles, String userId, Document existing) {
        boolean owner = userId != null && userId.equals(existing.owner());
        if (!allows(registry.require(doctype), roles, Action.WRITE, owner)) {
            throw new AccessDeniedException(Message.of("permission.write-document", "doctype", doctype, "name", existing.name()));
        }
    }

    /** Submit check: the role must grant {@code submit}, and under segregation of duties the submitter is not the owner. */
    public void requireSubmit(String doctype, Set<String> roles, String userId, Document existing) {
        DocTypeDefinition def = registry.require(doctype);
        if (!allows(def, roles, Action.SUBMIT, false)) {
            throw new AccessDeniedException(Message.of("permission.submit", "doctype", doctype));
        }
        if (def.segregationOfDuties() && userId != null && userId.equals(existing.owner())) {
            throw new AccessDeniedException(Message.of("permission.segregation-of-duties", "doctype", doctype, "name", existing.name()));
        }
    }

    /** Effective permissions on every registered DocType, for clients that adapt their UI. */
    public Map<String, Effective> effective(Set<String> roles) {
        Map<String, Effective> out = new LinkedHashMap<>();
        for (DocTypeDefinition def : registry.all()) {
            boolean readAll = allows(def, roles, Action.READ, false);
            boolean readOwn = readsOnlyOwn(def, roles);
            boolean writeAny = allows(def, roles, Action.WRITE, false);
            boolean writeOwn = allows(def, roles, Action.WRITE, true);
            out.put(def.name(), new Effective(
                    readAll || readOwn,
                    readAll ? "all" : readOwn ? "own" : "none",
                    allows(def, roles, Action.CREATE, false),
                    writeAny ? "all" : writeOwn ? "own" : "none",
                    allows(def, roles, Action.SUBMIT, false),
                    allows(def, roles, Action.CANCEL, false)));
        }
        return out;
    }

    private static boolean readsOnlyOwn(DocTypeDefinition def, Set<String> roles) {
        return !allows(def, roles, Action.READ, false)
                && def.permissions().stream().anyMatch(rule -> rule.readOwn() && roles.contains(rule.role()));
    }

    private static boolean allows(DocTypeDefinition def, Set<String> roles, Action action, boolean owner) {
        for (PermissionRule rule : def.permissions()) {
            if (!roles.contains(rule.role())) continue;
            boolean granted = switch (action) {
                case READ -> rule.read();
                case CREATE -> rule.create();
                case WRITE -> rule.write() && (!rule.ifOwner() || owner);
                case SUBMIT -> rule.submit();
                case CANCEL -> rule.cancel();
            };
            if (granted) return true;
        }
        return false;
    }

    public static class AccessDeniedException extends LocalizedException {
        public AccessDeniedException(Message denied) { super(403, denied); }
    }
}
