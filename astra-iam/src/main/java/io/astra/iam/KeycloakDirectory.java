package io.astra.iam;

import io.astra.kernel.security.Memberships;
import io.astra.spi.i18n.Message;
import io.astra.spi.security.Caller;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.keycloak.admin.client.CreatedResponseUtil;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.admin.client.resource.UserResource;
import org.keycloak.representations.idm.CredentialRepresentation;
import org.keycloak.representations.idm.GroupRepresentation;
import org.keycloak.representations.idm.UserRepresentation;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/**
 * Tenants and their members, stored in Keycloak as groups {@code /tenants/<tenant>/<role>}. Group
 * attributes hold tenant settings. Calls the Keycloak Admin API as the {@code astra-server} service
 * account, which holds only user and group management roles in the Astra realm.
 */
@ApplicationScoped
public class KeycloakDirectory {

    private static final Logger LOG = Logger.getLogger(KeycloakDirectory.class);

    static final String TENANTS_ROOT = "/tenants";
    static final String ATTR_NAME = "display-name";
    static final String ATTR_PUBLIC_SIGNUP = "public-signup";
    static final String ADMIN_ROLE = "admin";

    public record Tenant(String id, String name, boolean publicSignup) { }

    public record Member(String userId, String username, String email, String firstName, String lastName,
                         boolean enabled, String role) { }

    public record NewUser(String username, String email, String firstName, String lastName, String temporaryPassword) { }

    @Inject Keycloak keycloak;

    @ConfigProperty(name = "astra.iam.realm", defaultValue = "astra")
    String realmName;

    @ConfigProperty(name = "astra.iam.tenant-roles", defaultValue = "admin,editor,author,reader")
    List<String> tenantRoles;

    @ConfigProperty(name = "astra.iam.self-join-role", defaultValue = "reader")
    String selfJoinRole;

    public List<String> tenantRoles() { return tenantRoles; }

    public String selfJoinRole() { return selfJoinRole; }

    public List<Tenant> tenants() {
        GroupRepresentation root = group(TENANTS_ROOT)
                .orElseThrow(() -> new IllegalStateException("group " + TENANTS_ROOT + " is missing from realm " + realmName));
        return realm().groups().group(root.getId()).getSubGroups(0, 10_000, false).stream()
                .map(KeycloakDirectory::toTenant)
                .sorted(Comparator.comparing(Tenant::id))
                .toList();
    }

    public Optional<Tenant> tenant(String id) {
        if (id.isBlank() || id.contains("/")) return Optional.empty();   // the path of another group, such as a tenant's role
        return group(TENANTS_ROOT + "/" + id).map(KeycloakDirectory::toTenant);
    }

    /** Creates {@code /tenants/<id>} and one subgroup per tenant role. */
    public Tenant createTenant(String id, String name, boolean publicSignup) {
        if (tenant(id).isPresent()) throw IamException.conflict(Message.of("iam.tenant.exists", "tenant", id));
        GroupRepresentation root = group(TENANTS_ROOT).orElseThrow();
        GroupRepresentation rep = new GroupRepresentation();
        rep.setName(id);
        rep.setAttributes(attributes(name == null || name.isBlank() ? id : name, publicSignup));
        String tenantGroupId = createdId(realm().groups().group(root.getId()).subGroup(rep));
        for (String role : tenantRoles) {
            GroupRepresentation roleGroup = new GroupRepresentation();
            roleGroup.setName(role);
            createdId(realm().groups().group(tenantGroupId).subGroup(roleGroup));
        }
        return tenant(id).orElseThrow();
    }

    public Tenant updateTenant(String id, String name, Boolean publicSignup) {
        requireTenant(id);   // before anything is written: the path of a role leads to a group too
        GroupRepresentation g = group(TENANTS_ROOT + "/" + id).orElseThrow();
        Tenant current = toTenant(g);
        g.setAttributes(attributes(name == null || name.isBlank() ? current.name() : name,
                publicSignup == null ? current.publicSignup() : publicSignup));
        realm().groups().group(g.getId()).update(g);
        return tenant(id).orElseThrow();
    }

