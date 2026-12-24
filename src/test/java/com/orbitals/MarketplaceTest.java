package com.orbitals;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:marketplace;DB_CLOSE_DELAY=-1",
    "orbitals.demo-enabled=true"
})
@AutoConfigureMockMvc
class MarketplaceTest {
    @Autowired MockMvc web;
    @Autowired ObjectMapper json;

    @Test
    void requiresSessionForWorkspace() throws Exception {
        assertThat(web.perform(MockMvcRequestBuilders.get("/api/v1/workspace")).andReturn().getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    void swaggerDocumentsPublicHealthAndAuthenticatedWorkspace() throws Exception {
        var ui = web.perform(MockMvcRequestBuilders.get("/swagger-ui.html")).andReturn().getResponse();
        assertThat(ui.getRedirectedUrl()).isEqualTo("/swagger-ui/index.html");
        var page = web.perform(MockMvcRequestBuilders.get("/swagger-ui/index.html")).andReturn().getResponse();
        assertThat(page.getStatus()).isEqualTo(200);
        var response = web.perform(MockMvcRequestBuilders.get("/v3/api-docs")).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        JsonNode spec = json.readTree(response.getContentAsString());
        JsonNode configuration = spec.path("paths").path("/api/v1/configuration").path("get");
        assertThat(configuration.path("summary").asText()).isEqualTo("Check service availability");
        assertThat(configuration.has("security")).isFalse();
        JsonNode workspace = spec.path("paths").path("/api/v1/workspace").path("get");
        assertThat(workspace.path("security").get(0).has("bearerAuth")).isTrue();
        assertThat(spec.path("paths").path("/api/v1/actions").has("post")).isTrue();
        assertThat(spec.path("paths").path("/api/v1/auth/login").path("post").path("requestBody")
            .path("content").path("application/json").path("examples").has("Username")).isTrue();
        assertThat(web.perform(MockMvcRequestBuilders.get("/api/v1/configuration"))
            .andReturn().getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    void twoShopsProcessConcurrentlyThenAnOrderSettlesThroughDisputeAndPayout() throws Exception {
        String customer = login("customer");
        String fresh = login("fresh");
        String linen = login("linen");
        String rider = login("rider");
        String admin = login("admin");
        ObjectNode first = booking("fresh", "customer-order-a");
        ObjectNode second = booking("linen", "customer-order-b");
        String freshOrder;
        String linenOrder;
        try (var workers = Executors.newFixedThreadPool(2)) {
            var one = workers.submit(() -> post(customer, first, 200));
            var two = workers.submit(() -> post(customer, second, 200));
            one.get();
            two.get();
            JsonNode freshQueue = get(fresh);
            JsonNode linenQueue = get(linen);
            assertThat(freshQueue.path("orders").size()).isEqualTo(1);
            assertThat(freshQueue.path("analytics").path("days").get(29).path("pending").asInt()).isEqualTo(1);
            assertThat(linenQueue.path("orders").size()).isEqualTo(1);
            freshOrder = freshQueue.path("orders").get(0).path("id").asText();
            linenOrder = linenQueue.path("orders").get(0).path("id").asText();
            post(linen, action("accept", freshOrder), 404);
            post(customer, action("accept", freshOrder), 403);
            assertThat(post(customer, first, 200).path("orders").size()).isEqualTo(2);
            var acceptFresh = workers.submit(() -> post(fresh, action("accept", freshOrder), 200));
            var acceptLinen = workers.submit(() -> post(linen, action("accept", linenOrder), 200));
            assertThat(order(acceptFresh.get(), freshOrder).path("status").asText()).isEqualTo("accepted");
            assertThat(order(acceptLinen.get(), linenOrder).path("status").asText()).isEqualTo("accepted");
        }
        JsonNode open = order(get(rider), freshOrder);
        assertThat(open.has("address")).isFalse();
        assertThat(open.has("otp")).isFalse();
        String pickup = open.path("jobs").get(0).path("id").asText();
        post(rider, action("claim", freshOrder).put("job", pickup), 200);
        post(rider, action("claim", freshOrder).put("job", pickup), 409);
        String pickupCode = order(get(customer), freshOrder).path("pickupOtp").asText();
        post(rider, action("pickup", freshOrder).put("job", pickup).put("proof", pickupCode), 200);

        post(rider, action("dropAtLaundry", freshOrder).put("job", pickup)
            .put("proof", get(fresh).path("orders").get(0).path("laundryOtp").asText()), 200);
        ObjectNode intake = action("intake", freshOrder);
        intake.putArray("quantities").add(4);
        JsonNode processing = order(post(fresh, intake, 200), freshOrder);
        assertThat(processing.path("invoice").asText()).isEqualTo("INV-000001");
        assertThat(processing.path("total").asInt()).isEqualTo(2400);
        JsonNode ready = order(post(fresh, action("ready", freshOrder), 200), freshOrder);
        String delivery = ready.path("jobs").get(1).path("id").asText();
        post(admin, action("assign", freshOrder).put("job", delivery), 200);
        post(rider, action("dispatch", freshOrder).put("job", delivery)
            .put("proof", order(get(fresh), freshOrder).path("collectionOtp").asText()), 200);
        post(rider, action("deliver", freshOrder).put("job", delivery).put("proof", "wrong"), 400);
        String otp = order(get(customer), freshOrder).path("otp").asText();
        post(rider, action("deliver", freshOrder).put("job", delivery).put("proof", otp), 200);
        assertThat(get(fresh).path("balance").asInt()).isZero();
        assertThat(get(fresh).path("analytics").path("lifetimeEarnings").asInt()).isZero();

        post(customer, action("issue", freshOrder).put("reason", "Garment damaged"), 200);
        post(customer, action("complete", freshOrder), 409);
        post(admin, action("resolve", freshOrder).put("reason", "Partial credit agreed").put("amount", 200), 200);
        assertThat(get(customer).path("balance").asInt()).isEqualTo(200);
        JsonNode freshWallet = get(fresh);
        assertThat(freshWallet.path("balance").asInt()).isEqualTo(1408);
        JsonNode analytics = freshWallet.path("analytics");
        assertThat(analytics.path("lifetimeEarnings").asInt()).isEqualTo(1408);
        assertThat(analytics.path("days").size()).isEqualTo(30);
        assertThat(analytics.path("days").get(29).path("completed").asInt()).isEqualTo(1);
        assertThat(analytics.path("days").get(29).path("pending").asInt()).isZero();
        assertThat(analytics.path("days").get(29).path("earnings").asInt()).isEqualTo(1408);
        assertThat(get(linen).path("analytics").path("lifetimeEarnings").asInt()).isZero();
        assertThat(get(customer).has("analytics")).isFalse();
        String today = analytics.path("days").get(29).path("date").asText();
        var daily = web.perform(MockMvcRequestBuilders.get("/api/v1/analytics").param("from", today).param("to", today)
            .header("Authorization", "Bearer " + fresh)).andReturn().getResponse();
        assertThat(daily.getStatus()).isEqualTo(200);
        JsonNode filtered = json.readTree(daily.getContentAsString()).path("days");
        assertThat(filtered.size()).isEqualTo(1);
        assertThat(filtered.get(0).path("earnings").asInt()).isEqualTo(1408);
        assertThat(web.perform(MockMvcRequestBuilders.get("/api/v1/analytics").param("from", today).param("to", today)
            .header("Authorization", "Bearer " + customer)).andReturn().getResponse().getStatus()).isEqualTo(403);
        assertThat(web.perform(MockMvcRequestBuilders.get("/api/v1/analytics").param("from", "2000-01-01").param("to", today)
            .header("Authorization", "Bearer " + fresh)).andReturn().getResponse().getStatus()).isEqualTo(400);
        assertThat(get(linen).path("balance").asInt()).isZero();
        assertThat(get(rider).path("balance").asInt()).isEqualTo(600);
        post(customer, action("review", freshOrder).put("business", 4).put("rider", 5), 200);
        post(customer, action("review", freshOrder).put("business", 4).put("rider", 5), 400);
        JsonNode payout = post(fresh, action("withdraw", ""), 200).path("payouts").get(0);
        assertThat(payout.path("amount").asInt()).isEqualTo(1408);
        ObjectNode approval = action("approvePayout", "").put("payout", payout.path("id").asText());
        post(admin, approval, 200);
        post(admin, approval, 400);
        assertThat(get(fresh).path("balance").asInt()).isZero();
        assertThat(get(fresh).path("analytics").path("lifetimeEarnings").asInt()).isEqualTo(1408);

        post(customer, action("cancel", linenOrder), 200);
        assertThat(get(customer).path("balance").asInt()).isEqualTo(2450);
        assertThat(get(admin).path("orders").size()).isEqualTo(2);
        assertThat(get(admin).path("audit").size()).isGreaterThan(10);
    }

    private ObjectNode booking(String shop, String request) {
        ObjectNode data = action("place", "").put("shop", shop).put("requestId", request)
            .put("address", "22 Main Street").put("pickupAt", Instant.now().plusSeconds(7200).toString());
        data.putArray("items").addObject().put("id", "wash").put("quantity", 3);
        return data;
    }

    private JsonNode order(JsonNode data, String id) {
        for (JsonNode item : data.path("orders")) {
            if (id.equals(item.path("id").asText())) return item;
        }
        throw new AssertionError("Missing order " + id);
    }

    private ObjectNode action(String action, String id) {
        return json.createObjectNode().put("action", action).put("id", id);
    }

    private String login(String demo) throws Exception {
        var response = web.perform(MockMvcRequestBuilders.post("/api/v1/demo-session")
            .contentType("application/json").content(json.createObjectNode().put("account", demo).toString()))
            .andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        return json.readTree(response.getContentAsString()).path("token").asText();
    }

    private JsonNode get(String token) throws Exception {
        var response = web.perform(MockMvcRequestBuilders.get("/api/v1/workspace")
            .header("Authorization", "Bearer " + token)).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        return json.readTree(response.getContentAsString());
    }

    private JsonNode post(String token, ObjectNode input, int expected) throws Exception {
        var response = web.perform(MockMvcRequestBuilders.post("/api/v1/actions")
            .header("Authorization", "Bearer " + token).contentType("application/json").content(input.toString()))
            .andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(expected);
        return json.readTree(response.getContentAsString());
    }
}
