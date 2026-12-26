package io.astra.server;

import com.sun.net.httpserver.HttpServer;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.parsing.Parser;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.GroupRepresentation;
import org.keycloak.representations.idm.UserRepresentation;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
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
    private static final String LOST = "Lost-on-the-way-1";

    public static class WithAnImpossibleRole extends KeycloakProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> config = new HashMap<>(super.getConfigOverrides());
            config.put("astra.iam.tenant-roles", "admin,editor,author,reader,accountant,release-bot,cashier,store-manager," + IMPOSSIBLE);
            return config;
        }

        @Override
        public List<TestResourceEntry> testResources() { return List.of(new TestResourceEntry(KeycloakBehindALine.class)); }
    }

    /** A real Keycloak that the server reaches through a line which breaks whenever {@link #LOST} is to be set as a password. */
    public static class KeycloakBehindALine extends KeycloakResource {

        private HttpServer line;

        @Override
        public Map<String, String> start() {
            Map<String, String> config = new HashMap<>(super.start());
            URI keycloak = URI.create(config.get(URL_PROPERTY));
            HttpClient client = HttpClient.newHttpClient();
            try {
                line = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            line.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            line.createContext("/", exchange -> {
                try (exchange) {
                    byte[] body = exchange.getRequestBody().readAllBytes();
                    if (new String(body, StandardCharsets.UTF_8).contains(LOST)) return;   // closes the connection without an answer
                    HttpRequest.Builder request = HttpRequest.newBuilder(keycloak.resolve(exchange.getRequestURI())).method(exchange.getRequestMethod(), HttpRequest.BodyPublishers.ofByteArray(body));
                    for (String name : List.of("Authorization", "Content-Type", "Accept")) {
                        if (exchange.getRequestHeaders().containsKey(name)) request.header(name, exchange.getRequestHeaders().getFirst(name));
                    }
                    HttpResponse<byte[]> answer = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                    for (String name : List.of("Content-Type", "Location")) answer.headers().firstValue(name).ifPresent(value -> exchange.getResponseHeaders().set(name, value));
                    exchange.sendResponseHeaders(answer.statusCode(), answer.body().length == 0 ? -1 : answer.body().length);
                    if (answer.body().length > 0) exchange.getResponseBody().write(answer.body());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            line.start();
            config.put("quarkus.keycloak.admin-client.server-url", "http://localhost:" + line.getAddress().getPort() + "/auth");
            return config;
        }

        @Override
        public void stop() {
            if (line != null) line.stop(0);
            super.stop();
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

    private static Response add(String token, String tenant, String username, String role) { return add(token, tenant, username, role, PASSWORD); }

    private static Response add(String token, String tenant, String username, String role, String password) {
        return given().auth().oauth2(token).contentType("application/json")
                .body(Map.of("username", username, "firstName", "A", "lastName", "B", "email", username + "@shop.test", "role", role, "temporaryPassword", password))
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

    /** The step that the upgrade notes ask for where an identity provider manages the people. */
    @Test
    void anIdentityProviderCanAssignANewRoleOnceSomebodyHasIt() {
        String scim = ScimTest.clientToken("scim-globex");   // globex has no role of a shop in the realm file
        String user = "urn:ietf:params:scim:schemas:core:2.0:User";
        String name = someone();
        String id = scim(scim).body(Map.of("schemas", List.of(user), "userName", name, "active", true)).post("/scim/v2/Users").then().statusCode(201).extract().path("id");
        cashiers(scim).then().statusCode(200).body("totalResults", equalTo(0));

        add(token("platform", "Astra@123"), "globex", someone(), "cashier").then().statusCode(201);
        String group = cashiers(scim).then().statusCode(200).body("totalResults", equalTo(1)).extract().path("Resources[0].id");
        scim(scim).body(Map.of("schemas", List.of("urn:ietf:params:scim:api:messages:2.0:PatchOp"), "Operations", List.of(Map.of("op", "add", "path", "members", "value", List.of(Map.of("value", id))))))
                .patch("/scim/v2/Groups/" + group).then().statusCode(200);
        assertTrue(groups(name).contains("/tenants/globex/cashier"));
    }

    private static RequestSpecification scim(String token) {
        RestAssured.registerParser("application/scim+json", Parser.JSON);
        return given().auth().oauth2(token).contentType("application/scim+json; charset=UTF-8").accept("application/scim+json");
    }

    private static Response cashiers(String token) { return scim(token).queryParam("filter", "displayName eq \"cashier\"").get("/scim/v2/Groups"); }

    @Test
    void aRoleIsNoTenantThatCouldBeChanged() {
        given().auth().oauth2(token("platform", "Astra@123")).contentType("application/json").body(Map.of("name", "Changed", "publicSignup", true))
                .put("/api/iam/tenants/{tenant}", "hanoi-express/admin").then().statusCode(404).body("code", equalTo("iam.tenant.not-found"));
        Map<String, List<String>> attributes = realm().getGroupByPath("/tenants/hanoi-express/admin").getAttributes();
        assertTrue(attributes == null || attributes.isEmpty(), "written: " + attributes);
    }

    @Test
    void anAccountWhosePasswordWasLostOnTheWayDoesNotStay() {
        String platform = token("platform", "Astra@123");
        String name = someone();
        assertEquals(500, add(platform, "demo-cafe", name, "accountant", LOST).statusCode());
        assertEquals(List.of(), accounts(name));
        add(platform, "demo-cafe", name, "accountant").then().statusCode(201);   // made anew, and with a password
        assertEquals(List.of("password"), realm().users().get(accounts(name).getFirst().getId()).credentials().stream().map(c -> c.getType()).toList());
    }

    private void subGroup(String parent, String name) {
        GroupRepresentation group = new GroupRepresentation();
        group.setName(name);
        realm().groups().group(parent).subGroup(group).close();
    }

    /** An agent with the role admin administers nothing, so it is not the admin that a tenant has to keep. */
    @Test
    void anAgentIsNotTheLastAdministrator() {
        String platform = token("platform", "Astra@123");
        String shop = "shop-" + UUID.randomUUID().toString().substring(0, 8);
        String tenants = realm().getGroupByPath("/tenants").getId();   // not through the API, which would also make the role that cannot be made
        subGroup(tenants, shop);
        for (String role : List.of("admin", "reader", "release-bot")) subGroup(realm().getGroupByPath("/tenants/" + shop).getId(), role);
        String members = "/api/iam/tenants/" + shop + "/members/";
        String person = add(platform, shop, someone(), "admin").then().statusCode(201).extract().path("userId");
        String bot = someone();
        String agent = add(platform, shop, bot, "release-bot").then().statusCode(201).extract().path("userId");
        realm().users().get(agent).joinGroup(realm().getGroupByPath("/tenants/" + shop + "/admin").getId());   // by hand, in Keycloak
        realm().users().get(agent).resetPassword(permanent());
        given().auth().oauth2(token(bot, PASSWORD)).get(members).then().statusCode(403).body("code", equalTo("iam.tenant.admin-required"));

        given().auth().oauth2(platform).delete(members + person).then().statusCode(409).body("code", equalTo("iam.tenant.last-admin"));
        given().auth().oauth2(platform).contentType("application/json").body(Map.of("role", "reader")).put(members + person).then().statusCode(409);
        given().auth().oauth2(platform).delete(members + agent).then().statusCode(204);
        add(platform, shop, someone(), "admin").then().statusCode(201);
        given().auth().oauth2(platform).delete(members + person).then().statusCode(204);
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
