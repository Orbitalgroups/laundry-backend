package com.orbitals;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:registered;DB_CLOSE_DELAY=-1",
    "orbitals.demo-enabled=false",
    "orbitals.admin-email=ops@example.test",
    "orbitals.admin-password=example-admin-password"
})
@AutoConfigureMockMvc
class RegisteredMarketplaceTest {
    @Autowired MockMvc web;
    @Autowired ObjectMapper json;
    @Autowired Marketplace marketplace;

    @Test
    void registeredCustomerShopStaffAndTwoRidersCompleteAnOrder() throws Exception {
        JsonNode sample = webPost("/demo-session", "", obj().put("account", "admin"), 404);
        assertThat(sample.path("error").asText()).contains("disabled");
        String admin = token(webPost("/auth/login", "", obj().put("email", "ops@example.test")
            .put("password", "example-admin-password"), 200));
        String dallasPath = "/api/v1/admin/dallas-directory";
        assertThat(web.perform(get(dallasPath)).andReturn().getResponse().getStatus()).isEqualTo(401);
        var directoryReply = web.perform(get(dallasPath).header("Authorization", "Bearer " + admin))
            .andReturn().getResponse();
        assertThat(directoryReply.getStatus()).isEqualTo(200);
        assertThat(json.readTree(directoryReply.getContentAsString()).path("locations").size()).isEqualTo(73);
        String prospect = "dallas-001";
        String outreachNote = "Confirm services and turnaround. ".repeat(15);
        action(admin, "saveDallasOutreach", obj().put("id", prospect).put("status", "Contacted").put("note", outreachNote), 200);
        var filtered = web.perform(get(dallasPath).param("q", "davis faulkner").param("zip", "75208")
                .param("city", "Dallas").param("region", "TX").param("status", "Contacted").header("Authorization", "Bearer " + admin))
            .andReturn().getResponse();
        assertThat(filtered.getStatus()).isEqualTo(200);
        JsonNode listings = json.readTree(filtered.getContentAsString()).path("locations");
        assertThat(listings.size()).isEqualTo(1);
        assertThat(listings.get(0).path("id").asText()).isEqualTo(prospect);
        assertThat(listings.get(0).path("note").asText()).isEqualTo(outreachNote.strip());
        ObjectNode operator = registration("admin", "operator@example.test").put("password", "Example-operator9!")
            .put("confirmPassword", "Example-operator9!");
        webPost("/auth/register", "", operator, 400);
        String platformInvite = webPost("/auth/staff-invites", admin, obj().put("email", "operator@example.test"), 200).path("code").asText();
        webPost("/auth/register", "", operator.deepCopy().put("role", "staff").put("invite", platformInvite), 400);
        webPost("/auth/register", "", operator.put("invite", platformInvite).put("username", "test-operator"), 201);
        String secondAdmin = signIn("test-operator", "Example-operator9!", "admin");
        webPost("/auth/register", "", operator, 400);
        webPost("/auth/register", "", registration("customer", "customer@example.test").put("username", "test-customer"), 201);
        ObjectNode mobileLogin = obj().put("username", "customer@example.test").put("password", "example-user-password");
        webPost("/auth/login", "", mobileLogin.put("expectedRole", "rider"), 403);
        String customer = token(webPost("/auth/login", "", mobileLogin.put("expectedRole", "customer"), 200));
        assertThat(signIn("test-customer", "example-user-password", "customer")).isNotBlank();
        assertThat(web.perform(get("/api/v1/admin/directory").header("Authorization", "Bearer " + customer))
            .andReturn().getResponse().getStatus()).isEqualTo(403);
        var directory = web.perform(get("/api/v1/admin/directory").header("Authorization", "Bearer " + secondAdmin))
            .andReturn().getResponse();
        assertThat(directory.getStatus()).isEqualTo(200);
        assertThat(directory.getContentAsString()).contains("customer@example.test", "operator@example.test").doesNotContain("password_hash");
        String otherCustomer = token(register("customer", "other@example.test"));
        ObjectNode shopRegistration = registration("business", "laundry@example.test").put("username", "fresh-owner")
            .put("firstName", "Jamie").put("lastName", "Adebayo").put("phone", "+234 801 234 5678").put("address", "10 Laundry Lane, Dallas, TX 75201")
            .put("password", "Example-user-password9!").put("confirmPassword", "Example-user-password9!");
        shopRegistration.remove("district");
        webPost("/auth/register", "", shopRegistration.deepCopy().put("confirmPassword", "wrong"), 400);
        webPost("/auth/register", "", shopRegistration.deepCopy().put("password", "onlylowercase")
            .put("confirmPassword", "onlylowercase"), 400);
        webPost("/auth/register", "", shopRegistration.deepCopy().put("phone", "invalid"), 400);
        JsonNode registeredShop = webPost("/auth/register", "", shopRegistration, 201);
        String shop = registeredShop.path("profile").path("tenant").asText();
        String owner = signIn("laundry@example.test", "Example-user-password9!", "business");
        JsonNode signedIn = webPost("/auth/login", "", obj().put("username", "Fresh-Owner")
            .put("password", "Example-user-password9!"), 200);
        assertThat(signedIn.path("profile").path("tenant").asText()).isEqualTo(shop);
        assertThat(webPost("/auth/login", "", obj().put("username", "laundry@example.test")
            .put("password", "Example-user-password9!"), 200).path("profile").path("tenant").asText()).isEqualTo(shop);
        webPost("/auth/register", "", registration("business", "duplicate@example.test").put("username", "FRESH-OWNER"), 409);
        JsonNode signedInWorkspace = workspace(token(signedIn));
        assertThat(signedInWorkspace.path("shops").get(0).path("id").asText()).isEqualTo(shop);
        assertThat(signedInWorkspace.path("profile").path("firstName").asText()).isEqualTo("Jamie");
        assertThat(workspace(customer).path("shops").isEmpty()).isTrue();
        assertThat(workspace(owner).path("shops").get(0).path("verified").asBoolean()).isFalse();

        String invite = webPost("/auth/staff-invites", owner, obj().put("email", "staff@example.test"), 200).path("code").asText();
        webPost("/auth/register", "", registration("staff", "wrong@example.test").put("invite", invite), 400);
        String staff = token(webPost("/auth/register", "", registration("staff", "staff@example.test").put("invite", invite), 201));
        webPost("/auth/register", "", registration("staff", "staff@example.test").put("invite", invite), 400);
        webPost("/auth/staff-invites", staff, obj().put("email", "different@example.test"), 403);
        assertThat(web.perform(get("/api/v1/auth/team").header("Authorization", "Bearer " + owner))
            .andReturn().getResponse().getContentAsString()).contains("staff@example.test");
        assertThat(web.perform(get("/api/v1/auth/team").header("Authorization", "Bearer " + staff))
            .andReturn().getResponse().getStatus()).isEqualTo(403);
        action(staff, "withdraw", obj(), 403);
        action(staff, "catalog", obj().put("operation", "add"), 403);
        JsonNode changed = action(owner, "catalog", obj().put("operation", "add")
            .put("name", "Shirt").put("serviceType", "Wash & iron").put("unit", "shirt").put("price", 450), 200);
        assertThat(changed.path("shops").get(0).path("services").size()).isEqualTo(1);
        String serviceId = changed.path("shops").get(0).path("services").get(0).path("id").asText();

        JsonNode registeredPickup = webPost("/auth/register", "", registration("rider", "pickup@example.test").put("username", "pickup-rider"), 201);
        JsonNode registeredDelivery = register("rider", "delivery@example.test");
        String pickup = signIn("pickup-rider", "Dallas-rider9!", "rider");
        String delivery = signIn("delivery@example.test", "Dallas-rider9!", "rider");
        String pickupRider = registeredPickup.path("profile").path("id").asText();
        String deliveryRider = registeredDelivery.path("profile").path("id").asText();
        action(pickup, "availability", obj().put("available", true), 400);
        ObjectNode directoryApproval = obj().put("partner", shop).put("kind", "shop")
            .put("directoryLocation", prospect).put("verified", true);
        action(admin, "verify", directoryApproval.deepCopy(), 400);
        action(admin, "saveDallasOutreach", obj().put("id", prospect).put("shop", shop)
            .put("status", "Contacted").put("note", outreachNote), 200);
        action(admin, "saveDallasOutreach", obj().put("id", "dallas-002").put("shop", shop)
            .put("status", "Contacted"), 400);
        action(admin, "verify", directoryApproval.deepCopy(), 400);
        assertThat(workspace(customer).path("shops").isEmpty()).isTrue();
        ObjectNode setup = obj().put("address", "10 Laundry Lane, Dallas, TX 75201").put("hours", "Mon–Sat 8 am to 7 pm")
            .put("district", "Central").put("postalCode", "75201").put("operatingDays", "Mon–Sat")
            .put("opens", "08:00").put("closes", "19:00").put("description", "Local wash and iron");
        setup.putObject("shopPin").put("lat", 6.50).put("lon", 3.40);
        var prices = setup.putArray("services");
        for (JsonNode service : changed.path("shops").get(0).path("services")) {
            prices.addObject().put("id", service.path("id").asText()).put("price", service.path("price").asInt());
        }
        action(owner, "storefront", setup, 200);
        assertThat(action(owner, "submitApproval", obj(), 200).path("shops").get(0)
            .path("approvalSubmittedAt").asText()).isNotBlank();
        action(admin, "verify", directoryApproval, 200);
        assertThat(workspace(customer).path("shops").size()).isEqualTo(1);
        assertThat(workspace(customer).path("shops").get(0).path("postalCode").asText()).isEqualTo("75201");
        assertThat(workspace(customer).path("shops").get(0).path("description").asText()).isEqualTo("Local wash and iron");
        ObjectNode profile = obj().put("firstName", "Alex").put("lastName", "Morgan").put("phone", "+1 (214) 555-0100");
        profile.putObject("location").put("state", "tx").put("area", "Dallas").put("zip", "75201");
        webPost("/customer/profile", pickup, profile, 403);
        JsonNode savedProfile = webPost("/customer/profile", customer, profile, 200);
        assertThat(savedProfile.path("location").path("state").asText()).isEqualTo("TX");
        assertThat(savedProfile.path("phone").asText()).isEqualTo("+12145550100");
        ObjectNode invalidState = obj();
        invalidState.putObject("location").put("state", "ZZ");
        webPost("/customer/profile", customer, invalidState, 400);
        ObjectNode edit = obj();
        edit.putObject("location").put("zip", "bad ZIP");
        webPost("/customer/profile", customer, edit, 400);
        edit.withObjectProperty("location").put("zip", "75254-1234");
        assertThat(webPost("/customer/profile", customer, edit, 200).path("firstName").asText()).isEqualTo("Alex");

        String discover = "/api/v1/laundries";
        var request = get(discover).param("size", "1").param("q", "laundry lane")
            .header("Authorization", "Bearer " + customer);
        var firstPage = web.perform(request).andReturn().getResponse();
        assertThat(firstPage.getStatus()).isEqualTo(200);
        JsonNode result = json.readTree(firstPage.getContentAsString());
        assertThat(result.path("location").path("area").asText()).isEqualTo("Dallas");
        assertThat(result.path("location").path("zip").asText()).isEmpty();
        assertThat(result.path("total").asInt()).isEqualTo(1);
        assertThat(result.path("laundries").get(0).path("id").asText()).isEqualTo(shop);
        assertThat(result.path("laundries").get(0).has("owner")).isFalse();
        assertThat(result.path("hasNext").asBoolean()).isFalse();
        for (var filter : java.util.Map.of("state", "NY", "area", "Houston", "zip", "75254", "page", "1").entrySet()) {
            var filteredPage = web.perform(get(discover).param(filter.getKey(), filter.getValue())
                .header("Authorization", "Bearer " + customer)).andReturn().getResponse();
            assertThat(filteredPage.getStatus()).isEqualTo(200);
            assertThat(json.readTree(filteredPage.getContentAsString()).path("laundries").isEmpty()).isTrue();
        }

        ObjectNode availability = obj().put("operation", "availability").put("service", serviceId);
        action(owner, "catalog", availability.deepCopy().put("offered", false), 200);
        assertThat(workspace(customer).path("shops").isEmpty()).isTrue();
        action(owner, "catalog", availability.deepCopy().put("offered", true), 200);
        for (String rider : new String[]{pickupRider, deliveryRider}) {
            action(admin, "verify", obj().put("partner", rider).put("kind", "rider").put("verified", true), 200);
        }
        action(pickup, "availability", obj().put("available", true).put("serviceArea", "Dallas"), 200);
        action(delivery, "availability", obj().put("available", false), 200);
        action(customer, "saveAddress", obj().put("address", "22 Main Street, Dallas, TX 75201"), 200);
        assertThat(workspace(otherCustomer).path("addresses").isEmpty()).isTrue();

        ObjectNode basket = obj().put("shop", shop).put("requestId", "registered-order")
            .put("pickupAt", Instant.now().plusSeconds(3600).toString()).put("address", "22 Main Street, Dallas, TX 75201")
            .put("deliveryAddress", "55 Second Street, Dallas, TX 75201");
        basket.putObject("pickupPin").put("lat", 6.45).put("lon", 3.39);
        basket.putObject("deliveryPin").put("lat", 6.47).put("lon", 3.41);
        basket.putArray("items").addObject().put("id", serviceId).put("quantity", 2);
        JsonNode placed = action(customer, "place", basket, 200).path("orders").get(0);
        assertThat(web.perform(get(dallasPath).header("Authorization", "Bearer " + customer))
            .andReturn().getResponse().getStatus()).isEqualTo(403);
        action(customer, "saveDallasOutreach", obj().put("id", prospect).put("status", "Interested"), 403);
        assertThat(workspace(customer).path("shops").toString()).doesNotContain("Faulkner");
        String id = placed.path("id").asText();
        assertThat(placed.has("otp")).isFalse();
        assertThat(placed.has("pickupOtp")).isFalse();
        assertThat(workspace(otherCustomer).path("orders").isEmpty()).isTrue();
        assertThat(workspace(owner).path("orders").get(0).has("otp")).isFalse();
        ObjectNode order = obj().put("id", id);
        JsonNode accepted = action(staff, "accept", order.deepCopy(), 200).path("orders").get(0);
        String firstJob = accepted.path("jobs").get(0).path("id").asText();
        assertThat(workspace(delivery).path("orders").isEmpty()).isTrue();
        action(delivery, "availability", obj().put("available", true).put("serviceArea", "Dallas"), 200);
        assertThat(workspace(delivery).path("orders").get(0).path("jobs").get(0).path("id").asText()).isEqualTo(firstJob);
        ObjectNode claim = order.deepCopy().put("job", firstJob).put("action", "claim");
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> claimStatus(pickup, claim));
            var second = executor.submit(() -> claimStatus(delivery, claim));
            assertThat(java.util.List.of(first.get(), second.get())).containsExactlyInAnyOrder(200, 409);
        }
        ObjectNode release = order.deepCopy().put("job", firstJob).put("reason", "Rider requested reassignment");
        action(staff, "releaseJob", release.deepCopy(), 403);
        action(secondAdmin, "releaseJob", release, 200);
        ObjectNode assist = order.deepCopy().put("job", firstJob);
        action(secondAdmin, "assistDispatch", assist.deepCopy(), 403);
        JsonNode plan = workspace(admin).path("dispatchPlan");
        assertThat(plan).isNotEmpty();
        action(admin, "assistBatch", obj().set("plan", json.createArrayNode()), 409);
        JsonNode assisted = action(admin, "assistBatch", obj().set("plan", plan), 200);
        assertThat(assisted.path("orders").get(0).path("jobs").get(0).path("status").asText()).isEqualTo("assigned");
        action(admin, "releaseJob", release.deepCopy(), 200);
        action(secondAdmin, "assign", order.deepCopy().put("job", firstJob).put("rider", pickupRider), 200);
        JsonNode assignedPickup = workspace(admin).path("orders").get(0).path("jobs").get(0);
        Instant deadline = Instant.parse(assignedPickup.path("arrivalDeadline").asText());
        assertThat(deadline).isEqualTo(Instant.parse(placed.path("pickupAt").asText()).plusSeconds(1200));
        marketplace.sweepDispatchTimeouts(deadline.minusSeconds(300));
        assertThat(workspace(pickup).path("notices").toString()).contains("Confirm arrival before the pickup deadline");
        assertThat(workspace(customer).path("notices").toString()).contains("Pickup is still pending");
        marketplace.sweepDispatchTimeouts(deadline);
        JsonNode reopened = workspace(admin).path("orders").get(0).path("jobs").get(0);
        assertThat(reopened.path("status").asText()).isEqualTo("open");
        String timeoutId = reopened.path("timeoutHistory").get(0).path("id").asText();
        assertThat(reopened.path("timeoutHistory").get(0).path("reason").asText()).isEqualTo("arrival not confirmed");
        assertThat(workspace(customer).path("orders").get(0).path("jobs").get(0).has("timeoutHistory")).isFalse();
        assertThat(workspace(pickup).path("orders").isEmpty()).isTrue();
        assertThat(workspace(delivery).path("orders").get(0).path("jobs").get(0).path("status").asText()).isEqualTo("open");
        action(pickup, "claim", order.deepCopy().put("job", firstJob), 400);
        ObjectNode correction = order.deepCopy().put("job", firstJob).put("timeout", timeoutId).put("reason", "Pilot coverage exception");
        action(secondAdmin, "correctTimeout", correction.deepCopy(), 403);
        action(admin, "correctTimeout", correction, 200);
        action(secondAdmin, "assign", order.deepCopy().put("job", firstJob).put("rider", pickupRider), 200);
        action(pickup, "arrive", order.deepCopy().put("job", firstJob), 200);
        action(secondAdmin, "supportNote", order.deepCopy().put("reason", "Private support record"), 200);
        assertThat(workspace(customer).path("orders").get(0).has("supportNotes")).isFalse();
        assertThat(workspace(secondAdmin).path("orders").get(0).path("supportNotes").size()).isEqualTo(1);
        action(staff, "issue", order.deepCopy().put("reason", "Clarify garment care"), 200);
        action(secondAdmin, "closeIssue", order.deepCopy().put("issue", 0).put("reason", "Care notes confirmed"), 200);
        assertThat(workspace(delivery).path("orders").isEmpty()).isTrue();
        action(pickup, "pickup", order.deepCopy().put("job", firstJob).put("proof", "wrong"), 400);
        ObjectNode position = order.deepCopy().put("job", firstJob).put("lat", 6.45).put("lon", 3.39).put("accuracy", 20);
        String tracking = "/api/v1/orders/" + id + "/tracking";
        var prior = web.perform(get(tracking).header("Authorization", "Bearer " + customer)).andReturn().getResponse();
        assertThat(prior.getStatus()).isEqualTo(200);
        String etag = prior.getHeader("ETag");
        assertThat(etag).isNotBlank();
        assertThat(web.perform(get(tracking).header("Authorization", "Bearer " + customer).header("If-None-Match", etag))
            .andReturn().getResponse().getStatus()).isEqualTo(304);
        assertThat(web.perform(get(tracking).header("Authorization", "Bearer " + otherCustomer).header("If-None-Match", etag))
            .andReturn().getResponse().getStatus()).isEqualTo(404);
        String locationPath = "/orders/" + id + "/jobs/" + firstJob + "/location";
        webPost(locationPath, owner, obj().put("lat", 6.45).put("lon", 3.39), 403);
        webPost(locationPath, pickup, obj().put("lat", 6.45).put("lon", 3.39).put("accuracy", 20), 204);
        var after = web.perform(get(tracking).header("Authorization", "Bearer " + customer).header("If-None-Match", etag))
            .andReturn().getResponse();
        assertThat(after.getStatus()).isEqualTo(200);
        assertThat(after.getHeader("ETag")).isNotEqualTo(etag);
        assertThat(json.readTree(after.getContentAsString()).path("jobs").get(0).path("location").path("lat").asDouble())
            .isEqualTo(6.45);
        assertThat(after.getContentAsString()).doesNotContain("\"shops\"");
        assertThat(workspace(owner).path("orders").get(0).path("jobs").get(0).has("location")).isFalse();
        assertThat(workspace(customer).path("orders").get(0).path("jobs").get(0).path("trackingStop").asText()).isEqualTo("Customer pickup");
        String pickupOtp = workspace(customer).path("orders").get(0).path("pickupOtp").asText();
        assertThat(pickupOtp).matches("[0-9]{6}");
        action(pickup, "pickup", order.deepCopy().put("job", firstJob).put("proof", pickupOtp), 200);
        assertThat(workspace(customer).path("orders").get(0).has("pickupOtp")).isFalse();
        JsonNode laundryBound = workspace(owner).path("orders").get(0).path("jobs").get(0);
        assertThat(laundryBound.has("location")).isFalse();
        assertThat(laundryBound.path("trackingTarget").path("lat").asDouble()).isEqualTo(6.50);
        action(pickup, "location", position.deepCopy().put("lat", 6.50).put("lon", 3.40), 200);
        assertThat(workspace(owner).path("notices").toString()).contains("Rider is approaching");
        assertThat(workspace(staff).path("orders").get(0).path("jobs").get(0).path("location").path("lat").asDouble())
            .isEqualTo(6.50);
        String route = "/api/v1/orders/" + id + "/jobs/" + firstJob + "/route";
        assertThat(web.perform(get(route).header("Authorization", "Bearer " + otherCustomer)).andReturn().getResponse().getStatus()).isEqualTo(404);
        assertThat(web.perform(get(route).header("Authorization", "Bearer " + pickup)).andReturn().getResponse().getStatus()).isEqualTo(503);
        action(pickup, "stopLocation", order.deepCopy().put("job", firstJob), 200);
        assertThat(workspace(owner).path("orders").get(0).path("jobs").get(0).has("location")).isFalse();
        assertThat(workspace(admin).path("orders").get(0).path("status").asText()).isEqualTo("picked up");
        ObjectNode custody = order.deepCopy().put("job", firstJob).put("reason", "Internal custody review");
        action(staff, "escalateCustody", custody.deepCopy(), 403);
        action(pickup, "escalateCustody", custody, 200);
        assertThat(workspace(customer).path("orders").get(0).path("issues").toString()).doesNotContain("Internal custody review");
        action(secondAdmin, "closeIssue", order.deepCopy().put("issue", 1).put("reason", "Custody confirmed"), 200);
        action(staff, "intake", order.deepCopy(), 409);
        assertThat(workspace(customer).path("orders").get(0).has("laundryOtp")).isFalse();
        assertThat(workspace(pickup).path("orders").get(0).has("laundryOtp")).isFalse();
        String receivingCode = workspace(owner).path("orders").get(0).path("laundryOtp").asText();
        assertThat(receivingCode).isNotBlank();
        action(pickup, "dropAtLaundry", order.deepCopy().put("job", firstJob).put("proof", "wrong"), 400);
        action(pickup, "dropAtLaundry", order.deepCopy().put("job", firstJob).put("proof", receivingCode), 200);
        assertThat(workspace(customer).path("orders").get(0).path("status").asText()).isEqualTo("at laundry");
        ObjectNode intake = order.deepCopy();
        intake.putArray("quantities").add(2);
        intake.put("condition", "Light staining").put("intakeNote", "Check shirt collar");
        action(staff, "intake", intake, 200);
        assertThat(workspace(customer).path("orders").get(0).path("intakeCondition").asText()).isEqualTo("Light staining");
        var jpeg = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_RGB), "jpeg", jpeg);
        String photo = java.util.Base64.getEncoder().encodeToString(jpeg.toByteArray());
        action(staff, "saveEvidence", order.deepCopy().put("phase", "intake").put("photo", photo), 200);
        String evidenceUrl = "/api/v1/orders/" + id + "/evidence/intake";
        assertThat(web.perform(get(evidenceUrl).header("Authorization", "Bearer " + customer)).andReturn().getResponse().getStatus()).isEqualTo(200);
        assertThat(web.perform(get(evidenceUrl).header("Authorization", "Bearer " + otherCustomer)).andReturn().getResponse().getStatus()).isEqualTo(404);
        assertThat(workspace(customer).path("orders").get(0).has("evidence")).isFalse();
        var invoice = web.perform(get("/api/v1/orders/" + id + "/documents/invoice")
            .header("Authorization", "Bearer " + customer)).andReturn().getResponse();
        assertThat(invoice.getStatus()).isEqualTo(200);
        assertThat(invoice.getContentType()).isEqualTo("application/pdf");
        assertThat(invoice.getContentAsString()).startsWith("%PDF-");
        assertThat(web.perform(get("/api/v1/orders/" + id + "/documents/invoice")
            .header("Authorization", "Bearer " + otherCustomer)).andReturn().getResponse().getStatus()).isEqualTo(404);
        var tags = web.perform(get("/api/v1/orders/" + id + "/documents/tags")
            .header("Authorization", "Bearer " + staff)).andReturn().getResponse();
        assertThat(tags.getStatus()).isEqualTo(200);
        assertThat(tags.getContentAsString()).startsWith("%PDF-");
        JsonNode ready = action(staff, "ready", order.deepCopy(), 200).path("orders").get(0);
        String secondJob = ready.path("jobs").get(1).path("id").asText();
        action(admin, "assign", order.deepCopy().put("job", secondJob).put("rider", deliveryRider), 200);
        JsonNode assignedDelivery = workspace(delivery).path("orders").get(0);
        assertThat(assignedDelivery.path("jobs").size()).isEqualTo(1);
        assertThat(assignedDelivery.path("jobs").get(0).path("destination").asText()).isEqualTo("10 Laundry Lane, Dallas, TX 75201");
        assertThat(assignedDelivery.path("jobs").get(0).path("destinationPin").path("lat").asDouble()).isEqualTo(6.50);
        assertThat(assignedDelivery.has("address")).isFalse();
        assertThat(assignedDelivery.has("pickupPin")).isFalse();
        assertThat(workspace(pickup).path("orders").get(0).has("address")).isFalse();
        JsonNode arrived = action(delivery, "arrive", order.deepCopy().put("job", secondJob), 200).path("orders").get(0).path("jobs").get(0);
        Instant wait = Instant.parse(arrived.path("waitDeadline").asText());
        assertThat(wait).isEqualTo(Instant.parse(arrived.path("arrivedAt").asText()).plusSeconds(300));
        marketplace.sweepDispatchTimeouts(wait.minusSeconds(60));
        assertThat(workspace(delivery).path("notices").toString()).contains("Handover wait is almost over");
        marketplace.sweepDispatchTimeouts(wait);
        JsonNode waitingJob = workspace(admin).path("orders").get(0).path("jobs").get(1);
        assertThat(waitingJob.path("status").asText()).isEqualTo("open");
        assertThat(waitingJob.path("timeoutHistory").get(0).path("reason").asText()).isEqualTo("handover wait expired");
        action(admin, "correctTimeout", order.deepCopy().put("job", secondJob)
            .put("timeout", waitingJob.path("timeoutHistory").get(0).path("id").asText()).put("reason", "Pilot handover resumed"), 200);
        action(delivery, "claim", order.deepCopy().put("job", secondJob), 200);
        action(delivery, "arrive", order.deepCopy().put("job", secondJob), 200);
        ObjectNode returnPosition = position.deepCopy().put("job", secondJob).put("lat", 6.51).put("lon", 3.40);
        action(delivery, "location", returnPosition.deepCopy(), 200);
        assertThat(workspace(owner).path("orders").get(0).path("jobs").get(1).path("location").path("lat").asDouble())
            .isEqualTo(6.51);
        String collectionPin = workspace(staff).path("orders").get(0).path("collectionOtp").asText();
        assertThat(collectionPin).matches("[0-9]{6}");
        for (String viewer : new String[]{customer, admin, delivery}) {
            assertThat(workspace(viewer).path("orders").get(0).has("collectionOtp")).isFalse();
        }
        action(delivery, "dispatch", order.deepCopy().put("job", secondJob), 400);
        JsonNode dispatched = action(delivery, "dispatch", order.deepCopy().put("job", secondJob).put("proof", collectionPin), 200).path("orders").get(0);
        assertThat(dispatched.path("jobs").get(0).path("collectedAt").asText()).isNotEmpty();
        assertThat(dispatched.path("jobs").get(0).path("destination").asText()).isEqualTo("55 Second Street, Dallas, TX 75201");
        assertThat(dispatched.path("jobs").get(0).path("destinationPin").path("lat").asDouble()).isEqualTo(6.47);
        for (String viewer : new String[]{customer, owner, admin}) {
            JsonNode history = workspace(viewer).path("orders").get(0).path("history");
            assertThat(history.get(history.size() - 2).path("status").asText()).isEqualTo("collected from laundry");
            assertThat(history.get(history.size() - 1).path("status").asText()).isEqualTo("out for delivery");
        }
        action(delivery, "location", returnPosition.deepCopy().put("lat", 6.47).put("lon", 3.41), 200);
        assertThat(workspace(customer).path("orders").get(0).path("jobs").get(1).path("location").path("lat").asDouble())
            .isEqualTo(6.47);
        assertThat(workspace(owner).path("orders").get(0).path("jobs").get(1).has("location")).isFalse();
        marketplace.sweepDispatchTimeouts(wait.plusSeconds(1800));
        assertThat(workspace(admin).path("orders").get(0).path("jobs").get(1).path("status").asText()).isEqualTo("in transit");

        assertThat(workspace(staff).path("orders").get(0).has("collectionOtp")).isFalse();
        String otp = workspace(customer).path("orders").get(0).path("otp").asText();
        action(delivery, "deliver", order.deepCopy().put("job", secondJob).put("proof", otp), 200);
        assertThat(workspace(customer).path("orders").get(0).has("otp")).isFalse();
        action(customer, "complete", order.deepCopy(), 200);
        for (String viewer : new String[]{customer, owner, admin, pickup, delivery}) {
            assertThat(workspace(viewer).path("orders").get(0).path("status").asText()).isEqualTo("completed");
        }
        assertThat(workspace(pickup).path("balance").asInt()).isEqualTo(300);
        assertThat(workspace(delivery).path("balance").asInt()).isEqualTo(300);
        assertThat(workspace(owner).path("balance").asInt()).isEqualTo(792);
        assertThat(workspace(pickup).path("settledLegs").get(0).path("amount").asInt()).isEqualTo(300);
        String reminderDate = Instant.now().plusSeconds(86400).toString();
        JsonNode schedule = action(customer, "saveRecurring", obj().put("order", id)
            .put("frequency", "weekly").put("nextPickup", reminderDate), 200).path("recurring").get(0);
        assertThat(workspace(otherCustomer).path("recurring").isEmpty()).isTrue();
        String scheduleId = schedule.path("id").asText();
        action(customer, "toggleRecurring", obj().put("schedule", scheduleId).put("active", false), 200);
        ObjectNode repeat = basket.deepCopy().put("requestId", "repeat-order").put("schedule", scheduleId).put("pickupAt", reminderDate);
        action(customer, "place", repeat.deepCopy(), 400);
        action(customer, "toggleRecurring", obj().put("schedule", scheduleId).put("active", true), 200);
        JsonNode repeated = action(customer, "place", repeat, 200);
        assertThat(repeated.path("orders").size()).isEqualTo(2);
        assertThat(Instant.parse(repeated.path("recurring").get(0).path("nextPickup").asText()))
            .isEqualTo(Instant.parse(reminderDate).plusSeconds(7 * 86400));
        String payout = action(owner, "withdraw", obj(), 200).path("payouts").get(0).path("id").asText();
        action(secondAdmin, "declinePayout", obj().put("payout", payout).put("reason", "Payout details need review"), 200);
        assertThat(workspace(owner).path("balance").asInt()).isEqualTo(792);
        String customerId = workspace(otherCustomer).path("profile").path("id").asText();
        webPost("/admin/account-status", secondAdmin, obj().put("id", customerId).put("disabled", true).put("reason", "Account review"), 204);
        assertThat(web.perform(get("/api/v1/workspace").header("Authorization", "Bearer " + otherCustomer))
            .andReturn().getResponse().getStatus()).isEqualTo(401);
        webPost("/auth/login", "", obj().put("email", "other@example.test").put("password", "example-user-password"), 401);
        webPost("/admin/account-status", secondAdmin, obj().put("id", customerId).put("disabled", false).put("reason", "Review completed"), 204);
        webPost("/auth/login", "", obj().put("email", "other@example.test").put("password", "example-user-password"), 200);
        assertThat(workspace(staff).path("balance").asInt()).isZero();

        webPost("/auth/login", "", obj().put("email", "customer@example.test").put("password", "an incorrect password"), 401);
        var details = web.perform(get("/api/v1/auth/settings").header("Authorization", "Bearer " + owner))
            .andReturn().getResponse();
        assertThat(details.getStatus()).isEqualTo(200);
        assertThat(json.readTree(details.getContentAsString()).path("email").asText()).isEqualTo("laundry@example.test");
        JsonNode edited = webPost("/auth/settings", owner, obj().put("firstName", "Amaka").put("lastName", "Adebayo")
            .put("phone", "+234 802 234 5678"), 200);
        assertThat(edited.path("phone").asText()).isEqualTo("+2348022345678");
        assertThat(workspace(owner).path("profile").path("firstName").asText()).isEqualTo("Amaka");
        ObjectNode change = obj().put("currentPassword", "Wrong-current1!").put("password", "New-owner-password1!")
            .put("confirmPassword", "New-owner-password1!");
        webPost("/auth/change-password", owner, change, 400);
        webPost("/auth/change-password", owner, change.put("currentPassword", "Example-user-password9!"), 204);
        assertThat(workspace(owner).path("profile").path("tenant").asText()).isEqualTo(shop);
        assertThat(web.perform(get("/api/v1/workspace").header("Authorization", "Bearer " + token(signedIn)))
            .andReturn().getResponse().getStatus()).isEqualTo(401);
        webPost("/auth/login", "", obj().put("username", "fresh-owner").put("password", "New-owner-password1!"), 200);

        ObjectNode signup = obj().put("role", "customer").put("email", "dallas-signup@example.test")
            .put("firstName", "Taylor").put("lastName", "Reed").put("phone", "214-555-0100")
            .put("password", "Dallas-signup9!").put("confirmPassword", "not-a-match");
        signup.putObject("location").put("street", "1500 Marilla St").put("unit", "Suite 5")
            .put("city", "Dallas").put("state", "tx").put("zip", "75201");
        webPost("/auth/register", "", signup.deepCopy(), 400, "192.0.2.12");
        signup.put("confirmPassword", "Dallas-signup9!");
        ObjectNode invalidAddress = signup.deepCopy();
        invalidAddress.withObjectProperty("location").put("zip", "Dallas");
        webPost("/auth/register", "", invalidAddress, 400, "192.0.2.12");
        String localCustomer = token(webPost("/auth/register", "", signup, 201, "192.0.2.12"));
        assertThat(workspace(localCustomer).path("addresses").get(0).asText())
            .isEqualTo("1500 Marilla St, Suite 5, Dallas, TX 75201");
        var localProfile = web.perform(get("/api/v1/customer/profile").header("Authorization", "Bearer " + localCustomer))
            .andReturn().getResponse();
        assertThat(localProfile.getStatus()).isEqualTo(200);
        JsonNode savedSignup = json.readTree(localProfile.getContentAsString());
        assertThat(savedSignup.path("displayName").asText()).isEqualTo("Taylor Reed");
        assertThat(savedSignup.path("location").path("zip").asText()).isEqualTo("75201");
        assertThat(savedSignup.path("location").path("state").asText()).isEqualTo("TX");
        var results = web.perform(get("/api/v1/laundries").header("Authorization", "Bearer " + localCustomer))
            .andReturn().getResponse();
        assertThat(results.getStatus()).isEqualTo(200);
        assertThat(json.readTree(results.getContentAsString()).path("total").asInt()).isEqualTo(1);

        ObjectNode riderSignup = signup.deepCopy().put("role", "rider").put("email", "dallas-rider@example.test");
        JsonNode registeredDallasRider = webPost("/auth/register", "", riderSignup, 201, "192.0.2.13");
        ObjectNode outsideSignup = riderSignup.deepCopy().put("email", "outside-rider@example.test");
        outsideSignup.withObjectProperty("location").put("state", "GA").put("zip", "30132");
        JsonNode registeredOutsideRider = webPost("/auth/register", "", outsideSignup, 201, "192.0.2.13");
        ObjectNode nearbySignup = riderSignup.deepCopy().put("email", "fort-worth-rider@example.test");
        nearbySignup.withObjectProperty("location").put("city", "Fort Worth").put("zip", "76102");
        JsonNode registeredNearbyRider = webPost("/auth/register", "", nearbySignup, 201, "192.0.2.13");

        for (JsonNode candidate : List.of(registeredDallasRider, registeredOutsideRider, registeredNearbyRider)) {
            action(admin, "verify", obj().put("kind", "rider").put("partner", candidate.path("profile").path("id").asText())
                .put("verified", true), 200);
            action(token(candidate), "availability", obj().put("available", true), 200);
        }
        String localRider = token(registeredDallasRider);
        assertThat(workspace(localRider).path("rider").path("serviceState").asText()).isEqualTo("TX");
        action(localRider, "availability", obj().put("available", true).put("serviceArea", "Fort Worth"), 400);
        String dallasAddress = "1500 Marilla St, Dallas, TX 75201";
        ObjectNode dallasBasket = basket.deepCopy().put("requestId", "dallas-geofence")
            .put("address", dallasAddress).put("deliveryAddress", dallasAddress);
        JsonNode dallasOrder = action(localCustomer, "place", dallasBasket, 200).path("orders").get(0);
        String dallasId = dallasOrder.path("id").asText();
        action(owner, "accept", obj().put("id", dallasId), 200);
        JsonNode localJobs = workspace(localRider).path("orders");
        assertThat(localJobs.size()).isEqualTo(1);
        String dallasJob = localJobs.get(0).path("jobs").get(0).path("id").asText();
        for (JsonNode candidate : List.of(registeredOutsideRider, registeredNearbyRider)) {
            assertThat(workspace(token(candidate)).path("orders").isEmpty()).isTrue();
            action(token(candidate), "claim", obj().put("id", dallasId).put("job", dallasJob), 400);
            action(admin, "assign", obj().put("id", dallasId).put("job", dallasJob)
                .put("rider", candidate.path("profile").path("id").asText()), 400);
        }
        action(localRider, "claim", obj().put("id", dallasId).put("job", dallasJob), 200);
        ObjectNode interstateBasket = dallasBasket.deepCopy().put("requestId", "interstate-pickup")
            .put("address", "200 Main Street, Dallas, GA 30132");
        String interstateId = action(localCustomer, "place", interstateBasket, 200).path("orders").get(0).path("id").asText();
        action(owner, "accept", obj().put("id", interstateId), 200);
        assertThat(workspace(localRider).path("orders").toString()).doesNotContain(interstateId);

        webPost("/auth/logout", customer, obj(), 204);
        assertThat(web.perform(get("/api/v1/workspace").header("Authorization", "Bearer " + customer))
            .andReturn().getResponse().getStatus()).isEqualTo(401);
    }

    private int claimStatus(String token, ObjectNode claim) throws Exception {
        return web.perform(post("/api/v1/actions").header("Authorization", "Bearer " + token)
            .contentType("application/json").content(claim.toString())).andReturn().getResponse().getStatus();
    }

    private ObjectNode obj() { return json.createObjectNode(); }

    private ObjectNode registration(String role, String email) {
        ObjectNode input = obj().put("role", role).put("email", email).put("password", "example-user-password")
            .put("name", "New " + role).put("district", "Central");
        if (role.equals("rider")) {
            input.put("firstName", "Dallas").put("lastName", "Courier").put("phone", "+12145550100")
                .put("password", "Dallas-rider9!").put("confirmPassword", "Dallas-rider9!");
            input.putObject("location").put("street", "1500 Marilla St")
                .put("city", "Dallas").put("state", "TX").put("zip", "75201");
        }
        return input;
    }

    private JsonNode register(String role, String email) throws Exception {
        return webPost("/auth/register", "", registration(role, email), 201);
    }

    private JsonNode action(String token, String action, ObjectNode data, int status) throws Exception {
        return webPost("/actions", token, data.put("action", action), status);
    }

    private String signIn(String identifier, String password, String role) throws Exception {
        return token(webPost("/auth/login", "", obj().put("username", identifier)
            .put("password", password).put("expectedRole", role), 200));
    }

    private String token(JsonNode result) { return result.path("token").asText(); }

    private JsonNode workspace(String token) throws Exception {
        var response = web.perform(get("/api/v1/workspace").header("Authorization", "Bearer " + token))
            .andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        return json.readTree(response.getContentAsString());
    }

    private JsonNode webPost(String path, String token, ObjectNode data, int status) throws Exception {
        return webPost(path, token, data, status, "127.0.0.1");
    }

    private JsonNode webPost(String path, String token, ObjectNode data, int status, String remoteAddress) throws Exception {
        var response = web.perform(post("/api/v1" + path).header("Authorization", "Bearer " + token)
            .contentType("application/json").content(data.toString()).with(request -> {
                request.setRemoteAddr(remoteAddress);
                return request;
            })).andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(status);
        return status == 204 ? json.nullNode() : json.readTree(response.getContentAsString());
    }
}