    public List<Member> members(String tenant) {
        requireTenant(tenant);
        List<Member> out = new ArrayList<>();
        for (String role : tenantRoles) {
            roleGroup(tenant, role).ifPresent(g -> realm().groups().group(g.getId()).members(0, 10_000, false)
                    .forEach(u -> out.add(toMember(u, role))));
        }
        out.sort(Comparator.comparing(Member::username));
        return out;
    }

    public Optional<String> findUserId(String username) {
        return realm().users().search(username, true).stream().findFirst().map(UserRepresentation::getId);
    }

    /** Creates an enabled user whose temporary password must be changed at first login. */
    public String createUser(NewUser u) {
        UserRepresentation rep = new UserRepresentation();
        rep.setUsername(u.username());
        rep.setEmail(u.email());
        rep.setFirstName(u.firstName());
        rep.setLastName(u.lastName());
        rep.setEnabled(true);
        rep.setEmailVerified(u.email() != null && !u.email().isBlank());
        String id = createdId(realm().users().create(rep));
        CredentialRepresentation cred = new CredentialRepresentation();
        cred.setType(CredentialRepresentation.PASSWORD);
        cred.setValue(u.temporaryPassword());
        cred.setTemporary(true);
        try {
            realm().users().get(id).resetPassword(cred);
        } catch (WebApplicationException e) {
            removeUnused(id, e);   // do not leave a user without a usable credential
            throw IamException.badRequest(Message.of("iam.password.rejected"));
        } catch (RuntimeException e) {   // no answer: a second attempt would find the account and give it a role, but no password
            removeUnused(id, e);
            throw e;
        }
        return id;
    }

    /**
     * Creates an account that has {@code role} in {@code tenant}. When the role cannot be given there is no account either:
     * nobody would see one that belongs to no tenant, and its password would still sign in.
     */
    public String createMember(String tenant, NewUser user, String role) {
        requireTenant(tenant);
        requireRole(role);
        String id = createUser(user);
        try {
            assignRole(tenant, id, role);
        } catch (RuntimeException e) {
            removeUnused(id, e);
            throw e;
        }
        return id;
    }

    /** Removes an account made a moment ago, unless it has a role by now: somebody else may have found it and given it one. */
    private void removeUnused(String userId, RuntimeException cause) {
        try {
            UserResource user = realm().users().get(userId);
            if (user.groups().isEmpty()) user.remove();
        } catch (RuntimeException e) {
            LOG.errorf(e, "the account %s was not completed and could not be removed", userId);
            cause.addSuppressed(e);
        }
    }

    /** The user's role in {@code tenant}, read from the directory (not from a possibly stale token). */
    public Optional<String> roleOf(String tenant, String userId) {
        String prefix = TENANTS_ROOT + "/" + tenant + "/";
        return user(userId).groups().stream()
                .map(GroupRepresentation::getPath)
                .filter(p -> p != null && p.startsWith(prefix))
                .map(p -> p.substring(prefix.length()))
                .filter(tenantRoles::contains)
                .findFirst();
    }

    /** Gives the user exactly one role in {@code tenant}, keeping at least one admin in the tenant. */
    public void assignRole(String tenant, String userId, String role) {
        requireTenant(tenant);
        requireRole(role);
        Optional<String> current = roleOf(tenant, userId);
        if (current.equals(Optional.of(role))) return;
        if (current.equals(Optional.of(ADMIN_ROLE))) guardLastAdmin(tenant, userId);
        UserResource user = user(userId);
        user.joinGroup(roleGroup(tenant, role).orElseGet(() -> addRoleGroup(tenant, role)).getId());
        current.flatMap(r -> roleGroup(tenant, r)).ifPresent(g -> user.leaveGroup(g.getId()));
    }

    public void removeMember(String tenant, String userId) {
        requireTenant(tenant);
        Optional<String> current = roleOf(tenant, userId);
        if (current.isEmpty()) throw IamException.notFound(Message.of("iam.member.not-found", "user", userId, "tenant", tenant));
        if (current.get().equals(ADMIN_ROLE)) guardLastAdmin(tenant, userId);
        UserResource user = user(userId);
        for (String role : tenantRoles) roleGroup(tenant, role).ifPresent(g -> user.leaveGroup(g.getId()));
    }

