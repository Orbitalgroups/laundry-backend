package com.orbitals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.DigestUtils;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1")
class Api {
    private record Session(Marketplace.Actor actor, Instant expires) {}
    private record Attempts(Instant until, int count) {}
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Map<String, Attempts> authAttempts = new ConcurrentHashMap<>();
    private final Marketplace marketplace;
    private final Accounts accounts;
    private final RiderRoutes routes;
    private final boolean demoEnabled;

    Api(Marketplace marketplace, Accounts accounts, RiderRoutes routes, @Value("${orbitals.demo-enabled}") boolean demoEnabled) {
        this.marketplace = marketplace;
        this.accounts = accounts;
        this.routes = routes;
        this.demoEnabled = demoEnabled;
    }

    @Operation(summary = "Check service availability", description = "Returns the public feature flags. No login is required.")
    @GetMapping("/configuration")
    Map<String, Boolean> configuration() {
        return Map.of("demoEnabled", demoEnabled, "passwordResetEnabled", accounts.passwordResetAvailable(), "routeEstimatesEnabled", routes.enabled());
    }

    @PostMapping(value = "/demo-session", consumes = "application/json")
    Map<String, Object> session(@RequestBody JsonNode input, HttpServletRequest request) {
        if (!demoEnabled) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Demo sessions are disabled");
        throttle(request);
        Marketplace.Actor actor = Marketplace.DEMO.get(Marketplace.value(input, "account"));
        Marketplace.check(actor != null, "Unknown demo account");
        return issue(actor);
    }

    @PostMapping(value = "/auth/register", consumes = "application/json")
    ResponseEntity<Map<String, Object>> register(@RequestBody JsonNode input, HttpServletRequest request) {
        throttle(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(issue(accounts.register(input)));
    }

    @Operation(summary = "Sign in", description = "Send your email or username and password. Use the token in the response to authorize other requests.",
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
            content = @Content(mediaType = "application/json", examples = {
                @ExampleObject(name = "Email", value = """
                    {"email":"you@example.test","password":"your-password"}
                    """),
                @ExampleObject(name = "Username", value = """
                    {"username":"your-username","password":"your-password"}
                    """)
            })))
    @PostMapping(value = "/auth/login", consumes = "application/json")
    Map<String, Object> login(@RequestBody JsonNode input, HttpServletRequest request) {
        throttle(request);
        Marketplace.Actor actor = accounts.login(input);
        String expected = Marketplace.value(input, "expectedRole");
        if (!expected.isEmpty() && !expected.equals(actor.role())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Use a " + expected + " account to sign in to this app");
        }
        return issue(actor);
    }

    @PostMapping(value = "/auth/staff-invites", consumes = "application/json")
    Map<String, String> staffInvite(@RequestHeader(value = "Authorization", required = false) String authorization,
                                    @RequestBody JsonNode input) {
        return Map.of("code", accounts.invite(actor(authorization), input));
    }

    @GetMapping("/admin/directory")
    java.util.List<Accounts.DirectoryEntry> directory(@RequestHeader(value = "Authorization", required = false) String authorization) {
        return accounts.directory(actor(authorization));
    }

    @GetMapping("/auth/team")
    java.util.List<Accounts.DirectoryEntry> team(@RequestHeader(value = "Authorization", required = false) String authorization) {
        return accounts.team(actor(authorization));
    }

    @PostMapping(value = "/admin/account-status", consumes = "application/json")
    ResponseEntity<Void> accountStatus(@RequestHeader(value = "Authorization", required = false) String authorization,
                                       @RequestBody JsonNode input) {
        accounts.setDisabled(actor(authorization), input);
        if (input.path("disabled").asBoolean()) {
            String id = Marketplace.value(input, "id");
            sessions.entrySet().removeIf(entry -> entry.getValue().actor().id().equals(id));
        }
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/auth/settings")
    Accounts.Details settings(@RequestHeader(value = "Authorization", required = false) String authorization) {
        return accounts.details(actor(authorization));
    }

    @PostMapping(value = "/auth/settings", consumes = "application/json")
    Accounts.Details settings(@RequestHeader(value = "Authorization", required = false) String authorization,
                              @RequestBody JsonNode input) {
        return accounts.updateDetails(actor(authorization), input);
    }

    @Operation(summary = "Read the signed-in customer's profile and discovery preferences")
    @GetMapping("/customer/profile")
    ResponseEntity<Accounts.CustomerProfile> customerProfile(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(accounts.customerProfile(actor(authorization)));
    }

    @Operation(summary = "Update the signed-in customer's profile and discovery preferences",
        description = "Omitted fields keep their current value. Use empty location fields to clear preferences.",
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
            content = @Content(mediaType = "application/json", examples = @ExampleObject(name = "Dallas profile", value = """
                {"firstName":"Alex","lastName":"Morgan","phone":"+12145550100","location":{"state":"TX","area":"Dallas","zip":"75201"}}
                """))))
    @PostMapping(value = "/customer/profile", consumes = "application/json")
    ResponseEntity<Accounts.CustomerProfile> updateCustomerProfile(
            @RequestHeader(value = "Authorization", required = false) String authorization, @RequestBody JsonNode input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(accounts.updateCustomerProfile(actor(authorization), input));
    }

