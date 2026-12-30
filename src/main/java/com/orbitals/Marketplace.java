package com.orbitals;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
class Marketplace {
    static final int DELIVERY = 600;
    private static final Actor DISPATCH_PILOT_ADMIN = new Actor("dallas-pilot", "admin", null);
    private static final Actor DISPATCH_SYSTEM = new Actor("dispatch-system", "system", null);
    private static final Duration ARRIVAL_WINDOW = Duration.ofMinutes(20);
    private static final Duration HANDOVER_WAIT = Duration.ofMinutes(5);
    private static final int CATALOG_LIMIT = 10;
    private static final SecureRandom RANDOM = new SecureRandom();
    record Actor(String id, String role, String tenant) {}
    static final Map<String, Actor> DEMO = Map.of(
        "customer", new Actor("customer", "customer", null),
        "fresh", new Actor("fresh-owner", "business", "fresh"),
        "linen", new Actor("linen-owner", "business", "linen"),
        "rider", new Actor("rider", "rider", null),
        "admin", new Actor("admin", "admin", null)
    );
    private static final List<String> OUTREACH_STATUSES = List.of("New", "Contacted", "Interested", "Declined", "Onboarded");
    private final JdbcTemplate sql;
    private final ArrayNode dallasDirectory;
    private final TransactionTemplate transaction;
    private final ObjectMapper json;
    private final boolean demoEnabled;
    private final EmailOutbox outbox;
    private final String pilotShop;
    private final List<String> dispatchCorrectionOperators;
    private static final String DALLAS_TEST_AREA = "Dallas test service area";
    private static final String PILOT_AREA = "Fresho local service area";

    Marketplace(JdbcTemplate sql, TransactionTemplate transaction, ObjectMapper json, EmailOutbox outbox, @Value("${orbitals.demo-enabled}") boolean demoEnabled,
                @Value("${orbitals.pilot-shop:}") String pilotShop,
                @Value("${orbitals.dispatch-correction-operators:admin}") String correctionOperators) {
        this.sql = sql;
        this.transaction = transaction;
        this.json = json;
        try (var source = new ClassPathResource("dallas-dry-cleaners.json").getInputStream()) {
            dallasDirectory = json.readValue(source, ArrayNode.class);
        } catch (IOException error) {
            throw new IllegalStateException("Could not load the Dallas dry-cleaner directory", error);
        }
        this.outbox = outbox;
        this.demoEnabled = demoEnabled;
        this.pilotShop = pilotShop;
        this.dispatchCorrectionOperators = java.util.Arrays.stream(correctionOperators.split(","))
            .map(String::strip).filter(value -> !value.isEmpty()).toList();
    }

    @PostConstruct
    void initialize() {
        sql.execute("CREATE TABLE IF NOT EXISTS marketplace (id INTEGER PRIMARY KEY, body TEXT NOT NULL)");
        if (sql.queryForObject("SELECT COUNT(*) FROM marketplace WHERE id = 1", Integer.class) == 0) {
            ObjectNode state = json.createObjectNode();
            ArrayNode shops = state.putArray("shops");
            if (demoEnabled) {
                shop(shops, "fresh", "Fresh Press", "Central district", "24 hours", 450, 1200);
                shop(shops, "linen", "The Linen Room", "North district", "48 hours", 550, 1400);
            }
            for (String key : List.of("orders", "ledger", "notices", "payouts", "audit", "addresses")) state.putArray(key);
            if (demoEnabled) state.putObject("rider").put("verified", true).put("available", true).put("serviceArea", "Central district");
            state.put("commission", 12);
            try {
                sql.update("INSERT INTO marketplace (id, body) VALUES (1, ?)", state.toString());
            } catch (DuplicateKeyException ignored) {
                // Another instance seeded the same database during startup.
            }
        }
        transaction.executeWithoutResult(status -> {
            ObjectNode state = load(true);
            boolean changed = false;
            for (JsonNode item : state.path("orders")) {
                ObjectNode order = (ObjectNode) item;
                String active = handoffField(value(order, "status"));
                for (String field : List.of("pickupOtp", "laundryOtp", "collectionOtp", "otp")) {
                    if (field.equals(active)) {
                        if (!value(order, field).matches("[0-9]{6}")) {
                            order.put(field, otp());
                            changed = true;
                        }
                    } else if (order.remove(field) != null) {
                        changed = true;
                    }
                }
            }
            if (changed) sql.update("UPDATE marketplace SET body = ? WHERE id = 1", state.toString());
        });
        if (!pilotShop.isBlank()) transaction.executeWithoutResult(status -> {
            ObjectNode state = load(true);
            ObjectNode shop = find(state.path("shops"), pilotShop);
            check(activeShop(shop) && value(shop, "address").length() >= 5, "Pilot laundry needs a valid address");
            if (value(shop, "district").isEmpty()) shop.put("district", PILOT_AREA);
            ArrayNode services = shop.withArray("services");
            for (String garment : List.of("shirt", "trousers")) {
                String id = "wash-iron-" + garment;
                boolean present = false;
                for (JsonNode service : services) if (id.equals(value(service, "id"))) present = true;
                if (!present) {
                    check(services.size() < CATALOG_LIMIT, "Pilot laundry catalog is full");
                    services.addObject().put("id", id).put("name", "Wash & iron · " + garment)
                        .put("unit", "item").put("price", 450);
                }
            }
            sql.update("UPDATE marketplace SET body = ? WHERE id = 1", state.toString());
        });
    }

    private void shop(ArrayNode shops, String id, String name, String district, String turnaround, int wash, int dry) {
        ObjectNode shop = shops.addObject().put("id", id).put("name", name).put("district", district)
            .put("owner", id + "-owner").put("turnaround", turnaround).put("turnaroundHours", turnaround.equals("24 hours") ? 24 : 48).put("hours", "Mon–Sat, 8 am–7 pm").put("verified", true).put("paused", false);
        ArrayNode services = shop.putArray("services");
        services.addObject().put("id", "wash").put("name", "Wash & fold").put("unit", "kg").put("price", wash);
        services.addObject().put("id", "dry").put("name", "Dry cleaning").put("unit", "item").put("price", dry);
        services.addObject().put("id", "press").put("name", "Press only").put("unit", "item").put("price", 350);
    }


    void provision(Actor actor, String name, String district, String address, LaundryLocation riderLocation) {
        if (!List.of("rider", "business").contains(actor.role)) return;
        transaction.executeWithoutResult(status -> {
            ObjectNode state = load(true);
            if (actor.role.equals("business")) {
                ArrayNode shops = state.withArray("shops");
                shop(shops, actor.tenant, name, district, "24 hours", 450, 1200);
                ((ObjectNode) shops.get(shops.size() - 1)).put("owner", actor.id).put("verified", false)
                    .put("verificationStatus", "pending").put("address", address)
                    .put("setupRequired", true).put("catalogConfirmed", false).put("approvalRequired", true)
                    .putArray("services");
            } else {
                ObjectNode rider = state.withArray("riders").addObject().put("id", actor.id).put("name", name)
                    .put("verified", false).put("available", false);
                if (riderLocation != null) {
                    rider.put("serviceState", riderLocation.state()).put("serviceArea", riderLocation.area())
                        .put("serviceZip", riderLocation.zip());
                }
            }
            notice(state, "admin", name + " registered and is awaiting verification", actor.id);
            audit(state, actor, "partner registered", actor.id);
            sql.update("UPDATE marketplace SET body = ? WHERE id = 1", state.toString());
        });
    }

    private ObjectNode rider(ObjectNode state, String id) {
        if (id.equals("rider") && demoEnabled) return (ObjectNode) state.path("rider");
        return find(state.path("riders"), id);
    }

    private ArrayNode riders(ObjectNode state) {
        ArrayNode list = json.createArrayNode();
        if (demoEnabled && state.has("rider")) {
            ObjectNode demo = ((ObjectNode) state.path("rider")).deepCopy();
            list.add(demo.put("id", "rider").put("name", "Demo rider"));
        }
        for (JsonNode item : state.path("riders")) list.add(item);
        return list;
    }

    private ObjectNode load(boolean lock) {
        String body = sql.queryForObject("SELECT body FROM marketplace WHERE id = 1" + (lock ? " FOR UPDATE" : ""), String.class);
        try {
            return (ObjectNode) json.readTree(body);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Could not read marketplace state", error);
        }
    }

    ObjectNode read(Actor actor) {
        return view(load(false), actor);
    }

    ObjectNode documentOrder(Actor actor, String id) {
        role(actor, "customer", "business", "staff", "admin");
        ObjectNode state = load(false);
        ObjectNode order = find(state.path("orders"), id);
        if (!visible(order, actor) || !activeShop(find(state.path("shops"), value(order, "shop")))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");
        }
        return order;
    }

    ObjectNode write(Actor actor, JsonNode input) {
        return transaction.execute(status -> {
            ObjectNode state = load(true);
            apply(state, actor, input);
            sql.update("UPDATE marketplace SET body = ? WHERE id = 1", state.toString());
            return view(state, actor);
        });
    }

    void writeLocation(Actor actor, JsonNode input) {
        role(actor, "rider");
        transaction.executeWithoutResult(status -> {
            ObjectNode state = load(true);
            apply(state, actor, input);
            sql.update("UPDATE marketplace SET body = ? WHERE id = 1", state.toString());
        });
    }

    void recordCustomerRegistration(Actor actor, String address) {
        transaction.executeWithoutResult(status -> {
            ObjectNode state = load(true);
            apply(state, actor, json.createObjectNode().put("action", "saveAddress").put("address", address));
            audit(state, actor, "account registered", actor.id);
            sql.update("UPDATE marketplace SET body = ? WHERE id = 1", state.toString());
        });
    }

    void recordAccount(Actor actor, String action, String reference, String reason) {
        transaction.executeWithoutResult(status -> {
            ObjectNode state = load(true);
            ObjectNode entry = audit(state, actor, action, reference);
            if (!reason.isBlank()) entry.put("reason", reason);
            sql.update("UPDATE marketplace SET body = ? WHERE id = 1", state.toString());
        });
    }

