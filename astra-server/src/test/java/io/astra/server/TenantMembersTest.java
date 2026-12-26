package io.astra.server;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.GroupRepresentation;
import org.keycloak.representations.idm.UserRepresentation;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Giving people roles in a tenant, against a real Keycloak. The tenants are from before the platform had the roles of a shop. */
@QuarkusTest
@TestProfile(TenantMembersTest.WithAnImpossibleRole.class)
class TenantMembersTest {

    /** The platform knows this role, and Keycloak cannot store a group with such a long name. */
    private static final String IMPOSSIBLE = "r".repeat(300);
    private static final String PASSWORD = "Tam-thoi-1";

    public static class WithAnImpossibleRole extends KeycloakProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> config = new HashMap<>(super.getConfigOverrides());
            config.put("astra.iam.tenant-roles", "admin,editor,author,reader,accountant,release-bot,cashier,store-manager," + IMPOSSIBLE);
            return config;
        }
    }

    @Inject Keycloak keycloak;

    private RealmResource realm() { return keycloak.realm("astra"); }

    /** The tenant without the groups of the two roles of a shop. */
    private void older(String tenant) {
        GroupRepresentation group = realm().getGroupByPath("/tenants/" + tenant);
        realm().groups().group(group.getId()).getSubGroups(0, 100, true).stream().filter(g -> List.of("cashier", "store-manager").contains(g.getName()))
                .forEach(g -> realm().groups().group(g.getId()).remove());
        assertEquals(List.of(), roles(tenant).stream().filter(List.of("cashier", "store-manager")::contains).toList());
    }

    private List<String> roles(String tenant) {
        return realm().groups().group(realm().getGroupByPath("/tenants/" + tenant).getId()).getSubGroups(0, 100, true).stream().map(GroupRepresentation::getName).sorted().toList();
    }

    private static String token(String username, String password) {
        return given().formParam("grant_type", "password").formParam("client_id", "astra-dev-cli").formParam("scope", "openid").formParam("username", username).formParam("password", password)
                .post(ConfigProvider.getConfig().getValue(KeycloakResource.URL_PROPERTY, String.class) + "/auth/realms/astra/protocol/openid-connect/token")
                .then().statusCode(200).extract().path("access_token");
    }

    private static Response add(String token, String tenant, String username, String role) {
        return given().auth().oauth2(token).contentType("application/json")
                .body(Map.of("username", username, "firstName", "A", "lastName", "B", "email", username + "@shop.test", "role", role, "temporaryPassword", PASSWORD))
                .post("/api/iam/tenants/{tenant}/members", tenant);
    }

    private static String someone() { return "p-" + UUID.randomUUID().toString().substring(0, 8); }

    private List<UserRepresentation> accounts(String username) { return realm().users().search(username, true); }

    private List<String> groups(String username) {
        return realm().users().get(accounts(username).getFirst().getId()).groups().stream().map(GroupRepresentation::getPath).toList();
    }

    @Test
    void aTenantFromBeforeARoleGetsItWithTheFirstPersonWhoNeedsIt() {
        older("demo-cafe");
        String platform = token("platform", "Astra@123");
        String cashier = someone();
        String id = add(platform, "demo-cafe", cashier, "cashier").then().statusCode(201).body("role", equalTo("cashier")).extract().path("userId");
        assertEquals(List.of("/tenants/demo-cafe/cashier"), groups(cashier));
        assertTrue(!roles("demo-cafe").contains("store-manager"));   // nobody asked for that one

        given().auth().oauth2(platform).contentType("application/json").body(Map.of("role", "store-manager")).put("/api/iam/tenants/demo-cafe/members/" + id)
                .then().statusCode(200).body("role", equalTo("store-manager"));
        assertEquals(List.of("/tenants/demo-cafe/store-manager"), groups(cashier));
        given().auth().oauth2(platform).get("/api/iam/tenants/demo-cafe/members").then().statusCode(200).body("username", hasItem(cashier));

        // What the token of such a person says is what a tenant made today would give them
        realm().users().get(id).resetPassword(permanent());
        given().auth().oauth2(token(cashier, PASSWORD)).get("/api/iam/me").then().statusCode(200).body("tenants.find { it.tenant == 'demo-cafe' }.roles", equalTo(List.of("store-manager")));
    }

    private static org.keycloak.representations.idm.CredentialRepresentation permanent() {
        var password = new org.keycloak.representations.idm.CredentialRepresentation();
        password.setType("password");
        password.setValue(PASSWORD);
        password.setTemporary(false);
        return password;
    }

    @Test
    void peopleAddedAtOnceShareOneGroup() throws Exception {
        String platform = token("platform", "Astra@123");
        for (int round = 0; round < 5; round++) {
            older("angkor-express");
            List<String> names = IntStream.range(0, 8).mapToObj(i -> someone()).toList();
            CyclicBarrier together = new CyclicBarrier(names.size());
            try (ExecutorService pool = Executors.newFixedThreadPool(names.size())) {
                List<Future<Response>> answers = names.stream().map(name -> pool.submit(() -> {
                    together.await();
                    return add(platform, "angkor-express", name, "cashier");
                })).toList();
                for (Future<Response> answer : answers) answer.get().then().statusCode(201).body("role", equalTo("cashier"));
            }
            assertEquals(1, roles("angkor-express").stream().filter("cashier"::equals).count());
            for (String name : names) assertEquals(List.of("/tenants/angkor-express/cashier"), groups(name));
        }
    }

    @Test
    void aRoleThatCannotBeGivenLeavesNoAccountBehind() {
        older("hanoi-express");
        String platform = token("platform", "Astra@123");
        List<String> before = roles("hanoi-express");
        String name = someone();
        add(platform, "hanoi-express", name, "boss").then().statusCode(400).body("code", equalTo("iam.role.not-allowed"));
        add(platform, "no-such-shop", name, "cashier").then().statusCode(404).body("code", equalTo("iam.tenant.not-found"));
        add(platform, "hanoi-express/admin", name, "cashier").then().statusCode(404).body("code", equalTo("iam.tenant.not-found"));   // a role is no tenant
        assertEquals(500, add(platform, "hanoi-express", name, IMPOSSIBLE).statusCode());   // refused only after the account was made
        assertEquals(List.of(), accounts(name));
        assertEquals(before, roles("hanoi-express"));
        assertEquals(List.of(), realm().groups().group(realm().getGroupByPath("/tenants/hanoi-express/admin").getId()).getSubGroups(0, 10, true));
        assertTrue(realm().groups().groups("no-such-shop", 0, 10).isEmpty());

        // Somebody who had an account keeps it, and the role they have
        add(platform, "hanoi-express", name, "accountant").then().statusCode(201);
        add(platform, "hanoi-express", name, "boss").then().statusCode(400);
        assertEquals(500, add(platform, "hanoi-express", name, IMPOSSIBLE).statusCode());
        assertEquals(List.of("/tenants/hanoi-express/accountant"), groups(name));
    }

    @Test
    void anAdministratorOfAnotherTenantAddsNobodyAndNoGroup() {
        older("saigon-express");
        String name = someone();
        add(token("john", "Astra@123"), "saigon-express", name, "cashier").then().statusCode(403);
        assertEquals(List.of(), accounts(name));
        assertTrue(!roles("saigon-express").contains("cashier"));
    }
}
