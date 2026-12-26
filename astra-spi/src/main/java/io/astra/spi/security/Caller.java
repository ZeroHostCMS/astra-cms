package io.astra.spi.security;

import java.util.Set;

/** Who is calling, for app code that answers per person (for example "my alerts"): empty outside a signed-in request. */
public interface Caller {

    /** The tenant role of an AI agent's own account. */
    String AGENT_ROLE = "release-bot";

    /** The signed-in user's stable identifier, or {@code null} for background work. */
    String userId();

    /** The user's roles in the current tenant. */
    Set<String> roles();

    /** Whether an AI agent is calling with an account of its own, whatever other roles that account was given. */
    default boolean isAgent() { return roles().contains(AGENT_ROLE); }
}