    ObjectNode dallasDirectory(Actor actor, String query, String city, String zip, String area, String status, String region) {
        role(actor, "admin");
        check(query.length() <= 200 && (status.isBlank() || OUTREACH_STATUSES.contains(status)), "Invalid directory search");
        JsonNode outreach = load(false).path("dallasOutreach");
        ObjectNode result = json.createObjectNode();
        result.put("source", "Dry Cleaning Services in the Dallas Area.docx");
        result.set("statuses", json.valueToTree(OUTREACH_STATUSES));
        ArrayNode locations = result.putArray("locations");
        String terms = directorySearchText(query);
        for (JsonNode item : dallasDirectory) {
            if ((!region.isBlank() && !region.equalsIgnoreCase(value(item, "region")))
                    || (!city.isBlank() && !city.equalsIgnoreCase(value(item, "city")))
                    || (!area.isBlank() && !area.equalsIgnoreCase(value(item, "area")))
                    || (!zip.isBlank() && !zip.equals(value(item, "zip")))) continue;
            JsonNode progress = outreach.path(value(item, "id"));
            String currentStatus = progress.path("status").asText("New");
            if (!status.isBlank() && !status.equals(currentStatus)) continue;
            String searchable = directorySearchText(String.join(" ", value(item, "name"), value(item, "street"),
                value(item, "city"), value(item, "region"), value(item, "zip"), value(item, "area")));
            if (!terms.isEmpty() && !java.util.Arrays.stream(terms.split(" ")).allMatch(searchable::contains)) continue;

            ObjectNode location = item.deepCopy();
            location.put("status", currentStatus);
            if (progress.has("shop")) location.put("shop", value(progress, "shop"));
            location.put("note", progress.path("note").asText(""));
            if (progress.has("updatedAt")) location.put("updatedAt", value(progress, "updatedAt"));
            locations.add(location);
        }
        return result;
    }

    private static String directorySearchText(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").strip();
    }

    private void saveDallasOutreach(ObjectNode state, Actor actor, JsonNode input) {
        role(actor, "admin");
        String id = value(find(dallasDirectory, required(input, "id")), "id");
        String status = required(input, "status");
        check(OUTREACH_STATUSES.contains(status), "Choose a valid outreach status");
        String note = input.path("note").asText("").strip();
        check(note.length() <= 2000, "Keep the outreach note to 2,000 characters");
        ObjectNode outreach = state.withObjectProperty("dallasOutreach");
        ObjectNode progress = outreach.withObjectProperty(id);
        if (input.has("shop")) {
            String shop = value(input, "shop");
            if (shop.isEmpty()) {
                progress.remove("shop");
            } else {
                check(activeShop(find(state.path("shops"), shop)), "Choose an active laundry account");
                for (var entry : outreach.properties()) {
                    check(entry.getKey().equals(id) || !shop.equals(value(entry.getValue(), "shop")),
                        "This laundry account is already linked to another directory location");
                }
                progress.put("shop", shop);
            }
        }
        progress.put("status", status).put("note", note).put("updatedAt", now());
        audit(state, actor, "Dallas outreach updated", id).put("reason", status);
    }

    void configureDallasPilot() {
        transaction.executeWithoutResult(status -> {
            ObjectNode state = load(true);
            boolean renamed = cleanDallasPilotNames(state);
            if (state.has("dallasPilotCustomer")) {
                if (renamed) sql.update("UPDATE marketplace SET body = ? WHERE id = 1", state.toString());
                return;
            }
            boolean hasDallasShop = java.util.stream.StreamSupport.stream(state.path("shops").spliterator(), false)
                .anyMatch(shop -> DALLAS_TEST_AREA.equals(value(shop, "district")) && bookable(shop));
            check(hasDallasShop, "Dallas pilot needs an active Dallas test storefront");

            String customer = sql.queryForObject("SELECT id FROM accounts WHERE email = ? AND role = 'customer'",
                String.class, "pilot-customer@orbitals.local");
            apply(state, new Actor(customer, "customer", null), json.createObjectNode().put("action", "saveAddress")
                .put("address", "1500 Marilla St, Dallas, TX 75201"));
            for (String email : List.of("pilot-rider-one@orbitals.local", "pilot-rider-two@orbitals.local")) {
                String id = sql.queryForObject("SELECT id FROM accounts WHERE email = ? AND role = 'rider'", String.class, email);
                apply(state, DISPATCH_PILOT_ADMIN, json.createObjectNode().put("action", "verify")
                    .put("kind", "rider").put("partner", id).put("verified", true).put("reason", "Local Dallas pilot setup"));
                apply(state, new Actor(id, "rider", null), json.createObjectNode().put("action", "availability")
                    .put("serviceArea", DALLAS_TEST_AREA).put("available", true));
            }
            state.put("dallasPilotCustomer", customer);
            sql.update("UPDATE marketplace SET body = ? WHERE id = 1", state.toString());
        });
    }

    private boolean cleanDallasPilotNames(ObjectNode state) {
        boolean changed = false;
        String suffix = " [Test]";
        for (JsonNode location : dallasDirectory) {
            String tenant = value(state.path("dallasOutreach").path(value(location, "id")), "shop");
            if (tenant.isEmpty()) continue;
            for (JsonNode shop : state.path("shops")) {
                if (!tenant.equals(value(shop, "id")) || !DALLAS_TEST_AREA.equals(value(shop, "district"))) continue;
                String previous = value(shop, "name");
                if (!previous.endsWith(suffix)) continue;
                String name = previous.substring(0, previous.length() - suffix.length());
                ((ObjectNode) shop).put("name", name);
                sql.update("UPDATE accounts SET display_name = ? WHERE tenant = ? AND role = 'business' AND display_name = ?",
                    name, tenant, previous);
                changed = true;
            }
        }
        return changed;
    }

    private boolean receivesNotice(Actor actor, JsonNode notice) {
        String user = value(notice, "user");
        return actor.id.equals(user) || (actor.role.equals("admin") && user.equals("admin"))
            || (List.of("business", "staff").contains(actor.role) && user.equals("shop:" + actor.tenant));
    }

    ObjectNode readOrder(Actor actor, String orderId) {
        ObjectNode state = load(false);
        ObjectNode item = find(state.path("orders"), orderId);
        if (visible(item, actor) && (demoEnabled || !List.of("fresh", "linen").contains(value(item, "shop")))) {
            ObjectNode order = orderView(state, item, actor);
            if (order != null) return order;
        }
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");
    }

    private ObjectNode orderView(ObjectNode state, JsonNode item, Actor actor) {
        ObjectNode order = item.deepCopy();
        order.remove("evidence");
        order.remove("settledLegShares");
        if (!actor.role.equals("rider") && item.has("evidence")) {
            ArrayNode stages = order.putArray("evidenceStages");
            item.path("evidence").fieldNames().forEachRemaining(stages::add);
        }
        if (!actor.role.equals("admin")) {
            order.remove("supportNotes");
            ArrayNode issues = order.withArray("issues");
            for (int i = issues.size() - 1; i >= 0; i--) {
                if (issues.get(i).path("internal").asBoolean()) issues.remove(i);
            }
            for (JsonNode job : order.path("jobs")) {
                if (actor.role.equals("rider") && blockedRider(job, actor.id) && value(job, "status").equals("open")) {
                    ((ObjectNode) job).put("claimUnavailable", true);
                }
                ((ObjectNode) job).remove("timeoutHistory");
            }
        }
        for (JsonNode node : order.path("jobs")) {
            ObjectNode job = (ObjectNode) node;
            String destination = trackingPin(job);
            boolean toLaundry = destination.equals("shopPin");
            boolean canTrack = !destination.isEmpty() && (actor.role.equals("admin")
                || actor.role.equals("rider") && actor.id.equals(value(job, "rider"))
                || actor.role.equals("customer")
                || toLaundry && List.of("business", "staff").contains(actor.role));
            if (!canTrack) job.remove("location");
            else {
                job.put("trackingStop", toLaundry ? "Laundry" : destination.equals("pickupPin") ? "Customer pickup" : "Customer return");
                if (order.path(destination).isObject()) job.set("trackingTarget", order.path(destination).deepCopy());
            }
        }
        if (!actor.role.equals("customer")) order.remove(List.of("otp", "pickupOtp"));
        if (!List.of("business", "staff").contains(actor.role)) order.remove(List.of("laundryOtp", "collectionOtp"));
        if (actor.role.equals("rider")) {
            order.remove(List.of("items", "history", "issues", "review", "total", "estimate", "estimatedItems", "invoice", "customer", "note", "refunded", "creditNotes", "requestId", "commission", "settledAt"));
            boolean assigned = false;
            ArrayNode jobs = order.withArray("jobs");
            JsonNode currentRider = rider(state, actor.id);
            for (int i = jobs.size() - 1; i >= 0; i--) {
                JsonNode job = jobs.get(i);
                if (actor.id.equals(value(job, "rider"))) {
                    if (!List.of("done", "cancelled").contains(value(job, "status"))) {
                        assigned = true;
                        boolean pickup = value(job, "leg").equals("pickup");
                        boolean toShop = pickup && value(job, "status").equals("to laundry");
                        boolean towardLaundry = toShop || !pickup && value(job, "status").equals("assigned");
                        String destination = towardLaundry ? value(order, "shopAddress") : pickup ? value(order, "address")
                            : order.path("deliveryAddress").asText(value(order, "address"));
                        ObjectNode ownJob = (ObjectNode) job;
                        ownJob.put("destination", destination);
                        JsonNode pin = order.path(trackingPin(job));
                        if (pin.isObject()) ownJob.set("destinationPin", pin);
                    }
                } else if (!value(job, "status").equals("open") || !eligibleRider(currentRider, order, job) || job.path("claimUnavailable").asBoolean()) jobs.remove(i);
            }
            if (jobs.isEmpty()) return null;
            order.remove(List.of("address", "deliveryAddress", "pickupPin", "deliveryPin"));
            if (!assigned) order.remove("shopAddress");
            order.remove("shopPin");
        }
        return order;
    }

