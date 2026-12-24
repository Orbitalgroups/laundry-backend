package com.orbitals;

import jakarta.annotation.PostConstruct;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class EmailOutbox {
    private static final Logger LOG = LoggerFactory.getLogger(EmailOutbox.class);
    private record Pending(String id, String email, String subject, String body, int tries) {}
    private final JdbcTemplate sql;
    private final TransactionTemplate transaction;
    private final ObjectProvider<JavaMailSender> mail;
    private final boolean enabled;
    private final String from;

    EmailOutbox(JdbcTemplate sql, TransactionTemplate transaction, ObjectProvider<JavaMailSender> mail,
                @Value("${orbitals.email-enabled}") boolean enabled, @Value("${orbitals.email-from}") String from) {
        this.sql = sql;
        this.transaction = transaction;
        this.mail = mail;
        this.enabled = enabled;
        this.from = from;
    }

    @PostConstruct
    void initialize() {
        if (enabled && (from.isBlank() || mail.getIfAvailable() == null)) {
            throw new IllegalStateException("Set ORBITALS_EMAIL_FROM and configure SMTP before enabling email");
        }
        sql.execute("""
            CREATE TABLE IF NOT EXISTS email_outbox (
                id VARCHAR(36) PRIMARY KEY, recipient VARCHAR(254) NOT NULL,
                subject VARCHAR(180) NOT NULL, body TEXT NOT NULL, attempts INTEGER NOT NULL,
                available_at BIGINT NOT NULL, lease VARCHAR(36), state VARCHAR(10) NOT NULL
            )
            """);
    }

    boolean enabled() { return enabled; }

    void enqueue(String email, String subject, String body) {
        if (enabled) {
            sql.update("""
                INSERT INTO email_outbox (id, recipient, subject, body, attempts, available_at, state)
                VALUES (?, ?, ?, ?, 0, ?, 'pending')
                """, UUID.randomUUID().toString(), email, subject, body, Instant.now().getEpochSecond());
        }
    }

    void orderUpdate(String user, String text) {
        if (!enabled) return;
        for (String address : sql.queryForList("""
            SELECT a.email FROM accounts a JOIN email_preferences p ON p.account_id = a.id
            WHERE a.id = ? AND p.verified = TRUE AND p.updates = TRUE
            """, String.class, user)) {
            enqueue(address, "Orbitals update", text);
        }
    }

    @Scheduled(fixedDelay = 2000)
    void deliver() {
        if (!enabled) return;
        long now = Instant.now().getEpochSecond();
        String lease = UUID.randomUUID().toString();
        Pending row = transaction.execute(status -> {
            var candidates = sql.query("""
                SELECT id, recipient, subject, body, attempts FROM email_outbox
                WHERE state = 'pending' AND available_at <= ?
                ORDER BY available_at, id FETCH FIRST 1 ROW ONLY FOR UPDATE
                """, (result, index) -> new Pending(result.getString(1), result.getString(2), result.getString(3),
                    result.getString(4), result.getInt(5)), now);
            if (candidates.isEmpty()) return null;
            Pending next = candidates.getFirst();
            sql.update("UPDATE email_outbox SET lease = ?, available_at = ? WHERE id = ?", lease, now + 60, next.id);
            return next;
        });
        if (row == null) return;
        try {
            var message = new SimpleMailMessage();
            message.setFrom(from);
            message.setTo(row.email);
            message.setSubject(row.subject);
            message.setText(row.body);
            mail.getObject().send(message);
        } catch (RuntimeException error) {
            int attempts = row.tries + 1;
            long retryAt = Instant.now().getEpochSecond() + (30L << (attempts - 1));
            sql.update("""
                UPDATE email_outbox SET attempts = ?, available_at = ?, state = ?, lease = NULL
                WHERE id = ? AND lease = ?
                """, attempts, retryAt, attempts >= 5 ? "failed" : "pending", row.id, lease);
            LOG.warn("Email attempt {} failed for outbox entry {}", attempts, row.id);
            return;
        }
        sql.update("DELETE FROM email_outbox WHERE id = ? AND lease = ?", row.id, lease);
    }
}