    void guardLastAdmin(String tenant, String leavingUserId) {
        Set<String> agents = memberIds(tenant, Caller.AGENT_ROLE);
        if (agents.contains(leavingUserId)) return;   // administered nothing
        Set<String> others = memberIds(tenant, ADMIN_ROLE);
        others.removeAll(agents);
        others.remove(leavingUserId);
        if (others.isEmpty()) throw IamException.conflict(Message.of("iam.tenant.last-admin", "tenant", tenant));
    }

    /** Who has the role in the tenant. An AI agent that also has the role {@link #ADMIN_ROLE} administers nothing ({@link Memberships}). */
    Set<String> memberIds(String tenant, String role) {
        Set<String> out = new HashSet<>();
        roleGroup(tenant, role).ifPresent(g -> realm().groups().group(g.getId()).members(0, 10_000, true).forEach(u -> out.add(u.getId())));
        return out;
    }

    private void requireTenant(String tenant) {
        if (tenant(tenant).isEmpty()) throw IamException.notFound(Message.of("iam.tenant.not-found", "tenant", tenant));
    }

    private void requireRole(String role) {
        if (!tenantRoles.contains(role)) throw IamException.badRequest(Message.of("iam.role.not-allowed", "roles", tenantRoles));
    }

    private Optional<GroupRepresentation> roleGroup(String tenant, String role) {
        return group(Memberships.groupPath(tenant, role));
    }

    /**
     * Adds the group of a role that the platform did not have yet when the tenant was created. The caller has checked both.
     * Of two requests at once Keycloak refuses one, which then finds the group of the other.
     */
    private GroupRepresentation addRoleGroup(String tenant, String role) {
        GroupRepresentation parent = group(TENANTS_ROOT + "/" + tenant).orElseThrow(() -> IamException.notFound(Message.of("iam.tenant.not-found", "tenant", tenant)));
        GroupRepresentation rep = new GroupRepresentation();
        rep.setName(role);
        int status;
        try (Response response = realm().groups().group(parent.getId()).subGroup(rep)) {
            status = response.getStatus();
        }
        return roleGroup(tenant, role).orElseThrow(() -> new IllegalStateException("Keycloak did not create the group of role " + role + ": HTTP " + status));
    }

    private UserResource user(String userId) {
        UserResource user = realm().users().get(userId);
        try {
            user.toRepresentation();
        } catch (WebApplicationException e) {
            if (e.getResponse().getStatus() == 404) throw IamException.notFound(Message.of("iam.user.not-found", "user", userId));
            throw e;
        }
        return user;
    }

    Optional<GroupRepresentation> group(String path) {
        try {
            return Optional.of(realm().getGroupByPath(path));
        } catch (WebApplicationException e) {
            if (e.getResponse().getStatus() == 404) return Optional.empty();
            throw e;
        }
    }

    RealmResource realm() {
        return keycloak.realm(realmName);
    }

    static String createdId(Response response) {
        try (response) {
            if (response.getStatus() == 409) throw IamException.conflict(Message.of("iam.user.exists"));
            if (response.getStatus() >= 400) {
                throw new IllegalStateException("Keycloak admin call failed: HTTP " + response.getStatus());
            }
            return CreatedResponseUtil.getCreatedId(response);
        }
    }

    private static Map<String, List<String>> attributes(String name, boolean publicSignup) {
        return Map.of(ATTR_NAME, List.of(name), ATTR_PUBLIC_SIGNUP, List.of(Boolean.toString(publicSignup)));
    }

    private static Tenant toTenant(GroupRepresentation g) {
        Map<String, List<String>> a = g.getAttributes() == null ? Map.of() : g.getAttributes();
        String name = a.getOrDefault(ATTR_NAME, List.of(g.getName())).getFirst();
        boolean publicSignup = Boolean.parseBoolean(a.getOrDefault(ATTR_PUBLIC_SIGNUP, List.of("false")).getFirst());
        return new Tenant(g.getName(), name, publicSignup);
    }

    private static Member toMember(UserRepresentation u, String role) {
        return new Member(u.getId(), u.getUsername(), u.getEmail(), u.getFirstName(), u.getLastName(),
                Boolean.TRUE.equals(u.isEnabled()), role);
    }
}