    private ObjectNode view(ObjectNode state, Actor actor) {
        ObjectNode result = json.createObjectNode().put("currency", "USD").put("deliveryFee", DELIVERY);
        result.set("profile", json.valueToTree(actor));
        if (actor.role.equals("admin")) {
            boolean reviewer = dispatchCorrectionOperators.contains(actor.id);
            result.put("canCorrectDispatchTimeouts", reviewer);
            if (reviewer) result.set("dispatchPlan", dispatchPlan(state));
        }
        ArrayNode shops = result.putArray("shops");
        for (JsonNode shop : state.path("shops")) {
            if (activeShop(shop) && (actor.role.equals("admin") || bookable(shop) || value(shop, "id").equals(actor.tenant))) {
                ObjectNode summary = shop.deepCopy();
                summary.put("bookable", bookable(shop));
                if (!actor.role.equals("admin") && !value(shop, "id").equals(actor.tenant)) {
                    ArrayNode services = summary.putArray("services");
                    shop.path("services").forEach(service -> {
                        if (offered(service)) services.add(customerService(service));
                    });
                }
                ArrayNode snippets = summary.putArray("reviewSnippets");
                int reviews = 0;
                int score = 0;
                for (JsonNode order : state.path("orders")) {
                    if (value(order, "shop").equals(value(shop, "id")) && order.has("review")) {
                        reviews++;
                        score += order.path("review").path("business").asInt();
                        String comment = value(order.path("review"), "comment");
                        if (!comment.isBlank()) {
                            snippets.insert(0, json.createObjectNode().put("rating", order.path("review").path("business").asInt()).put("comment", comment));
                            if (snippets.size() > 3) snippets.remove(3);
                        }
                    }
                }
                summary.put("reviewCount", reviews);
                if (reviews > 0) summary.put("rating", (double) score / reviews);
                shops.add(summary);
            }
        }
        ArrayNode orders = result.putArray("orders");
        for (JsonNode item : state.path("orders")) {
            if (!visible(item, actor) || (!demoEnabled && List.of("fresh", "linen").contains(value(item, "shop")))) continue;
            ObjectNode order = orderView(state, item, actor);
            if (order != null) orders.add(order);
        }
        ArrayNode notices = result.putArray("notices");
        for (JsonNode notice : state.path("notices")) if (receivesNotice(actor, notice)) notices.insert(0, notice);
        ArrayNode payouts = result.putArray("payouts");
        for (JsonNode payout : state.path("payouts")) if (actor.role.equals("admin") || account(actor).equals(value(payout, "account"))) payouts.add(payout);
        if (actor.role.equals("admin")) {
            result.set("audit", state.path("audit"));
            result.set("ledger", state.path("ledger"));
            result.put("platformRevenue", balance(state, "platform"));
            result.put("fundsHeld", balance(state, "clearing"));
            result.set("commission", state.path("commission"));
        }
        if (actor.role.equals("admin")) result.set("riders", riders(state));
        if (actor.role.equals("rider")) {
            result.set("rider", rider(state, actor.id));
            result.put("pilotDispatch", !pilotShop.isBlank());
            ArrayNode earnings = result.putArray("earnings");
            ArrayNode legs = result.putArray("unsettledLegs");
            ArrayNode settled = result.putArray("settledLegs");
            for (JsonNode order : state.path("orders")) {
                for (JsonNode share : order.path("settledLegShares")) {
                    if (actor.id.equals(value(share, "rider"))) settled.add(share);
                }
                if (order.has("settledAt") || List.of("cancelled", "rejected", "failed pickup").contains(value(order, "status"))) continue;
                long fee = Math.min(DELIVERY, order.path("total").asLong() - order.path("refunded").asLong());
                for (JsonNode job : order.path("jobs")) {
                    if (!actor.id.equals(value(job, "rider")) || value(job, "status").equals("cancelled")) continue;
                    legs.addObject().put("order", value(order, "number")).put("leg", value(job, "leg"))
                        .put("amount", (fee + (value(job, "leg").equals("pickup") ? 1 : 0)) / 2)
                        .put("status", value(order, "status").equals("disputed") ? "held" : "pending");
                }
            }
            for (JsonNode entry : state.path("ledger")) {
                if (value(entry, "to").equals(account(actor)) && value(entry, "from").equals("clearing")) earnings.add(entry);
            }
        }
        if (actor.role.equals("customer")) {
            JsonNode own = state.path("customerAddresses").path(actor.id);
            if (actor.id.equals(value(state, "dallasPilotCustomer"))) {
                result.put("discoveryCity", "Dallas").put("discoveryArea", DALLAS_TEST_AREA);
            }
            result.set("recurring", state.path("recurring").path(actor.id).isArray()
                ? state.path("recurring").path(actor.id) : json.createArrayNode());
            ArrayNode credit = result.putArray("creditActivity");
            String wallet = account(actor);
            for (JsonNode entry : state.path("ledger")) {
                boolean incoming = wallet.equals(value(entry, "to"));
                if (incoming || wallet.equals(value(entry, "from"))) credit.addObject()
                    .put("amount", (incoming ? 1 : -1) * entry.path("amount").asLong())
                    .put("at", value(entry, "at")).put("reference", value(entry, "reference"));
            }
            result.set("addresses", own.isArray() ? own : actor.id.equals("customer") ? state.path("addresses") : json.createArrayNode());
        }
        if (actor.role.equals("business")) {
            LocalDate today = LocalDate.now(ZoneOffset.UTC);
            result.set("analytics", shopAnalytics(state, orders, account(actor), today.minusDays(29), today));
            long gross = 0;
            long pending = 0;
            for (JsonNode node : orders) {
                ObjectNode order = (ObjectNode) node;
                if (List.of("cancelled", "rejected", "failed pickup").contains(value(order, "status"))) continue;
                long net = order.path("total").asLong() - order.path("refunded").asLong();
                gross += order.path("total").asLong();
                if (!order.has("settledAt")) pending += shopShare(order, net);
            }
            ArrayNode settlements = result.putArray("settlements");
            for (JsonNode entry : state.path("ledger")) {
                if (value(entry, "to").equals(account(actor)) && value(entry, "from").equals("clearing")) settlements.add(entry);
            }
            result.put("grossOrderValue", gross).put("pendingEarnings", pending);
        }
        return result.put("balance", balance(state, account(actor)));
    }

    ObjectNode analytics(Actor actor, LocalDate from, LocalDate to) {
        role(actor, "business");
        check(!from.isAfter(to) && !to.isAfter(LocalDate.now(ZoneOffset.UTC))
            && java.time.temporal.ChronoUnit.DAYS.between(from, to) < 90, "Choose a date range of up to 90 days through today");
        ObjectNode state = load(false);
        ArrayNode orders = json.createArrayNode();
        state.path("orders").forEach(order -> {
            if (visible(order, actor)) orders.add(order);
        });
        return shopAnalytics(state, orders, account(actor), from, to);
    }

    private ObjectNode shopAnalytics(ObjectNode state, ArrayNode orders, String account, LocalDate from, LocalDate to) {
        Map<String, ObjectNode> buckets = new LinkedHashMap<>();
        for (LocalDate date = from; !date.isAfter(to); date = date.plusDays(1)) {
            String day = date.toString();
            buckets.put(day, json.createObjectNode().put("date", day).put("earnings", 0)
                .put("placed", 0).put("pending", 0).put("completed", 0));
        }
        long lifetime = 0;
        for (JsonNode movement : state.path("ledger")) {
            if (!account.equals(value(movement, "to")) || !"clearing".equals(value(movement, "from"))) continue;
            long amount = movement.path("amount").asLong();
            lifetime += amount;
            addDaily(buckets, movement, "at", "earnings", amount);
        }
        for (JsonNode order : orders) {
            addDaily(buckets, order, "createdAt", "placed", 1);
            addDaily(buckets, order, "settledAt", "completed", 1);
            String created = value(order, "createdAt");
            String moved = value(order.path("history").path(1), "at");
            if (created.length() < 10) continue;
            String firstDay = created.substring(0, 10);
            String lastDay = moved.length() < 10 ? null : moved.substring(0, 10);
            buckets.forEach((date, day) -> {
                if (date.compareTo(firstDay) >= 0 && (lastDay == null || date.compareTo(lastDay) < 0)) {
                    day.put("pending", day.path("pending").asLong() + 1);
                }
            });
        }
        ObjectNode result = json.createObjectNode().put("lifetimeEarnings", lifetime);
        buckets.values().forEach(result.putArray("days")::add);
        return result;
    }

    private void addDaily(Map<String, ObjectNode> buckets, JsonNode entry, String timestamp, String metric, long amount) {
        String time = value(entry, timestamp);
        if (time.length() < 10) return;
        ObjectNode day = buckets.get(time.substring(0, 10));
        if (day != null) day.put(metric, day.path(metric).asLong() + amount);
    }

    private boolean activeShop(JsonNode shop) {
        return demoEnabled || !List.of("fresh", "linen").contains(value(shop, "id"));
    }

    ObjectNode discoverLaundries(LaundryLocation location, String query, String serviceFilter, int page, int size) {
        check(page >= 0 && size >= 1 && size <= 50 && query.length() <= 200 && serviceFilter.length() <= 200, "Invalid search or pagination");
        ObjectNode state = load(false);
        var matches = new ArrayList<JsonNode>();
        String terms = directorySearchText(query);
        for (JsonNode shop : state.path("shops")) {
            if (!bookable(shop) || !LaundryLocation.matches(shop, location)) continue;
            var offeredServices = new ArrayList<String>();
            for (JsonNode service : shop.path("services")) {
                if (offered(service)) offeredServices.add(value(customerService(service), "name"));
            }
            if (!serviceFilter.isEmpty() && !offeredServices.contains(serviceFilter)) continue;
            String searchable = directorySearchText(String.join(" ", value(shop, "name"),
                value(shop, "address"), value(shop, "district"), value(shop, "city"), value(shop, "postalCode"),
                String.join(" ", offeredServices)));
            if (!terms.isEmpty() && !java.util.Arrays.stream(terms.split(" ")).allMatch(searchable::contains)) continue;
            matches.add(shop);
        }
        matches.sort(java.util.Comparator.comparing((JsonNode shop) -> value(shop, "name"), String.CASE_INSENSITIVE_ORDER)
            .thenComparing(shop -> value(shop, "id")));
        int start = (int) Math.min((long) page * size, matches.size());
        int end = Math.min(start + size, matches.size());
        ObjectNode result = json.createObjectNode().put("page", page).put("size", size)
            .put("total", matches.size()).put("hasNext", end < matches.size());
        result.set("location", json.valueToTree(location));
        ArrayNode rows = result.putArray("laundries");
        for (JsonNode shop : matches.subList(start, end)) {
            ObjectNode listing = rows.addObject();
            for (String field : List.of("id", "name", "address", "city", "state", "district", "postalCode",
                    "hours", "turnaround", "turnaroundHours", "description")) {
                if (shop.has(field)) listing.set(field, shop.path(field));
            }
            ArrayNode services = listing.putArray("services");
            for (JsonNode service : shop.path("services")) {
                if (offered(service)) services.add(customerService(service));
            }
        }
        return result;
    }

