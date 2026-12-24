package com.orbitals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class RiderRoutes {
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    private final ObjectMapper json;
    private final String key;
    private final String travelMode;

    RiderRoutes(ObjectMapper json,
                @Value("${orbitals.routes-key:}") String key,
                @Value("${orbitals.routes-travel-mode:DRIVE}") String travelMode) {
        this.json = json;
        this.key = key;
        this.travelMode = travelMode;
    }

    boolean enabled() {
        return !key.isBlank();
    }

    ObjectNode estimate(JsonNode job) {
        if (!enabled()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Route estimates are not configured");
        JsonNode origin = job.path("location");
        JsonNode destination = job.path("trackingTarget");
        if (!origin.isObject() || !destination.isObject()
                || Instant.parse(origin.path("at").asText()).isBefore(Instant.now().minusSeconds(90))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A recent rider position and destination pin are required");
        }
        ObjectNode body = json.createObjectNode().put("travelMode", travelMode)
            .put("routingPreference", "TRAFFIC_AWARE");
        waypoint(body, "origin", origin);
        waypoint(body, "destination", destination);
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://routes.googleapis.com/directions/v2:computeRoutes"))
            .timeout(Duration.ofSeconds(6)).header("Content-Type", "application/json")
            .header("X-Goog-Api-Key", key)
            .header("X-Goog-FieldMask", "routes.duration,routes.distanceMeters")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
        try {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Route estimate is temporarily unavailable");
            }
            var route = json.readTree(response.body()).path("routes").path(0);
            if (route.isMissingNode()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No road route is available");
            ObjectNode result = json.createObjectNode().put("duration", route.path("duration").asText())
                .put("distanceMeters", route.path("distanceMeters").asInt())
                .put("at", Instant.now().toString()).put("travelMode", travelMode);
            return result;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Route estimate is temporarily unavailable");
        } catch (IOException error) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Route estimate is temporarily unavailable");
        }
    }

    private static void waypoint(ObjectNode body, String key, JsonNode pin) {
        body.putObject(key).putObject("location").putObject("latLng")
            .put("latitude", pin.path("lat").asDouble()).put("longitude", pin.path("lon").asDouble());
    }
}
