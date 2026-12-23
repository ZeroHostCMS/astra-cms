package io.astra.kernel.tenant;

import jakarta.enterprise.context.RequestScoped;

import java.time.ZoneId;
import java.util.Locale;
import java.util.Set;

/**
 * Per-request holder populated by {@link TenantResolverFilter}. Resources bind this into the
 * {@link io.astra.spi.tenant.TenantContext} scoped value around their service calls.
 */
@RequestScoped
public class TenantRequest {

    private String tenantId;
    private String userId;
    private Set<String> roles = Set.of();
    private Locale locale;
    private ZoneId displayZone;

    public String tenantId() { return tenantId; }
    /** Stable subject identifier of the authenticated user (the token's {@code sub}). */
    public String userId() { return userId; }
    /** The user's roles in {@link #tenantId()}. */
    public Set<String> roles() { return roles; }

    /** The language negotiated for this request; null only before the filters ran. */
    public Locale locale() { return locale; }
    /** The zone the caller wants date-times shown in, or null. */
    public ZoneId displayZone() { return displayZone; }

    public void locale(Locale locale) { this.locale = locale; }
    public void displayZone(ZoneId zone) { this.displayZone = zone; }
    void tenantId(String tenantId) { this.tenantId = tenantId; }
    void userId(String userId) { this.userId = userId; }
    void roles(Set<String> roles) { this.roles = Set.copyOf(roles); }
}