    private boolean bookable(JsonNode shop) {
        boolean ready = !shop.path("setupRequired").asBoolean()
            || (value(shop, "address").length() >= 5 && !value(shop, "hours").isEmpty() && shop.path("catalogConfirmed").asBoolean());
        boolean hasService = java.util.stream.StreamSupport.stream(shop.path("services").spliterator(), false)
            .anyMatch(Marketplace::offered);
        return activeShop(shop) && hasService && !shop.path("paused").asBoolean() && !value(shop, "verificationStatus").equals("suspended")
            && (pilot(value(shop, "id")) || (ready && shop.path("verified").asBoolean()));
    }

    private static boolean offered(JsonNode service) {
        return service.path("offered").asBoolean(true);
    }

    private static ObjectNode customerService(JsonNode service) {
        ObjectNode display = ((ObjectNode) service).deepCopy();
        String type = value(service, "serviceType");
        if (!type.isBlank()) display.put("name", value(service, "name") + " · " + type);
        return display;
    }

    private boolean pilot(String shop) {
        return !pilotShop.isBlank() && pilotShop.equals(shop);
    }

    private boolean eligibleRider(JsonNode rider, JsonNode order, JsonNode job) {
        if (!rider.path("available").asBoolean() || value(rider, "verificationStatus").equals("suspended")) return false;
        if (!rider.path("verified").asBoolean() && !pilot(value(order, "shop"))) return false;
        String area = value(order, "serviceArea");
        String riderState = value(rider, "serviceState");
        String riderArea = value(rider, "serviceArea");
        if (riderState.isEmpty()) return area.isEmpty() || area.equalsIgnoreCase(riderArea);
        var shopAddress = LaundryLocation.fromAddress(value(order, "shopAddress"));
        String shopState = order.path("serviceState").asText(shopAddress.state());
        String shopCity = order.path("serviceCity").asText(shopAddress.area());
        String customerField = value(job, "leg").equals("pickup") ? "address" : "deliveryAddress";
        var customerStop = LaundryLocation.fromAddress(order.path(customerField).asText(value(order, "address")));
        return riderState.equalsIgnoreCase(shopState) && riderState.equalsIgnoreCase(customerStop.state())
            && (riderArea.equalsIgnoreCase(area) || riderArea.equalsIgnoreCase(shopCity))
            && riderArea.equalsIgnoreCase(customerStop.area());
    }

    private boolean visible(JsonNode order, Actor actor) {
        return switch (actor.role) {
            case "admin" -> true;
            case "customer" -> actor.id.equals(value(order, "customer"));
            case "business", "staff" -> actor.tenant.equals(value(order, "shop"));
            case "rider" -> {
                boolean allowed = false;
                for (JsonNode job : order.path("jobs")) {
                    if (actor.id.equals(value(job, "rider")) || value(job, "status").equals("open")) allowed = true;
                }
                yield allowed;
            }
            default -> false;
        };
    }

    private void apply(ObjectNode state, Actor actor, JsonNode input) {
        String action = value(input, "action");
        switch (action) {
            case "place" -> place(state, actor, input);
            case "saveDallasOutreach" -> saveDallasOutreach(state, actor, input);
            case "saveRecurring", "toggleRecurring" -> recurring(state, actor, input, action);
            case "submitApproval" -> {
                role(actor, "business");
                ObjectNode shop = find(state.path("shops"), actor.tenant);
                check(!shop.path("verified").asBoolean(), "This shop is already approved");
                check(!value(shop, "address").isBlank() && !value(shop, "hours").isBlank()
                    && shop.path("catalogConfirmed").asBoolean()
                    && java.util.stream.StreamSupport.stream(shop.path("services").spliterator(), false).anyMatch(Marketplace::offered),
                    "Save storefront details and confirm an offered service first");
                if (!shop.has("approvalSubmittedAt")) {
                    shop.put("approvalSubmittedAt", now());
                    audit(state, actor, action, actor.tenant);
                    notice(state, "admin", "Storefront submitted for approval: " + value(shop, "name"), actor.tenant);
                }
            }
            case "assistBatch" -> {
                role(actor, "admin");
                roleDispatchReviewer(actor);
                ArrayNode plan = dispatchPlan(state);
                check(!plan.isEmpty(), "No eligible online rider is free");
                if (!plan.equals(input.path("plan"))) throw new ResponseStatusException(HttpStatus.CONFLICT, "Dispatch changed. Refresh the preview.");
                for (JsonNode suggestion : plan) {
                    ObjectNode order = find(state.path("orders"), value(suggestion, "id"));
                    ObjectNode assignment = ((ObjectNode) suggestion).deepCopy().put("reason", "Accepted assisted dispatch preview");
                    jobAction(state, order, actor, assignment, "assign");
                }
            }
            case "saveAddress" -> {
                role(actor, "customer");
                String address = value(input, "address");
                check(address.length() >= 5, "Enter a complete address");
                ArrayNode addresses = actor.id.equals("customer") ? state.withArray("addresses")
                    : state.withObjectProperty("customerAddresses").withArray(actor.id);
                for (JsonNode other : addresses) if (other.asText().equals(address)) return;
                check(addresses.size() < 20, "Address limit reached");
                addresses.add(address);
            }
            case "readNotices" -> state.withArray("notices").forEach(notice -> {
                if (receivesNotice(actor, notice)) ((ObjectNode) notice).put("read", true);
            });
            case "storefront" -> {
                role(actor, "business");
                ObjectNode shop = find(state.path("shops"), actor.tenant);
                check(input.path("services").isArray(), "Enter service prices");
                for (JsonNode service : shop.path("services")) {
                    JsonNode update = find(input.path("services"), value(service, "id"));
                    ((ObjectNode) service).put("price", integer(update.path("price"), 50, 1_000_000));
                }
                shop.put("hours", required(input, "hours")).put("paused", input.path("paused").asBoolean());
                if (input.has("operatingDays")) {
                    String days = value(input, "operatingDays");
                    check(List.of("Mon–Sat", "Mon–Fri", "Every day", "Custom").contains(days), "Choose operating days");
                    shop.put("operatingDays", days);
                    if (days.equals("Custom")) {
                        shop.remove(List.of("opens", "closes"));
                    } else {
                        String opens = required(input, "opens");
                        String closes = required(input, "closes");
                        String timeFormat = "(?:[01][0-9]|2[0-3]):[0-5][0-9]";
                        check(opens.matches(timeFormat) && closes.matches(timeFormat), "Enter valid opening and closing times");
                        shop.put("opens", opens).put("closes", closes);
                    }
                }
                if (input.has("description")) {
                    String description = value(input, "description");
                    check(description.length() <= 500, "Keep the description within 500 characters");
                    shop.put("description", description);
                }
                if (input.has("address")) {
                    String address = required(input, "address");
                    check(address.length() >= 5, "Enter a complete shop address");
                    if (!address.equals(value(shop, "address"))) shop.remove(List.of("shopPin", "pinConfirmedAt", "city", "state"));
                    shop.put("address", address);
                }
                if (input.has("shopPin")) {
                    shop.remove(List.of("shopPin", "pinConfirmedAt"));
                    addPin(input, shop, "shopPin");
                    if (shop.has("shopPin")) shop.put("pinConfirmedAt", now());
                }
                if (input.has("district")) shop.put("district", value(input, "district"));
                if (input.has("state")) shop.put("state", LaundryLocation.state(value(input, "state")));
                if (input.has("city")) shop.put("city", LaundryLocation.area(value(input, "city")));
                shop.put("catalogConfirmed", true);
                if (input.has("postalCode")) {
                    String postalCode = value(input, "postalCode").toUpperCase(java.util.Locale.ROOT);
                    check(postalCode.isEmpty() || postalCode.matches("[A-Z0-9][A-Z0-9 -]{1,11}"), "Enter a valid postal code");
                    shop.put("postalCode", postalCode);
                }
                if (input.has("turnaroundHours")) {
                    int hours = integer(input.path("turnaroundHours"), 1, 336);
                    shop.put("turnaroundHours", hours).put("turnaround", hours + " hours");
                }
                audit(state, actor, action, actor.tenant);
            }
            case "catalog" -> {
                role(actor, "business");
                ObjectNode shop = find(state.path("shops"), actor.tenant);
                ArrayNode catalog = shop.withArray("services");
                String operation = value(input, "operation");
                if (operation.equals("remove")) {
                    check(catalog.size() > 1, "Keep at least one service in your catalog");
                    String service = value(input, "service");
                    find(catalog, service);
                    for (int i = 0; i < catalog.size(); i++) {
                        if (value(catalog.get(i), "id").equals(service)) {
                            catalog.remove(i);
                            break;
                        }
                    }
                } else if (operation.equals("availability")) {
                    check(input.path("offered").isBoolean(), "Choose service availability");
                    find(catalog, value(input, "service")).put("offered", input.path("offered").asBoolean());
                } else {
                    String name = required(input, "name");
                    String unit = required(input, "unit");
                    String serviceType = value(input, "serviceType");
                    check(name.length() <= 80 && unit.length() <= 30 && serviceType.length() <= 60,
                        "Enter a service name, type and short unit");
                    int cents = integer(input.path("price"), 50, 1_000_000);
                    ObjectNode service;
                    if (operation.equals("add")) {
                        check(catalog.size() < CATALOG_LIMIT, "Catalog limit reached");
                        service = catalog.addObject().put("id", id());
                    } else {
                        check(operation.equals("edit"), "Unknown catalog operation");
                        service = find(catalog, value(input, "service"));
                    }
                    service.put("name", name).put("unit", unit).put("price", cents);
                    if (input.has("serviceType")) service.put("serviceType", serviceType);
                }
                audit(state, actor, "catalog " + operation, shop.path("id").asText());
            }
            case "verify" -> {
                role(actor, "admin");
                String partner = value(input, "partner");
                if (input.has("directoryLocation")) {
                    String location = value(find(dallasDirectory, required(input, "directoryLocation")), "id");
                    String linkedShop = value(state.path("dallasOutreach").path(location), "shop");
                    check(!linkedShop.isEmpty() && linkedShop.equals(partner) && value(input, "kind").equals("shop"),
                        "The linked laundry changed. Refresh the directory and try again");
                }
                boolean riderPartner = value(input, "kind").equals("rider") || partner.equals("rider");
                ObjectNode entity = riderPartner ? rider(state, partner) : find(state.path("shops"), partner);
                if (!riderPartner && input.path("verified").asBoolean() && entity.path("approvalRequired").asBoolean()) {
                    check(entity.has("approvalSubmittedAt"), "The laundry must submit its storefront before approval");
                }
                entity.put("verified", input.path("verified").asBoolean());
                entity.put("verificationStatus", entity.path("verified").asBoolean() ? "approved" : "suspended");
                String owner = riderPartner ? partner : entity.path("owner").asText(partner + "-owner");
                notice(state, owner, entity.path("verified").asBoolean() ? "Verification approved" : "Partner suspended", partner);
                ObjectNode entry = audit(state, actor, entity.path("verified").asBoolean() ? "partner approved" : "partner suspended", partner);
                if (!value(input, "reason").isEmpty()) entry.put("reason", value(input, "reason"));
            }
            case "commission" -> {
                role(actor, "admin");
                int previous = state.path("commission").asInt();
                int percent = integer(input.path("percent"), 0, 50);
                state.put("commission", percent);
                audit(state, actor, action, "platform").put("previousPercent", previous).put("percent", percent)
                    .put("reason", value(input, "reason"));
            }
            case "availability" -> {
                role(actor, "rider");
                ObjectNode rider = rider(state, actor.id);
                check(!value(rider, "verificationStatus").equals("suspended")
                    && (rider.path("verified").asBoolean() || !pilotShop.isBlank()), "Rider is awaiting verification or suspended");
                if (input.has("serviceArea")) {
                    String requested = value(input, "serviceArea");
                    if (rider.has("serviceState")) {
                        check(requested.equalsIgnoreCase(value(rider, "serviceArea")), "Your jobs are limited to your registered service area");
                    } else {
                        rider.put("serviceArea", requested);
                    }
                }
                rider.put("available", input.path("available").asBoolean());
            }
            case "withdraw" -> {
                role(actor, "business", "rider");
                String account = account(actor);
                long amount = balance(state, account);
                check(amount > 0, "No available earnings");
                String id = id();
                transfer(state, account, "payout-pending", amount, id);
                state.withArray("payouts").addObject().put("id", id).put("account", account)
                    .put("owner", actor.id).put("amount", amount).put("status", "pending").put("at", now());
                audit(state, actor, action, id);
            }
            case "approvePayout", "declinePayout" -> {
                role(actor, "admin");
                ObjectNode payout = find(state.path("payouts"), value(input, "payout"));
                check(value(payout, "status").equals("pending"), "Payout has already been processed");
                String reference = value(payout, "id");
                long amount = payout.path("amount").asLong();
                if (action.equals("declinePayout")) {
                    String reason = required(input, "reason");
                    transfer(state, "payout-pending", value(payout, "account"), amount, reference);
                    payout.put("status", "declined").put("reason", reason);
                    notice(state, value(payout, "owner"), "Payout declined. Funds returned to available earnings.", reference);
                    audit(state, actor, action, reference).put("reason", reason);
                } else {
                    transfer(state, "payout-pending", "demo-payout", amount, reference);
                    payout.put("status", "simulated");
                    notice(state, value(payout, "owner"), "Demo payout approved", reference);
                    audit(state, actor, action, reference);
                }
                payout.put("reviewedAt", now()).put("reviewedBy", actor.id);
            }
            default -> updateOrder(state, actor, input, action);
        }
    }