    @Operation(summary = "Find bookable laundries",
        description = "Uses the customer's saved state, area and ZIP when filters are omitted. Pass an empty filter to ignore that preference for this search.")
    @GetMapping("/laundries")
    ResponseEntity<ObjectNode> laundries(@RequestHeader(value = "Authorization", required = false) String authorization,
                                        @RequestParam(required = false) String state,
                                        @RequestParam(required = false) String area,
                                        @RequestParam(required = false) String zip,
                                        @RequestParam(defaultValue = "") String q,
                                        @RequestParam(defaultValue = "") String service,
                                        @RequestParam(defaultValue = "0") int page,
                                        @RequestParam(defaultValue = "20") int size) {
        LaundryLocation saved = accounts.customerProfile(actor(authorization)).location();
        LaundryLocation requested = new LaundryLocation(state == null ? saved.state() : LaundryLocation.state(state),
            area == null ? saved.area() : LaundryLocation.area(area), zip == null ? saved.zip() : LaundryLocation.zip(zip));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(marketplace.discoverLaundries(requested, q, service, page, size));
    }

    @PostMapping(value = "/auth/change-password", consumes = "application/json")
    ResponseEntity<Void> changePassword(@RequestHeader(value = "Authorization", required = false) String authorization,
                                        @RequestBody JsonNode input) {
        Marketplace.Actor actor = actor(authorization);
        throttle("change-password:" + actor.id(), 8);
        accounts.changePassword(actor, input);
        String retained = token(authorization);
        sessions.entrySet().removeIf(entry -> !entry.getKey().equals(retained) && entry.getValue().actor().id().equals(actor.id()));
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/auth/email")
    Map<String, Boolean> email(@RequestHeader(value = "Authorization", required = false) String authorization) {
        return accounts.emailStatus(actor(authorization));
    }

    @PostMapping(value = "/auth/email", consumes = "application/json")
    Map<String, Boolean> emailAction(@RequestHeader(value = "Authorization", required = false) String authorization,
                                     @RequestBody JsonNode input) {
        Marketplace.Actor actor = actor(authorization);
        switch (Marketplace.value(input, "action")) {
            case "request" -> {
                throttle("email-request:" + actor.id(), 2);
                accounts.requestEmailCode(actor);
            }
            case "confirm" -> {
                throttle("email-confirm:" + actor.id(), 8);
                accounts.confirmEmail(actor, input);
            }
            case "updates" -> accounts.emailUpdates(actor, input.path("enabled").asBoolean());
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown email action");
        }
        return accounts.emailStatus(actor);
    }

    @PostMapping(value = "/auth/password-reset/request", consumes = "application/json")
    ResponseEntity<Void> requestPasswordReset(@RequestBody JsonNode input, HttpServletRequest request) {
        throttle("password-reset-request:" + request.getRemoteAddr(), 5);
        accounts.requestPasswordReset(input);
        return ResponseEntity.noContent().build();
    }

    @PostMapping(value = "/auth/password-reset/confirm", consumes = "application/json")
    ResponseEntity<Void> resetPassword(@RequestBody JsonNode input, HttpServletRequest request) {
        throttle("password-reset-confirm:" + request.getRemoteAddr(), 10);
        String id = accounts.resetPassword(input);
        sessions.entrySet().removeIf(entry -> entry.getValue().actor().id().equals(id));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/auth/logout")
    ResponseEntity<Void> logout(@RequestHeader(value = "Authorization", required = false) String authorization) {
        sessions.remove(token(authorization));
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/workspace")
    ResponseEntity<ObjectNode> workspace(@RequestHeader(value = "Authorization", required = false) String authorization) {
        Marketplace.Actor actor = actor(authorization);
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "private, no-store")
            .body(withFirstName(marketplace.read(actor), actor));
    }

    @Operation(summary = "Get the current state of one order")
    @GetMapping("/orders/{id}/tracking")
    ResponseEntity<ObjectNode> tracking(@RequestHeader(value = "Authorization", required = false) String authorization,
                                       @PathVariable String id, WebRequest request) {
        ObjectNode order = marketplace.readOrder(actor(authorization), id);
        String etag = "\"" + DigestUtils.md5DigestAsHex(order.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)) + "\"";
        if (request.checkNotModified(etag)) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED).cacheControl(CacheControl.noStore()).eTag(etag).build();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).eTag(etag).body(order);
    }

    @Operation(summary = "Update or stop sharing the assigned rider's location")
    @PostMapping(value = "/orders/{id}/jobs/{jobId}/location", consumes = "application/json")
    ResponseEntity<Void> location(@RequestHeader(value = "Authorization", required = false) String authorization,
                                  @PathVariable String id, @PathVariable String jobId, @RequestBody JsonNode input) {
        Marketplace.Actor rider = actor(authorization);
        Marketplace.check(input.isObject() && input.size() <= 4 && input.toString().length() <= 1024, "Invalid location body");
        ObjectNode change = ((ObjectNode) input).deepCopy().put("id", id).put("job", jobId)
            .put("action", input.path("stop").asBoolean() ? "stopLocation" : "location");
        marketplace.writeLocation(rider, change);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/admin/dallas-directory")
    ResponseEntity<ObjectNode> dallasDirectory(@RequestHeader(value = "Authorization", required = false) String authorization,
                                               @RequestParam(defaultValue = "") String q,
                                               @RequestParam(defaultValue = "") String city,
                                               @RequestParam(defaultValue = "") String zip,
                                               @RequestParam(defaultValue = "") String area,
                                               @RequestParam(defaultValue = "") String status,
                                               @RequestParam(defaultValue = "") String region) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(marketplace.dallasDirectory(actor(authorization), q.strip(), city.strip(), zip.strip(), area.strip(), status.strip(), region.strip()));
    }

    @GetMapping("/analytics")
    ObjectNode analytics(@RequestHeader(value = "Authorization", required = false) String authorization,
                         @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                         @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return marketplace.analytics(actor(authorization), from, to);
    }

    @GetMapping("/orders/{id}/jobs/{job}/route")
    ResponseEntity<ObjectNode> route(@RequestHeader(value = "Authorization", required = false) String authorization,
                                    @PathVariable String id, @PathVariable String job) {
        var viewer = actor(authorization);
        JsonNode tracking = marketplace.trackingJob(viewer, id, job);
        throttle("route:" + viewer.id(), 20);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(routes.estimate(tracking));
    }

    @GetMapping("/orders/{id}/documents/{kind}")
    ResponseEntity<byte[]> document(@RequestHeader(value = "Authorization", required = false) String authorization,
                                    @PathVariable String id, @PathVariable String kind) throws IOException {
        Marketplace.Actor actor = actor(authorization);
        if (kind.equals("tags") && actor.role().equals("customer")) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Garment tags are available to laundry staff");
        ObjectNode order = marketplace.documentOrder(actor, id);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF).cacheControl(CacheControl.noStore())
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                .filename(Marketplace.value(order, "number") + "-" + kind + ".pdf").build().toString())
            .body(OrderDocuments.render(order, kind));
    }

    @GetMapping(value = "/orders/{id}/evidence/{phase}", produces = MediaType.IMAGE_JPEG_VALUE)
    ResponseEntity<byte[]> evidence(@RequestHeader(value = "Authorization", required = false) String authorization,
                                    @PathVariable String id, @PathVariable String phase) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "private, no-store")
            .contentType(MediaType.IMAGE_JPEG).body(marketplace.evidence(actor(authorization), id, phase));
    }

    @PostMapping(value = "/actions", consumes = "application/json")
    ResponseEntity<ObjectNode> action(@RequestHeader(value = "Authorization", required = false) String authorization, @RequestBody JsonNode input) {
        Marketplace.check(input.isObject() && input.toString().length() <= (Marketplace.value(input, "action").equals("saveEvidence") ? 355_000 : 16_384), "Invalid action body");
        Marketplace.Actor actor = actor(authorization);
        if (actor.role().equals("rider") && java.util.List.of("pickup", "dropAtLaundry", "dispatch", "deliver").contains(Marketplace.value(input, "action"))) {
            throttle("handover:" + actor.id() + ":" + Marketplace.value(input, "action"), 8);
        }
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "private, no-store")
            .body(withFirstName(marketplace.write(actor, input), actor));
    }

    private ObjectNode withFirstName(ObjectNode data, Marketplace.Actor actor) {
        data.put("routeEstimatesEnabled", routes.enabled());
        String name = accounts.firstName(actor);
        if (name != null && !name.isBlank()) data.withObjectProperty("profile").put("firstName", name);
        return data;
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> error(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).body(Map.of("error", error.getReason()));
    }

    private Map<String, Object> issue(Marketplace.Actor actor) {
        Instant now = Instant.now();
        sessions.entrySet().removeIf(entry -> !entry.getValue().expires().isAfter(now));
        String token = UUID.randomUUID() + "." + UUID.randomUUID();
        sessions.put(token, new Session(actor, now.plus(Duration.ofHours(8))));
        return Map.of("token", token, "profile", actor);
    }

    private void throttle(HttpServletRequest request) {
        throttle("auth:" + request.getRemoteAddr(), 30);
    }

    private void throttle(String scope, int limit) {
        Instant now = Instant.now();
        authAttempts.entrySet().removeIf(entry -> !entry.getValue().until().isAfter(now));
        Attempts attempts = authAttempts.compute(scope, (key, previous) ->
            previous == null ? new Attempts(now.plusSeconds(60), 1) : new Attempts(previous.until(), Math.min(previous.count() + 1, limit + 1)));
        if (attempts.count() > limit) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Wait a minute before trying again");
    }

    private String token(String authorization) {
        return authorization != null && authorization.startsWith("Bearer ") ? authorization.substring(7) : "";
    }

    private Marketplace.Actor actor(String authorization) {
        Session session = sessions.get(token(authorization));
        if (session == null || session.expires().isBefore(Instant.now())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue");
        }
        if (accounts.disabled(session.actor())) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue");
        return session.actor();
    }
}
