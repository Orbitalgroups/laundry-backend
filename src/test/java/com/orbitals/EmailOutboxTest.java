package com.orbitals;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:email;DB_CLOSE_DELAY=-1",
    "orbitals.demo-enabled=true",
    "orbitals.email-enabled=true",
    "orbitals.email-from=sender@example.test"
})
@AutoConfigureMockMvc
class EmailOutboxTest {
    @TestConfiguration
    static class TestMailConfiguration {
        @Bean CapturedMail capturedMail() { return new CapturedMail(); }
    }

    static class CapturedMail extends JavaMailSenderImpl {
        final LinkedBlockingQueue<SimpleMailMessage> sent = new LinkedBlockingQueue<>();
        @Override public void send(SimpleMailMessage message) {
            sent.add(new SimpleMailMessage(message));
        }
    }

    @Autowired MockMvc web;
    @Autowired ObjectMapper json;
    @Autowired CapturedMail mail;

    @Test
    void verifiesAddressAndDeliversAnOptedInOrderUpdate() throws Exception {
        var registration = json.createObjectNode().put("role", "customer").put("email", "subscriber@example.test")
            .put("password", "example-email-password").put("name", "Subscriber");
        var signup = web.perform(post("/api/v1/auth/register").contentType("application/json").content(registration.toString()))
            .andReturn().getResponse();
        assertThat(signup.getStatus()).isEqualTo(201);
        String token = json.readTree(signup.getContentAsString()).path("token").asText();
        send(token, "/auth/email", "{\"action\":\"updates\",\"enabled\":true}", 400);
        send(token, "/auth/email", "{\"action\":\"request\"}", 200);
        SimpleMailMessage verification = mail.sent.poll(8, TimeUnit.SECONDS);
        assertThat(verification).isNotNull();
        assertThat(verification.getTo()).containsExactly("subscriber@example.test");
        var matcher = Pattern.compile("code is ([a-f0-9]{8})\\.").matcher(verification.getText());
        assertThat(matcher.find()).isTrue();
        send(token, "/auth/email", "{\"action\":\"confirm\",\"code\":\"" + matcher.group(1) + "\"}", 200);
        send(token, "/auth/email", "{\"action\":\"updates\",\"enabled\":true}", 200);
        var booking = json.createObjectNode().put("action", "place").put("shop", "fresh").put("requestId", "email-order")
            .put("address", "22 Main Street").put("pickupAt", java.time.Instant.now().plusSeconds(3600).toString());
        booking.putArray("items").addObject().put("id", "wash").put("quantity", 1);
        send(token, "/actions", booking.toString(), 200);
        SimpleMailMessage update = mail.sent.poll(8, TimeUnit.SECONDS);
        assertThat(update).isNotNull();
        assertThat(update.getText()).contains("placed");
    }

    @Test
    void resetsPasswordAndRevokesTheOldSession() throws Exception {
        var registration = json.createObjectNode().put("role", "customer").put("email", "reset@example.test")
            .put("password", "example-old-password").put("name", "Reset user");
        var signup = web.perform(post("/api/v1/auth/register").contentType("application/json").content(registration.toString()))
            .andReturn().getResponse();
        assertThat(signup.getStatus()).isEqualTo(201);
        String token = json.readTree(signup.getContentAsString()).path("token").asText();
        send("", "/auth/password-reset/request", "{\"email\":\"reset@example.test\"}", 204);
        SimpleMailMessage verification = mail.sent.poll(8, TimeUnit.SECONDS);
        assertThat(verification).isNotNull();
        var matcher = Pattern.compile("code is ([a-f0-9]{24})").matcher(verification.getText());
        assertThat(matcher.find()).isTrue();
        String reset = json.createObjectNode().put("email", "reset@example.test").put("code", matcher.group(1))
            .put("password", "example-new-password").toString();
        send("", "/auth/password-reset/confirm", reset, 204);
        send("", "/auth/password-reset/confirm", reset, 400);
        assertThat(web.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/workspace")
            .header("Authorization", "Bearer " + token)).andReturn().getResponse().getStatus()).isEqualTo(401);
        send("", "/auth/login", "{\"email\":\"reset@example.test\",\"password\":\"example-old-password\"}", 401);
        send("", "/auth/login", "{\"email\":\"reset@example.test\",\"password\":\"example-new-password\"}", 200);
    }

    private void send(String token, String path, String payload, int status) throws Exception {
        var response = web.perform(post("/api/v1" + path).header("Authorization", "Bearer " + token)
            .contentType("application/json").content(payload)).andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(status);
    }
}