    private static void validateEvidenceImage(byte[] bytes) {
        try (var stream = new javax.imageio.stream.MemoryCacheImageInputStream(new java.io.ByteArrayInputStream(bytes))) {
            var readers = javax.imageio.ImageIO.getImageReadersByFormatName("JPEG");
            if (!readers.hasNext()) throw new IllegalStateException("JPEG reader unavailable");
            var reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                check(reader.getWidth(0) <= 1200 && reader.getHeight(0) <= 1200, "Photo dimensions must be at most 1200 pixels");
                reader.read(0);
            } finally {
                reader.dispose();
            }
        } catch (java.io.IOException error) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Upload a valid JPEG photo");
        }
    }

    byte[] evidence(Actor actor, String id, String phase) {
        String photo = documentOrder(actor, id).path("evidence").path(phase).path("photo").asText();
        if (photo.isBlank()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Photo not found");
        return java.util.Base64.getDecoder().decode(photo);
    }

    private void recurring(ObjectNode state, Actor actor, JsonNode input, String action) {
        role(actor, "customer");
        ArrayNode schedules = state.withObjectProperty("recurring").withArray(actor.id);
        if (action.equals("saveRecurring")) {
            ObjectNode order = find(state.path("orders"), required(input, "order"));
            check(visible(order, actor), "Order is unavailable");
            stage(order, "delivered", "completed");
            check(schedules.size() < 30, "Schedule limit reached");
            Instant next;
            try {
                next = Instant.parse(required(input, "nextPickup"));
            } catch (java.time.format.DateTimeParseException error) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a valid pickup date");
            }
            check(next.isAfter(Instant.now()), "Choose a future pickup date");
            String frequency = required(input, "frequency");
            check(List.of("weekly", "fortnightly", "monthly").contains(frequency), "Choose a frequency");
            schedules.addObject().put("id", id()).put("order", value(order, "id")).put("number", value(order, "number"))
                .put("shop", value(order, "shop")).put("shopName", value(order, "shopName"))
                .put("frequency", frequency).put("nextPickup", next.toString()).put("active", true);
            return;
        }
        ObjectNode schedule = find(schedules, required(input, "schedule"));
        if (action.equals("toggleRecurring")) {
            check(input.path("active").isBoolean(), "Choose schedule status");
            schedule.put("active", input.path("active").asBoolean());
            return;
        }
    }

    private void advanceRecurring(ObjectNode state, Actor actor, String id, ObjectNode booking) {
        ObjectNode schedule = find(state.path("recurring").path(actor.id), id);
        check(schedule.path("active").asBoolean(), "Resume this schedule first");
        check(value(booking, "shop").equals(value(schedule, "shop")), "Booking does not match this schedule");
        Instant scheduled = Instant.parse(value(schedule, "nextPickup"));
        Instant booked = Instant.parse(value(booking, "pickupAt"));
        var date = (scheduled.isAfter(booked) ? scheduled : booked).atZone(ZoneOffset.UTC);
        var next = switch (value(schedule, "frequency")) {
            case "weekly" -> date.plusWeeks(1);
            case "fortnightly" -> date.plusWeeks(2);
            default -> date.plusMonths(1);
        };
        schedule.put("nextPickup", next.toInstant().toString()).put("lastBooking", value(booking, "id"));
    }

    private void roleDispatchReviewer(Actor actor) {
        if (!dispatchCorrectionOperators.contains(actor.id)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Dispatch reviewer permission is required");
        }
    }

    private ArrayNode dispatchPlan(ObjectNode state) {
        var busy = new java.util.HashSet<String>();
        var open = new java.util.ArrayList<java.util.Map.Entry<JsonNode, JsonNode>>();
        for (JsonNode order : state.path("orders")) {
            if (!demoEnabled && List.of("fresh", "linen").contains(value(order, "shop"))) continue;
            for (JsonNode job : order.path("jobs")) {
                String status = value(job, "status");
                if (List.of("assigned", "to laundry", "in transit").contains(status)) busy.add(value(job, "rider"));
                if (status.equals("open")) open.add(java.util.Map.entry(order, job));
            }
        }
        var suspended = new java.util.HashSet<>(sql.queryForList("SELECT id FROM accounts WHERE disabled = TRUE", String.class));
        ArrayNode plan = json.createArrayNode();
        ArrayNode candidates = riders(state);
        for (var task : open) {
            JsonNode order = task.getKey();
            JsonNode job = task.getValue();
            for (JsonNode candidate : candidates) {
                String id = value(candidate, "id");
                if (!candidate.path("verified").asBoolean() || !eligibleRider(candidate, order, job) || busy.contains(id)
                    || suspended.contains(id) || blockedRider(job, id)) continue;
                busy.add(id);
                plan.addObject().put("id", value(order, "id")).put("job", value(job, "id")).put("rider", id)
                    .put("number", value(order, "number")).put("leg", value(job, "leg")).put("riderName", value(candidate, "name"));
                break;
            }
        }
        return plan;
    }

    private void place(ObjectNode state, Actor actor, JsonNode input) {
        role(actor, "customer");
        String requestId = required(input, "requestId");
        for (JsonNode existing : state.path("orders")) {
            if (actor.id.equals(value(existing, "customer")) && requestId.equals(value(existing, "requestId"))) return;
        }
        ObjectNode shop = find(state.path("shops"), value(input, "shop"));
        check(bookable(shop), "Laundry is unavailable");
        String address = required(input, "address");
        String deliveryAddress = value(input, "deliveryAddress");
        if (deliveryAddress.isBlank()) deliveryAddress = address;
        check(address.length() >= 5 && deliveryAddress.length() >= 5, "Enter complete pickup and delivery addresses");
        Instant slot;
        try {
            slot = Instant.parse(value(input, "pickupAt"));
        } catch (RuntimeException error) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a pickup time");
        }
        check(slot.isAfter(Instant.now()), "Choose a future pickup time");
        JsonNode selections = input.path("items");
        check(selections.isArray() && !selections.isEmpty() && selections.size() <= shop.path("services").size(), "Select laundry services");
        String reference = id();
        String number = "OR-%04d".formatted(state.path("orders").size() + 1);
        ObjectNode order = json.createObjectNode().put("id", reference).put("number", number)
            .put("requestId", requestId).put("customer", actor.id).put("shop", value(shop, "id"))
            .put("shopName", value(shop, "name")).put("shopAddress", value(shop, "address"))
            .put("address", address).put("deliveryAddress", deliveryAddress).put("pickupAt", slot.toString())
            .put("promisedDeliveryAt", slot.plusSeconds((shop.path("turnaroundHours").asLong(48) + 2) * 3_600).toString())
            .put("note", value(input, "note")).put("createdAt", now()).put("refunded", 0)
            .put("commission", state.path("commission").asInt());
        order.put("serviceArea", value(shop, "district"));
        var serviceLocation = LaundryLocation.forStorefront(shop);
        if (!serviceLocation.state().isEmpty()) order.put("serviceState", serviceLocation.state());
        if (!serviceLocation.area().isEmpty()) order.put("serviceCity", serviceLocation.area());
        ArrayNode items = order.putArray("items");
        List<String> selected = new ArrayList<>();
        for (JsonNode selection : selections) {
            String serviceId = value(selection, "id");
            check(!selected.contains(serviceId), "Duplicate service");
            selected.add(serviceId);
            ObjectNode service = find(shop.path("services"), serviceId);
            check(offered(service), "This service is no longer offered");
            ObjectNode line = customerService(service);
            items.add(line.put("quantity", integer(selection.path("quantity"), 1, 100)));
        }
        if (shop.path("shopPin").isObject()) order.set("shopPin", shop.path("shopPin").deepCopy());
        addPin(input, order, "pickupPin");
        addPin(input, order, "deliveryPin");
        if (deliveryAddress.equals(address) && !order.has("deliveryPin") && order.has("pickupPin")) {
            order.set("deliveryPin", order.path("pickupPin").deepCopy());
        }
        for (String key : List.of("history", "jobs", "issues", "creditNotes")) order.putArray(key);
        long amount = total(order);
        order.set("estimatedItems", items.deepCopy());
        order.put("estimate", amount).put("total", amount);
        long applied = input.path("useCredit").asBoolean() ? Math.min(amount, balance(state, account(actor))) : 0;
        transfer(state, account(actor), "clearing", applied, reference);
        transfer(state, "demo-gateway", "clearing", amount - applied, reference);
        state.withArray("orders").insert(0, order);
        transition(state, order, actor, "placed");
        if (input.has("schedule")) advanceRecurring(state, actor, required(input, "schedule"), order);
        if (pilot(value(shop, "id"))) {
            makeJob(state, order, "pickup");
            transition(state, order, new Actor("pilot-dispatch", "system", null), "accepted");
        }
    }

    private static String trackingPin(JsonNode job) {
        return switch (value(job, "status")) {
            case "assigned" -> value(job, "leg").equals("pickup") ? "pickupPin" : "shopPin";
            case "to laundry" -> "shopPin";
            case "in transit" -> "deliveryPin";
            default -> "";
        };
    }

    private static boolean nearby(double lat, double lon, JsonNode pin) {
        double targetLat = pin.path("lat").asDouble();
        double dLat = Math.toRadians(targetLat - lat);
        double dLon = Math.toRadians(pin.path("lon").asDouble() - lon);
        double haversine = Math.pow(Math.sin(dLat / 2), 2)
            + Math.cos(Math.toRadians(lat)) * Math.cos(Math.toRadians(targetLat)) * Math.pow(Math.sin(dLon / 2), 2);
        return 12_742_000 * Math.asin(Math.sqrt(Math.min(1, haversine))) <= 250;
    }

    JsonNode trackingJob(Actor actor, String orderId, String jobId) {
        for (JsonNode job : readOrder(actor, orderId).path("jobs")) {
            if (jobId.equals(value(job, "id")) && job.has("trackingStop")) return job;
        }
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Tracking is unavailable for this assignment");
    }

    private void addPin(JsonNode input, ObjectNode order, String field) {
        JsonNode pin = input.path(field);
        if (pin.isMissingNode() || pin.isNull()) return;
        double latitude = pin.path("lat").asDouble(Double.NaN);
        double longitude = pin.path("lon").asDouble(Double.NaN);
        check(pin.path("lat").isNumber() && pin.path("lon").isNumber()
            && Math.abs(latitude) <= 90 && Math.abs(longitude) <= 180, "Invalid " + field);
        order.putObject(field).put("lat", latitude).put("lon", longitude);
    }

    private void updateOrder(ObjectNode state, Actor actor, JsonNode input, String action) {
        ObjectNode order = find(state.path("orders"), value(input, "id"));
        boolean claim = action.equals("claim") && actor.role.equals("rider")
            && eligibleRider(rider(state, actor.id), order, find(order.path("jobs"), value(input, "job")));
        if ((!visible(order, actor) && !claim) || (!demoEnabled && List.of("fresh", "linen").contains(value(order, "shop")))) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");
        switch (action) {
            case "accept" -> {
                role(actor, "business", "staff", "admin");
                stage(order, "placed");
                makeJob(state, order, "pickup");
                transition(state, order, actor, "accepted");
            }
            case "reject", "cancel" -> {
                if (action.equals("reject")) {
                    role(actor, "business", "staff", "admin");
                    stage(order, "placed");
                } else {
                    role(actor, "customer", "admin");
                    if (actor.role.equals("admin")) required(input, "reason");
                    stage(order, "placed", "accepted");
                }
                order.withArray("jobs").forEach(job -> ((ObjectNode) job).put("status", "cancelled"));
                refund(state, order, order.path("total").asLong());
                order.put("reason", value(input, "reason"));
                transition(state, order, actor, action.equals("reject") ? "rejected" : "cancelled");
            }
            case "claim", "assign", "assistDispatch", "escalateCustody", "releaseJob", "arrive", "correctTimeout", "location", "stopLocation", "pickup", "dropAtLaundry", "failPickup", "dispatch", "deliver" -> jobAction(state, order, actor, input, action);
            case "saveEvidence" -> {
                role(actor, "business", "staff");
                String phase = required(input, "phase");
                if (phase.equals("intake")) stage(order, "at laundry", "processing");
                else if (phase.equals("ready")) stage(order, "processing", "ready");
                else throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown evidence stage");
                String photo = input.path("photo").asText();
                byte[] bytes;
                try {
                    bytes = java.util.Base64.getDecoder().decode(photo);
                } catch (IllegalArgumentException error) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Upload a JPEG photo");
                }
                check(bytes.length > 4 && bytes.length <= 262144 && bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xd8
                    && bytes[bytes.length - 2] == (byte) 0xff && bytes[bytes.length - 1] == (byte) 0xd9, "Upload a JPEG photo of up to 256 KB");
                validateEvidenceImage(bytes);
                order.withObjectProperty("evidence").putObject(phase).put("photo", photo).put("at", now());
                audit(state, actor, "photo evidence " + phase, value(order, "id"));
            }
            case "intake" -> {
                role(actor, "business", "staff");
                JsonNode pickupJob = order.withArray("jobs").get(0);
                if (pickupJob != null && value(pickupJob, "status").equals("done")) stage(order, "at laundry", "picked up");
                else stage(order, "at laundry");
                JsonNode quantities = input.path("quantities");
                check(quantities.isArray() && quantities.size() == order.path("items").size(), "Confirm each item quantity");
                for (int i = 0; i < quantities.size(); i++) {
                    ((ObjectNode) order.path("items").get(i)).put("quantity", integer(quantities.get(i), 1, 100))
                        .put("tag", value(order, "number") + "-" + (i + 1));
                }
                if (input.has("condition")) order.put("intakeCondition", value(input, "condition"));
                if (input.has("intakeNote")) order.put("intakeNote", value(input, "intakeNote"));
                long previous = order.path("total").asLong();
                long finalTotal = total(order);
                transfer(state, "demo-gateway", "clearing", finalTotal - previous, value(order, "id"));
                transfer(state, "clearing", "credit:" + value(order, "customer"), previous - finalTotal, value(order, "id"));
                ObjectNode shop = find(state.path("shops"), value(order, "shop"));
                int sequence = shop.path("invoiceSequence").asInt() + 1;
                shop.put("invoiceSequence", sequence);
                order.put("total", finalTotal).put("invoice", "INV-%06d".formatted(sequence));
                transition(state, order, actor, "processing");
            }
            case "ready" -> {
                role(actor, "business", "staff");
                stage(order, "processing");
                makeJob(state, order, "delivery");
                transition(state, order, actor, "ready");
            }
            case "rework" -> {
                role(actor, "business", "staff");
                stage(order, "ready");
                ArrayNode jobs = order.withArray("jobs");
                check(value(jobs.get(1), "status").equals("open"), "Delivery is assigned");
                jobs.remove(1);
                transition(state, order, actor, "processing");
            }
            case "issue" -> {
                role(actor, "customer", "business", "staff");
                stage(order, "placed", "accepted", "picked up", "at laundry", "processing", "ready", "out for delivery", "delivered", "disputed");
                order.withArray("issues").addObject().put("reason", required(input, "reason"))
                    .put("actor", actor.id).put("at", now());
                notice(state, "admin", "Issue on " + value(order, "number"), value(order, "id"));
                if (value(order, "status").equals("delivered")) transition(state, order, actor, "disputed");
            }
            case "supportNote" -> {
                role(actor, "admin");
                String note = required(input, "reason");
                order.withArray("supportNotes").addObject().put("text", note).put("actor", actor.id).put("at", now());
                audit(state, actor, "support note added", value(order, "id"));
            }
            case "closeIssue" -> {
                role(actor, "admin");
                check(!value(order, "status").equals("disputed"), "Resolve the dispute to close its issues");
                int index = integer(input.path("issue"), 0, order.path("issues").size() - 1);
                ObjectNode issue = (ObjectNode) order.path("issues").get(index);
                check(!issue.has("resolvedAt"), "Issue is already closed");
                String resolution = required(input, "reason");
                issue.put("resolvedAt", now()).put("resolution", resolution);
                audit(state, actor, "issue closed", value(order, "id")).put("reason", resolution);
                notice(state, value(order, "customer"), "Issue reviewed for " + value(order, "number"), value(order, "id"));
            }
            case "openDispute" -> {
                role(actor, "admin");
                stage(order, "delivered");
                String reason = required(input, "reason");
                order.withArray("issues").addObject().put("reason", reason).put("actor", actor.id).put("at", now());
                transition(state, order, actor, "disputed");
            }
            case "complete", "resolve" -> {
                if (action.equals("resolve")) {
                    role(actor, "admin");
                    stage(order, "disputed");
                    order.put("resolution", required(input, "reason"));
                    int amount = input.has("amount") ? integer(input.path("amount"), 0, 1_000_000_600) : 0;
                    if (amount > 0) refund(state, order, amount);
                    order.withArray("issues").forEach(issue -> {
                        if (!issue.has("resolvedAt")) ((ObjectNode) issue).put("resolvedAt", now());
                    });
                } else {
                    role(actor, "customer");
                    stage(order, "delivered");
                }
                settle(state, order);
                transition(state, order, actor, "completed");
            }
            case "review" -> {
                role(actor, "customer");
                stage(order, "delivered", "completed");
                check(!order.has("review"), "This order has already been reviewed");
                order.putObject("review").put("business", integer(input.path("business"), 1, 5))
                    .put("rider", integer(input.path("rider"), 1, 5)).put("comment", value(input, "comment"));
                audit(state, actor, "order reviewed", value(order, "id"));
            }
            default -> throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown action");
        }
    }

    @Scheduled(fixedDelay = 5000)
    void sweepDispatchTimeouts() {
        sweepDispatchTimeouts(Instant.now());
    }

    void sweepDispatchTimeouts(Instant time) {
        transaction.executeWithoutResult(status -> {
            ObjectNode state = load(true);
            boolean changed = false;
            for (JsonNode order : state.path("orders")) {
                for (JsonNode item : order.path("jobs")) {
                    ObjectNode job = (ObjectNode) item;
                    if (!value(job, "status").equals("assigned")) continue;
                    if (!job.has("arrivalDeadline")) {
                        openArrivalWindow(order, job, time);
                        changed = true;
                    }
                    boolean arrived = job.has("arrivedAt");
                    String deadlineField = arrived ? "waitDeadline" : "arrivalDeadline";
                    Instant deadline = Instant.parse(value(job, deadlineField));
                    if (!time.isBefore(deadline)) {
                        String riderId = value(job, "rider");
                        String reason = arrived ? "handover wait expired" : "arrival not confirmed";
                        job.withArray("timeoutHistory").addObject().put("id", id()).put("rider", riderId)
                            .put("reason", reason).put("at", time.toString())
                            .put("windowStartsAt", value(job, "windowStartsAt"))
                            .put("deadline", deadline.toString());
                        audit(state, DISPATCH_SYSTEM, "job reopened after timeout", value(job, "id")).put("reason", reason);
                        reopenJob(state, (ObjectNode) order, job);
                        changed = true;
                    } else if (!job.has("warnedAt") && !time.isBefore(deadline.minus(Duration.ofMinutes(arrived ? 1 : 5)))) {
                        String reference = value(order, "id");
                        String riderMessage = arrived ? "Handover wait is almost over" : "Confirm arrival before the pickup deadline";
                        notice(state, value(job, "rider"), riderMessage + " for " + value(order, "number"), reference);
                        notice(state, value(order, "customer"), "Pickup is still pending for " + value(order, "number"), reference);
                        notice(state, "admin", riderMessage + " for " + value(order, "number"), reference);
                        job.put("warnedAt", time.toString());
                        changed = true;
                    }
                }
            }
            if (changed) sql.update("UPDATE marketplace SET body = ? WHERE id = 1", state.toString());
        });
    }

    private void openArrivalWindow(JsonNode order, ObjectNode job, Instant time) {
        Instant start = time;
        if (value(job, "leg").equals("pickup")) {
            String scheduled = value(order, "pickupAt");
            if (!scheduled.isEmpty() && Instant.parse(scheduled).isAfter(time)) start = Instant.parse(scheduled);
        }
        job.put("windowStartsAt", start.toString()).put("arrivalDeadline", start.plus(ARRIVAL_WINDOW).toString());
    }

    private boolean blockedRider(JsonNode job, String riderId) {
        for (JsonNode event : job.path("timeoutHistory")) {
            if (riderId.equals(value(event, "rider")) && !event.has("correctedAt")) return true;
        }
        return false;
    }

    private void reopenJob(ObjectNode state, ObjectNode order, ObjectNode job) {
        String previous = value(job, "rider");
        String field = handoffField(value(order, "status"));
        if (!field.isEmpty()) order.put(field, otp());
        job.remove(List.of("rider", "location", "windowStartsAt", "arrivalDeadline", "arrivedAt", "waitDeadline", "warnedAt"));
        job.put("status", "open");
        String reference = value(order, "id");
        String number = value(order, "number");
        notice(state, previous, "Your assignment for " + number + " has ended", reference);
        notice(state, value(order, "customer"), "We’re arranging another rider for " + number, reference);
        notice(state, "admin", "Pickup assignment reopened for " + number, reference);
        for (JsonNode candidate : riders(state)) {
            String riderId = value(candidate, "id");
            if (!riderId.equals(previous) && !blockedRider(job, riderId) && eligibleRider(candidate, order, job)) {
                notice(state, riderId, "Pickup job available for " + number, reference);
            }
        }
    }

    private void jobAction(ObjectNode state, ObjectNode order, Actor actor, JsonNode input, String action) {
        if (action.equals("escalateCustody")) {
            role(actor, "admin", "rider");
        } else {
            role(actor, List.of("assign", "assistDispatch", "releaseJob", "correctTimeout").contains(action) ? "admin" : "rider");
        }
        ObjectNode job = find(order.path("jobs"), value(input, "job"));
        String stateName = value(job, "status");
        if (action.equals("escalateCustody")) {
            if (actor.role.equals("rider")) check(actor.id.equals(value(job, "rider")), "This job is not assigned to you");
            check(List.of("to laundry", "in transit").contains(stateName), "Only a job in custody can be escalated");
            String reason = required(input, "reason");
            audit(state, actor, "custody escalated", value(job, "id")).put("reason", reason);
            order.withArray("issues").addObject().put("reason", reason).put("at", now()).put("actor", actor.id)
                .put("internal", true);
            notice(state, "admin", "Custody concern · " + value(order, "number"), value(order, "id"));
            notice(state, value(order, "customer"), "We are looking into a delivery issue for " + value(order, "number"), value(order, "id"));
            return;
        }
        if (action.equals("assistDispatch")) {
            if (!dispatchCorrectionOperators.contains(actor.id)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Dispatch reviewer permission is required");
            }
            check(stateName.equals("open"), "Only an open job can be assigned");
            var busy = new java.util.HashSet<String>();
            for (JsonNode existing : state.path("orders")) {
                for (JsonNode task : existing.path("jobs")) {
                    if (List.of("assigned", "to laundry", "in transit").contains(value(task, "status"))) busy.add(value(task, "rider"));
                }
            }
            var suspended = sql.queryForList("SELECT id FROM accounts WHERE disabled = TRUE", String.class);
            for (JsonNode candidate : riders(state)) {
                String id = value(candidate, "id");
                if (!candidate.path("verified").asBoolean() || !eligibleRider(candidate, order, job) || busy.contains(id)
                        || suspended.contains(id) || blockedRider(job, id)) continue;
                ObjectNode assignment = json.createObjectNode().put("job", value(job, "id")).put("rider", id)
                    .put("reason", "Assisted dispatch · verified, online and available");
                jobAction(state, order, actor, assignment, "assign");
                return;
            }
            throw new ResponseStatusException(HttpStatus.CONFLICT, "No eligible online rider is free for this job");
        }
        if (action.equals("correctTimeout")) {
            if (!dispatchCorrectionOperators.contains(actor.id)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Dispatch correction permission is required");
            }
            ObjectNode record = find(job.path("timeoutHistory"), required(input, "timeout"));
            check(!record.has("correctedAt"), "This timeout already has a correction");
            String reason = required(input, "reason");
            record.put("correction", reason).put("correctedAt", now()).put("correctedBy", actor.id);
            audit(state, actor, "timeout record corrected", value(job, "id")).put("reason", reason);
            return;
        }
        check(!List.of("done", "cancelled").contains(stateName), "Job is closed");
        if (action.equals("releaseJob")) {
            check(stateName.equals("assigned"), "Only assigned jobs that have not started can be released");
            String reason = required(input, "reason");
            reopenJob(state, order, job);
            audit(state, actor, "job assignment released", value(job, "id")).put("reason", reason);
            return;
        }
        if (List.of("assign", "claim").contains(action)) {
            String selected = action.equals("claim") ? actor.id : value(input, "rider");
            if (selected.isBlank() && demoEnabled) selected = "rider";
            JsonNode rider = rider(state, selected);
            var suspended = sql.queryForList("SELECT disabled FROM accounts WHERE id = ?", Boolean.class, selected);
            check(suspended.isEmpty() || !suspended.getFirst(), "Rider account is suspended");
            if (!stateName.equals("open")) throw new ResponseStatusException(HttpStatus.CONFLICT, "This job has already been claimed");
            check(eligibleRider(rider, order, job), "Go online in this order’s service area before claiming it");
            check(!blockedRider(job, selected), "This assignment is available to other riders");
            job.put("rider", selected).put("status", "assigned");
            openArrivalWindow(order, job, Instant.now());
            notice(state, selected, "Assigned " + value(job, "leg") + " for " + value(order, "number"), value(order, "id"));
            notice(state, value(order, "customer"), "Rider assigned for " + value(job, "leg"), value(order, "id"));
            ObjectNode assignment = audit(state, actor, action, value(job, "id"));
            if (input.has("reason")) assignment.put("reason", value(input, "reason"));
            return;
        }
        check(actor.id.equals(value(job, "rider")), "Claim this job first");
        Instant time = Instant.now();
        if (stateName.equals("assigned") && List.of("arrive", "pickup", "failPickup", "dispatch").contains(action)) {
            String deadline = value(job, job.has("arrivedAt") ? "waitDeadline" : "arrivalDeadline");
            if (!deadline.isEmpty() && !time.isBefore(Instant.parse(deadline))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Pickup window expired. Dispatch will reopen the job.");
            }
        }
        switch (action) {
            case "arrive" -> {
                check(stateName.equals("assigned"), "This pickup has already started");
                if (job.has("arrivedAt")) return;
                if (!job.has("arrivalDeadline")) openArrivalWindow(order, job, time);
                Instant start = Instant.parse(value(job, "windowStartsAt"));
                Instant waitStarts = start.isAfter(time) ? start : time;
                job.put("arrivedAt", time.toString()).put("waitDeadline", waitStarts.plus(HANDOVER_WAIT).toString());
                job.remove("warnedAt");
                audit(state, actor, "rider arrived for handover", value(job, "id"));
                notice(state, value(order, "customer"), "Rider reached the pickup point for " + value(order, "number"), value(order, "id"));
            }
            case "stopLocation" -> job.remove("location");
            case "location" -> {
                String destination = trackingPin(job);
                check(!destination.isEmpty(), "Location sharing is only available during an active assignment");
                String deadline = value(job, job.has("arrivedAt") ? "waitDeadline" : "arrivalDeadline");
                if (stateName.equals("assigned") && !deadline.isBlank()) {
                    check(time.isBefore(Instant.parse(deadline)), "The assignment has expired");
                }
                double lat = input.path("lat").asDouble(Double.NaN);
                double lon = input.path("lon").asDouble(Double.NaN);
                check(Math.abs(lat) <= 90 && Math.abs(lon) <= 180, "Invalid coordinates");
                job.putObject("location").put("lat", lat).put("lon", lon).put("at", now());
                var target = order.path(destination);
                double accuracy = input.path("accuracy").asDouble(Double.POSITIVE_INFINITY);
                if (target.isObject() && accuracy >= 0 && accuracy <= 80 &&
                    !destination.equals(value(job, "approachNotifiedFor")) && nearby(lat, lon, target)) {
                    job.put("approachNotifiedFor", destination);
                    boolean laundry = destination.equals("shopPin");
                    String recipient = laundry ? "shop:" + value(order, "shop") : value(order, "customer");
                    notice(state, recipient, "Rider is approaching for " + value(order, "number"), value(order, "id"));
                }
            }
            case "pickup", "failPickup" -> {
                stage(order, "accepted");
                check(value(job, "leg").equals("pickup"), "This is a delivery job");
                boolean failed = action.equals("failPickup");
                if (!failed) verifyProof(order, input, "pickupOtp", "Pickup");
                job.put("proof", failed ? required(input, "proof") : "Customer pickup PIN verified");
                job.remove("location");
                job.put("status", failed ? "cancelled" : "to laundry");
                if (failed) refund(state, order, order.path("total").asLong());
                transition(state, order, actor, failed ? "failed pickup" : "picked up");
            }
            case "dropAtLaundry" -> {
                stage(order, "picked up");
                check(value(job, "leg").equals("pickup") && stateName.equals("to laundry"), "Confirm customer pickup first");
                job.remove("location");
                verifyProof(order, input, "laundryOtp", "Laundry receiving");
                job.put("status", "done").put("droppedAt", now()).put("dropoffProof", "Laundry receiving PIN verified");
                transition(state, order, actor, "at laundry");
            }
            case "dispatch" -> {
                stage(order, "ready");
                check(value(job, "leg").equals("delivery") && stateName.equals("assigned"), "Claim the delivery job first");
                verifyProof(order, input, "collectionOtp", "Laundry collection");
                String collectedAt = now();
                job.remove("location");
                job.put("status", "in transit").put("collectedAt", collectedAt).put("collectionProof", "Laundry collection PIN verified");
                order.withArray("history").addObject().put("status", "collected from laundry")
                    .put("at", collectedAt).put("actor", actor.id);
                audit(state, actor, "collected from laundry", value(order, "id"));
                transition(state, order, actor, "out for delivery");
            }
            case "deliver" -> {
                stage(order, "out for delivery");
                check(value(job, "leg").equals("delivery") && stateName.equals("in transit"), "Delivery is not in transit");
                verifyProof(order, input, "otp", "Delivery");
                job.remove("location");
                job.put("status", "done").put("proof", "Customer delivery PIN verified");
                order.put("deliveredAt", now());
                boolean disputed = false;
                for (JsonNode issue : order.path("issues")) {
                    if (!issue.has("resolvedAt")) disputed = true;
                }
                transition(state, order, actor, disputed ? "disputed" : "delivered");
            }
            default -> throw new IllegalArgumentException("Unknown job action");
        }
    }

    private void verifyProof(JsonNode order, JsonNode input, String field, String leg) {
        byte[] expected = value(order, field).getBytes(StandardCharsets.UTF_8);
        byte[] provided = value(input, "proof").getBytes(StandardCharsets.UTF_8);
        check(expected.length == 6 && provided.length == 6 && MessageDigest.isEqual(expected, provided), leg + " PIN is incorrect");
    }

    private void makeJob(ObjectNode state, ObjectNode order, String leg) {
        ObjectNode job = order.withArray("jobs").addObject().put("id", id()).put("leg", leg).put("status", "open");
        for (JsonNode rider : riders(state)) {
            if (eligibleRider(rider, order, job)) {
                notice(state, value(rider, "id"), "New " + leg + " for " + value(order, "number"), value(order, "id"));
            }
        }
    }

    private static long shopShare(JsonNode order, long remaining) {
        long services = remaining - Math.min(DELIVERY, remaining);
        return services - Math.round(services * order.path("commission").asInt() / 100.0);
    }

    private void settle(ObjectNode state, ObjectNode order) {
        String reference = value(order, "id");
        long remaining = order.path("total").asLong() - order.path("refunded").asLong();
        long rider = Math.min(DELIVERY, remaining);
        long shop = shopShare(order, remaining);
        long commission = remaining - rider - shop;
        transfer(state, "clearing", "shop:" + value(order, "shop"), shop, reference);
        for (JsonNode job : order.path("jobs")) {
            if (value(job, "status").equals("done")) {
                long legShare = value(job, "leg").equals("pickup") ? (rider + 1) / 2 : rider / 2;
                transfer(state, "clearing", "rider:" + value(job, "rider"), legShare, reference);
                order.withArray("settledLegShares").addObject().put("rider", value(job, "rider"))
                    .put("order", value(order, "number")).put("leg", value(job, "leg")).put("amount", legShare);
            }
        }
        transfer(state, "clearing", "platform", commission, reference);
        order.put("settledAt", now());
    }

    private void refund(ObjectNode state, ObjectNode order, long amount) {
        long refunded = order.path("refunded").asLong();
        check(amount > 0 && amount <= order.path("total").asLong() - refunded, "Invalid refund amount");
        transfer(state, "clearing", "credit:" + value(order, "customer"), amount, value(order, "id"));
        order.put("refunded", refunded + amount);
        order.withArray("creditNotes").addObject().put("amount", amount).put("at", now());
        notice(state, value(order, "customer"), "Refund issued for " + value(order, "number"), value(order, "id"));
    }

    private long total(JsonNode order) {
        long amount = DELIVERY;
        for (JsonNode item : order.path("items")) amount += item.path("price").asLong() * item.path("quantity").asInt();
        return amount;
    }

    private String account(Actor actor) {
        return switch (actor.role) {
            case "business" -> "shop:" + actor.tenant;
            case "customer" -> "credit:" + actor.id;
            default -> actor.role + ":" + actor.id;
        };
    }

    private long balance(ObjectNode state, String account) {
        long balance = 0;
        for (JsonNode entry : state.path("ledger")) {
            if (account.equals(value(entry, "to"))) balance += entry.path("amount").asLong();
            if (account.equals(value(entry, "from"))) balance -= entry.path("amount").asLong();
        }
        return balance;
    }

    private void transfer(ObjectNode state, String from, String to, long amount, String reference) {
        if (amount > 0) state.withArray("ledger").addObject().put("from", from).put("to", to)
            .put("amount", amount).put("reference", reference).put("at", now());
    }

    private static String handoffField(String status) {
        return switch (status) {
            case "accepted" -> "pickupOtp";
            case "picked up" -> "laundryOtp";
            case "ready" -> "collectionOtp";
            case "out for delivery" -> "otp";
            default -> "";
        };
    }

    private void transition(ObjectNode state, ObjectNode order, Actor actor, String next) {
        String previousCode = handoffField(value(order, "status"));
        String nextCode = handoffField(next);
        if (!previousCode.equals(nextCode)) {
            order.remove(previousCode);
            if (!nextCode.isEmpty()) order.put(nextCode, otp());
        }
        order.put("status", next).withArray("history").addObject().put("status", next).put("at", now()).put("actor", actor.id);
        String message = value(order, "number") + " · " + next;
        notice(state, value(order, "customer"), message, value(order, "id"));
        ObjectNode shop = find(state.path("shops"), value(order, "shop"));
        notice(state, shop.path("owner").asText(value(order, "shop") + "-owner"), message, value(order, "id"));
        audit(state, actor, next, value(order, "id"));
    }

    private void notice(ObjectNode state, String user, String message, String reference) {
        state.withArray("notices").addObject().put("user", user).put("message", message)
            .put("reference", reference).put("read", false).put("at", now());
        outbox.orderUpdate(user, message);
    }

    private ObjectNode audit(ObjectNode state, Actor actor, String action, String reference) {
        return state.withArray("audit").addObject().put("actor", actor.id).put("action", action)
            .put("reference", reference).put("at", now());
    }

    private ObjectNode find(JsonNode items, String id) {
        for (JsonNode item : items) if (item.isObject() && !id.isBlank() && id.equals(value(item, "id"))) return (ObjectNode) item;
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Record not found");
    }

    static void role(Actor actor, String... allowed) {
        if (!List.of(allowed).contains(actor.role)) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "This role cannot perform that action");
    }

    private static void stage(JsonNode order, String... allowed) {
        if (!List.of(allowed).contains(value(order, "status"))) throw new ResponseStatusException(HttpStatus.CONFLICT, "Action unavailable at this order status");
    }

    static String value(JsonNode node, String field) {
        JsonNode input = node.path(field);
        if (!input.isTextual()) return "";
        String result = input.asText().strip();
        return result.substring(0, Math.min(300, result.length()));
    }

    private String required(JsonNode node, String field) {
        String result = value(node, field);
        check(!result.isBlank(), "Enter " + field);
        return result;
    }

    private int integer(JsonNode node, int min, int max) {
        check(node.isIntegralNumber() && node.canConvertToInt() && node.asInt() >= min && node.asInt() <= max, "Number outside allowed range");
        return node.asInt();
    }

    static void check(boolean condition, String message) {
        if (!condition) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static String otp() { return Integer.toString(1_000_000 + RANDOM.nextInt(1_000_000)).substring(1); }
    private static String id() { return UUID.randomUUID().toString(); }
    private static String now() { return Instant.now().toString(); }
}
