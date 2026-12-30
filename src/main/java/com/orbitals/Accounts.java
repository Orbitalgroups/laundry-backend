package com.orbitals;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PostConstruct;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.time.Instant;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
class Accounts {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();
    private record Credential(String id, String role, String tenant, String salt, String hash, boolean disabled) {}
    record DirectoryEntry(String id, String role, String tenant, String name, String email, String phone, boolean disabled) {}
    private static final String PLATFORM_INVITE = "@platform";
    private final JdbcTemplate sql;
    private final TransactionTemplate transaction;
    private final Marketplace marketplace;
    private final EmailOutbox outbox;
    private final String adminEmail;
    private final String adminPassword;
    private final boolean dallasTest;

    Accounts(JdbcTemplate sql, TransactionTemplate transaction, Marketplace marketplace, EmailOutbox outbox,
             @Value("${orbitals.admin-email}") String adminEmail,
             @Value("${orbitals.admin-password}") String adminPassword,
             @Value("${orbitals.dallas-test:false}") boolean dallasTest) {
        this.sql = sql;
        this.transaction = transaction;
        this.marketplace = marketplace;
        this.outbox = outbox;
        this.adminEmail = adminEmail;
        this.adminPassword = adminPassword;
        this.dallasTest = dallasTest;
    }

    @PostConstruct
    void initialize() {
        sql.execute("""
            CREATE TABLE IF NOT EXISTS accounts (
                email VARCHAR(254) PRIMARY KEY, id VARCHAR(40) NOT NULL,
                role VARCHAR(12) NOT NULL, tenant VARCHAR(40),
                salt VARCHAR(32) NOT NULL, password_hash VARCHAR(64) NOT NULL
            )
            """);
        sql.execute("ALTER TABLE accounts ADD COLUMN IF NOT EXISTS username VARCHAR(32)");
        sql.execute("ALTER TABLE accounts ADD COLUMN IF NOT EXISTS first_name VARCHAR(80)");
        sql.execute("ALTER TABLE accounts ADD COLUMN IF NOT EXISTS last_name VARCHAR(80)");
        sql.execute("ALTER TABLE accounts ADD COLUMN IF NOT EXISTS phone VARCHAR(16)");
        sql.execute("ALTER TABLE accounts ADD COLUMN IF NOT EXISTS display_name VARCHAR(100)");
        sql.execute("ALTER TABLE accounts ADD COLUMN IF NOT EXISTS disabled BOOLEAN NOT NULL DEFAULT FALSE");
        sql.execute("ALTER TABLE accounts ADD COLUMN IF NOT EXISTS discovery_state VARCHAR(2)");
        sql.execute("ALTER TABLE accounts ADD COLUMN IF NOT EXISTS discovery_area VARCHAR(100)");
        sql.execute("ALTER TABLE accounts ADD COLUMN IF NOT EXISTS discovery_zip VARCHAR(10)");
        sql.execute("ALTER TABLE accounts ADD COLUMN IF NOT EXISTS rider_registration_address VARCHAR(300)");
        sql.execute("CREATE UNIQUE INDEX IF NOT EXISTS accounts_username_idx ON accounts (username)");
        sql.execute("CREATE UNIQUE INDEX IF NOT EXISTS accounts_id_idx ON accounts (id)");
        sql.execute("""
            CREATE TABLE IF NOT EXISTS staff_invites (
                code VARCHAR(64) PRIMARY KEY, email VARCHAR(254) NOT NULL,
                tenant VARCHAR(40) NOT NULL, expires_at BIGINT NOT NULL
            )
            """);
        sql.execute("""
            CREATE TABLE IF NOT EXISTS email_preferences (
                account_id VARCHAR(40) PRIMARY KEY, verified BOOLEAN NOT NULL, updates BOOLEAN NOT NULL,
                challenge VARCHAR(64), expires_at BIGINT
            )
            """);
        sql.execute("""
            CREATE TABLE IF NOT EXISTS password_resets (
                email VARCHAR(254) PRIMARY KEY, challenge VARCHAR(64) NOT NULL, expires_at BIGINT NOT NULL
            )
            """);
        if (dallasTest) marketplace.configureDallasPilot();
        if (adminEmail.isBlank() && adminPassword.isEmpty()) return;
        String email = email(adminEmail);
        validatePassword(adminPassword);
        Integer existing = sql.queryForObject("SELECT COUNT(*) FROM accounts WHERE id = 'admin'", Integer.class);
        if (existing != null && existing == 0) insert(email, null, adminPassword, new Marketplace.Actor("admin", "admin", null));
    }

    Marketplace.Actor register(JsonNode input) {
        String email = email(Marketplace.value(input, "email"));
        String password = password(input);
        String requestedUsername = Marketplace.value(input, "username");
        String username = requestedUsername.isEmpty() ? null : username(requestedUsername);
        String role = Marketplace.value(input, "role");
        String district = Marketplace.value(input, "district");
        String address = Marketplace.value(input, "address");
        boolean hasContact = (role.equals("business") && input.has("confirmPassword"))
            || input.has("firstName") || input.has("lastName") || input.has("phone");
        boolean detailedSignup = role.equals("rider") || (role.equals("customer")
            && (hasContact || input.has("location") || input.has("confirmPassword")));
        Contact contact = hasContact || detailedSignup ? contact(input) : null;
        RegistrationAddress signupAddress = detailedSignup ? registrationAddress(input.path("location")) : null;
        boolean customerSignup = detailedSignup && role.equals("customer");
        boolean riderSignup = detailedSignup && role.equals("rider");
        String name = detailedSignup ? contactDisplayName(contact) : Marketplace.value(input, "name");
        if (hasContact || detailedSignup || role.equals("admin")) verifyNewPassword(input, password);
        Marketplace.check(List.of("customer", "business", "rider", "staff", "admin").contains(role), "Choose an available account type");
        Marketplace.check(!name.isBlank() && name.length() <= 100, "Enter a display name of up to 100 characters");
        if (role.equals("business")) {
            Marketplace.check(address.isEmpty() || address.length() >= 5, "Enter a complete shop address");
        }
        String id = UUID.randomUUID().toString();
        try {
            return transaction.execute(status -> {
                String tenant = role.equals("business") ? UUID.randomUUID().toString() : null;
                if (List.of("staff", "admin").contains(role)) {
                    tenant = redeemInvite(email, Marketplace.value(input, "invite"), role.equals("admin"));
                }
                var actor = new Marketplace.Actor(id, role, tenant);
                insert(email, username, password, actor);
                sql.update("UPDATE accounts SET display_name = ? WHERE id = ?", name, id);
                if (contact != null) saveContact(actor, contact);
                if (customerSignup) {
                    var location = signupAddress.location();
                    sql.update("UPDATE accounts SET discovery_state = ?, discovery_area = ?, discovery_zip = ? WHERE id = ?",
                        location.state(), location.area(), location.zip(), id);
                }
                if (riderSignup) {
                    sql.update("UPDATE accounts SET rider_registration_address = ? WHERE id = ?", signupAddress.formatted(), id);
                }
                marketplace.provision(actor, name, district, address, riderSignup ? signupAddress.location() : null);
                if (customerSignup) marketplace.recordCustomerRegistration(actor, signupAddress.formatted());
                else if (List.of("staff", "admin", "customer").contains(role)) marketplace.recordAccount(actor, "account registered", id, "");
                return actor;
            });
        } catch (DuplicateKeyException error) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "An account already uses that email or username");
        }
    }

    private record RegistrationAddress(LaundryLocation location, String formatted) {}

    private static RegistrationAddress registrationAddress(JsonNode input) {
        Marketplace.check(input.isObject(), "Enter your street address, city, state, and ZIP code");
        String street = profileText(input, "street", 120, false);
        String unit = profileText(input, "unit", 45, true);
        String city = profileText(input, "city", 90, false);
        String state = profileText(input, "state", 2, false);
        String zip = profileText(input, "zip", 10, false);
        Marketplace.check(street != null && street.length() >= 5 && city != null && state != null && zip != null,
            "Enter a complete street address, city, state, and ZIP code");
        var location = new LaundryLocation(LaundryLocation.state(state), LaundryLocation.area(city), LaundryLocation.zip(zip));
        String formatted = street + (unit == null || unit.isEmpty() ? "" : ", " + unit) + ", "
            + city + ", " + location.state() + " " + location.zip();
        return new RegistrationAddress(location, formatted);
    }

    private static String contactDisplayName(Contact contact) {
        String fullName = contact.firstName + " " + contact.lastName;
        return fullName.length() <= 100 ? fullName : contact.firstName;
    }

    String invite(Marketplace.Actor actor, JsonNode input) {
        if (!List.of("business", "admin").contains(actor.role())) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "This account cannot invite staff");
        String tenant = actor.role().equals("admin") ? PLATFORM_INVITE : actor.tenant();
        String email = email(Marketplace.value(input, "email"));
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        String code = HEX.formatHex(bytes);
        long now = Instant.now().getEpochSecond();
        transaction.executeWithoutResult(status -> {
            sql.update("DELETE FROM staff_invites WHERE expires_at <= ? OR (tenant = ? AND email = ?)", now, tenant, email);
            sql.update("INSERT INTO staff_invites (code, email, tenant, expires_at) VALUES (?, ?, ?, ?)",
                code, email, tenant, now + 86400);
            marketplace.recordAccount(actor, "staff invite created", tenant, "");
        });
        return code;
    }

    private String redeemInvite(String email, String code, boolean platform) {
        long now = Instant.now().getEpochSecond();
        List<String> tenants = sql.queryForList(
            "SELECT tenant FROM staff_invites WHERE code = ? AND email = ? AND expires_at > ? FOR UPDATE",
            String.class, code, email, now);
        if (tenants.isEmpty() || PLATFORM_INVITE.equals(tenants.getFirst()) != platform) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invite is invalid or expired");
        }
        sql.update("DELETE FROM staff_invites WHERE code = ?", code);
        return platform ? null : tenants.getFirst();
    }

    Map<String, Boolean> emailStatus(Marketplace.Actor actor) {
        boolean hasEmail = !sql.queryForList("SELECT email FROM accounts WHERE id = ?", String.class, actor.id()).isEmpty();
        List<Map<String, Boolean>> status = sql.query(
            "SELECT verified, updates FROM email_preferences WHERE account_id = ?",
            (row, index) -> Map.of("verified", row.getBoolean(1), "updates", row.getBoolean(2)),
            actor.id());
        return status.isEmpty() ? Map.of("available", outbox.enabled() && hasEmail, "verified", false, "updates", false)
            : Map.of("available", outbox.enabled() && hasEmail, "verified", status.getFirst().get("verified"), "updates", status.getFirst().get("updates"));
    }

    void requestEmailCode(Marketplace.Actor actor) {
        requireEmail();
        transaction.executeWithoutResult(status -> {
            var addresses = sql.queryForList("SELECT email FROM accounts WHERE id = ? FOR UPDATE", String.class, actor.id());
            Marketplace.check(!addresses.isEmpty(), "Email verification requires a registered account");
            if (emailStatus(actor).get("verified")) return;
            byte[] bytes = new byte[4];
            RANDOM.nextBytes(bytes);
            String code = HEX.formatHex(bytes);
            long expires = Instant.now().getEpochSecond() + 900;
            int changed = sql.update("UPDATE email_preferences SET challenge = ?, expires_at = ? WHERE account_id = ?",
                digest(code), expires, actor.id());
            if (changed == 0) {
                sql.update("INSERT INTO email_preferences (account_id, verified, updates, challenge, expires_at) VALUES (?, FALSE, FALSE, ?, ?)",
                    actor.id(), digest(code), expires);
            }
            outbox.enqueue(addresses.getFirst(), "Verify your Orbitals email",
                "Your Orbitals email verification code is " + code + ". It expires after 15 minutes.");
        });
    }

    void confirmEmail(Marketplace.Actor actor, JsonNode input) {
        requireEmail();
        String code = Marketplace.value(input, "code").toLowerCase(Locale.ROOT);
        int updated = sql.update("""
            UPDATE email_preferences SET verified = TRUE, challenge = NULL, expires_at = NULL
            WHERE account_id = ? AND challenge = ? AND expires_at > ?
            """, actor.id(), digest(code), Instant.now().getEpochSecond());
        Marketplace.check(updated == 1, "Email code is incorrect or expired");
    }

    void emailUpdates(Marketplace.Actor actor, boolean updates) {
        requireEmail();
        int updated = sql.update("UPDATE email_preferences SET updates = ? WHERE account_id = ? AND verified = TRUE",
            updates, actor.id());
        Marketplace.check(updated == 1, "Verify your email first");
    }

    private void requireEmail() {
        if (!outbox.enabled()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Email is disabled");
    }

    private static String digest(String text) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    boolean passwordResetAvailable() {
        return outbox.enabled();
    }

    void requestPasswordReset(JsonNode input) {
        requireEmail();
        String address = email(Marketplace.value(input, "email"));
        transaction.executeWithoutResult(status -> {
            var accounts = sql.queryForList("SELECT email FROM accounts WHERE email = ? FOR UPDATE", String.class, address);
            if (accounts.isEmpty()) return;
            byte[] bytes = new byte[12];
            RANDOM.nextBytes(bytes);
            String code = HEX.formatHex(bytes);
            sql.update("DELETE FROM password_resets WHERE email = ?", address);
            sql.update("INSERT INTO password_resets (email, challenge, expires_at) VALUES (?, ?, ?)",
                address, digest(code), Instant.now().getEpochSecond() + 900);
            outbox.enqueue(address, "Reset your Orbitals password",
                "Your Orbitals password reset code is " + code + ". It expires after 15 minutes.");
        });
    }

    String resetPassword(JsonNode input) {
        requireEmail();
        String address = email(Marketplace.value(input, "email"));
        String code = Marketplace.value(input, "code").toLowerCase(Locale.ROOT);
        String next = password(input);
        return transaction.execute(status -> {
            var ids = sql.queryForList("SELECT id FROM accounts WHERE email = ? FOR UPDATE", String.class, address);
            int consumed = sql.update("DELETE FROM password_resets WHERE email = ? AND challenge = ? AND expires_at > ?",
                address, digest(code), Instant.now().getEpochSecond());
            Marketplace.check(!ids.isEmpty() && consumed == 1, "Reset code is incorrect or expired");
            byte[] salt = new byte[16];
            RANDOM.nextBytes(salt);
            sql.update("UPDATE accounts SET salt = ?, password_hash = ? WHERE email = ?",
                HEX.formatHex(salt), HEX.formatHex(hash(next, salt)), address);
            return ids.getFirst();
        });
    }

    record Details(String firstName, String lastName, String phone, String email, String username) {}
    private record Contact(String firstName, String lastName, String phone) {}

    record CustomerProfile(String displayName, String firstName, String lastName, String phone,
                           String email, String username, LaundryLocation location) {}

    CustomerProfile customerProfile(Marketplace.Actor actor) {
        Marketplace.role(actor, "customer");
        var records = sql.query("""
            SELECT display_name, first_name, last_name, phone, email, username,
                discovery_state, discovery_area, discovery_zip FROM accounts WHERE id = ?
            """, (row, index) -> new CustomerProfile(row.getString(1), row.getString(2), row.getString(3),
                row.getString(4), row.getString(5), row.getString(6),
                new LaundryLocation(row.getString(7) == null ? "" : row.getString(7),
                    row.getString(8) == null ? "" : row.getString(8), row.getString(9) == null ? "" : row.getString(9))), actor.id());
        if (records.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Customer profile is unavailable");
        return records.getFirst();
    }

    CustomerProfile updateCustomerProfile(Marketplace.Actor actor, JsonNode input) {
        Marketplace.role(actor, "customer");
        Marketplace.check(input.isObject() && input.toString().length() <= 4096, "Invalid customer profile");
        String displayName = profileText(input, "displayName", 100, false);
        String firstName = profileText(input, "firstName", 80, false);
        String lastName = profileText(input, "lastName", 80, false);
        String phone = profileText(input, "phone", 40, true);
        if (phone != null) {
            phone = phone.replaceAll("[ ().-]", "");
            Marketplace.check(phone.isEmpty() || phone.matches("[+]?[0-9]{7,15}"), "Enter a valid phone number");
        }
        JsonNode location = input.path("location");
        Marketplace.check(location.isMissingNode() || location.isObject(), "Enter a location object");
        String state = profileText(location, "state", 2, true);
        String area = profileText(location, "area", 100, true);
        String zip = profileText(location, "zip", 10, true);
        int updated = sql.update("""
            UPDATE accounts SET display_name = COALESCE(?, display_name), first_name = COALESCE(?, first_name),
                last_name = COALESCE(?, last_name), phone = COALESCE(?, phone),
                discovery_state = COALESCE(?, discovery_state), discovery_area = COALESCE(?, discovery_area),
                discovery_zip = COALESCE(?, discovery_zip) WHERE id = ? AND role = 'customer'
            """, displayName, firstName, lastName, phone, state == null ? null : LaundryLocation.state(state),
            area, zip == null ? null : LaundryLocation.zip(zip), actor.id());
        if (updated != 1) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Customer profile is unavailable");
        return customerProfile(actor);
    }

    private static String profileText(JsonNode input, String key, int max, boolean allowEmpty) {
        if (!input.has(key)) return null;
        Marketplace.check(input.path(key).isTextual(), "Enter a valid " + key);
        String value = input.path(key).asText().strip();
        Marketplace.check((allowEmpty || !value.isEmpty()) && value.length() <= max, "Enter a valid " + key);
        return value;
    }

    Details details(Marketplace.Actor actor) {
        var records = sql.query("SELECT first_name, last_name, phone, email, username FROM accounts WHERE id = ?",
            (row, index) -> new Details(row.getString(1), row.getString(2), row.getString(3), row.getString(4), row.getString(5)), actor.id());
        if (records.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Account settings are unavailable");
        return records.getFirst();
    }

    Details updateDetails(Marketplace.Actor actor, JsonNode input) {
        saveContact(actor, contact(input));
        return details(actor);
    }

    private void saveContact(Marketplace.Actor actor, Contact contact) {
        int updated = sql.update("UPDATE accounts SET first_name = ?, last_name = ?, phone = ? WHERE id = ?",
            contact.firstName, contact.lastName, contact.phone, actor.id());
        if (updated != 1) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Account settings are unavailable");
    }

    private Contact contact(JsonNode input) {
        String first = Marketplace.value(input, "firstName");
        String last = Marketplace.value(input, "lastName");
        String phone = Marketplace.value(input, "phone").replaceAll("[ ().-]", "");
        Marketplace.check(!first.isEmpty() && first.length() <= 80, "Enter your first name");
        Marketplace.check(!last.isEmpty() && last.length() <= 80, "Enter your last name");
        Marketplace.check(phone.matches("[+]?[0-9]{7,15}"), "Enter a valid phone number");
        return new Contact(first, last, phone);
    }

    void changePassword(Marketplace.Actor actor, JsonNode input) {
        String current = input.path("currentPassword").asText("");
        Marketplace.check(current.length() >= 12 && current.length() <= 128, "Enter your current password");
        String next = password(input);
        verifyNewPassword(input, next);
        Marketplace.check(!current.equals(next), "Choose a different password");
        transaction.executeWithoutResult(status -> {
            record PasswordRow(String email, String salt, String hash) {}
            var rows = sql.query("SELECT email, salt, password_hash FROM accounts WHERE id = ? FOR UPDATE",
                (row, index) -> new PasswordRow(row.getString(1), row.getString(2), row.getString(3)), actor.id());
            if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Account settings are unavailable");
            var row = rows.getFirst();
            Marketplace.check(MessageDigest.isEqual(hash(current, HEX.parseHex(row.salt)), HEX.parseHex(row.hash)),
                "Current password is incorrect");
            byte[] salt = new byte[16];
            RANDOM.nextBytes(salt);
            sql.update("UPDATE accounts SET salt = ?, password_hash = ? WHERE id = ?",
                HEX.formatHex(salt), HEX.formatHex(hash(next, salt)), actor.id());
            sql.update("DELETE FROM password_resets WHERE email = ?", row.email);
        });
    }

    private void verifyNewPassword(JsonNode input, String password) {
        Marketplace.check(password.equals(input.path("confirmPassword").asText()), "Passwords must match");
        Marketplace.check(password.matches("(?s).*[A-Z].*") && password.matches("(?s).*[a-z].*")
            && password.matches("(?s).*[0-9].*") && password.matches("(?s).*\\p{Punct}.*"),
            "Use uppercase and lowercase letters, a number, and a special character");
    }

    List<DirectoryEntry> directory(Marketplace.Actor actor) {
        requireAdmin(actor);
        return sql.query("""
            SELECT id, role, tenant, first_name, last_name, display_name, email, phone, disabled
            FROM accounts ORDER BY role, email
            """, (row, index) -> {
                String first = row.getString("first_name");
                String name = first != null ? (first + " " + row.getString("last_name")).strip() : row.getString("display_name");
                return new DirectoryEntry(row.getString("id"), row.getString("role"), row.getString("tenant"),
                    name, row.getString("email"), row.getString("phone"), row.getBoolean("disabled"));
            });
    }

    List<DirectoryEntry> team(Marketplace.Actor actor) {
        if (!actor.role().equals("business")) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only laundry owners can view the team");
        return sql.query("""
            SELECT id, role, tenant, first_name, last_name, display_name, email, disabled
            FROM accounts WHERE tenant = ? AND role IN ('business', 'staff') ORDER BY role, email
            """, (row, index) -> {
                String first = row.getString("first_name");
                String name = first != null ? (first + " " + row.getString("last_name")).strip() : row.getString("display_name");
                return new DirectoryEntry(row.getString("id"), row.getString("role"), row.getString("tenant"),
                    name, row.getString("email"), null, row.getBoolean("disabled"));
            }, actor.tenant());
    }

    void setDisabled(Marketplace.Actor operator, JsonNode input) {
        requireAdmin(operator);
        String id = Marketplace.value(input, "id");
        String reason = Marketplace.value(input, "reason");
        Marketplace.check(!id.isBlank() && !id.equals(operator.id()) && !id.equals("admin"), "This account cannot be changed");
        Marketplace.check(input.path("disabled").isBoolean() && !reason.isBlank(), "Provide an account status and a reason");
        boolean disabled = input.path("disabled").asBoolean();
        transaction.executeWithoutResult(status -> {
            var targets = sql.query("SELECT id, role, tenant FROM accounts WHERE id = ? FOR UPDATE",
                (row, index) -> new Marketplace.Actor(row.getString(1), row.getString(2), row.getString(3)), id);
            if (targets.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Account not found");
            sql.update("UPDATE accounts SET disabled = ? WHERE id = ?", disabled, id);
            marketplace.recordAccount(operator, disabled ? "account suspended" : "account restored", id, reason);
        });
    }

    boolean disabled(Marketplace.Actor actor) {
        var values = sql.queryForList("SELECT disabled FROM accounts WHERE id = ?", Boolean.class, actor.id());
        return !values.isEmpty() && values.getFirst();
    }

    static void requireAdmin(Marketplace.Actor actor) {
        if (!actor.role().equals("admin")) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Platform staff access is required");
    }

    String firstName(Marketplace.Actor actor) {
        var names = sql.queryForList("SELECT first_name FROM accounts WHERE id = ?", String.class, actor.id());
        return names.isEmpty() ? null : names.getFirst();
    }

    Marketplace.Actor login(JsonNode input) {
        String identifier = Marketplace.value(input, "username");
        if (identifier.isEmpty()) identifier = Marketplace.value(input, "email");
        String password = password(input);
        boolean emailLogin = identifier.contains("@");
        String lookup = identifier.toLowerCase(Locale.ROOT);
        List<Credential> results = sql.query(
            emailLogin
                ? "SELECT id, role, tenant, salt, password_hash, disabled FROM accounts WHERE email = ?"
                : "SELECT id, role, tenant, salt, password_hash, disabled FROM accounts WHERE username = ?",
            (row, index) -> new Credential(row.getString("id"), row.getString("role"), row.getString("tenant"),
                row.getString("salt"), row.getString("password_hash"), row.getBoolean("disabled")), lookup);
        Credential found = results.isEmpty() ? null : results.getFirst();
        byte[] calculated = hash(password, found == null ? new byte[16] : HEX.parseHex(found.salt));
        if (found == null || !MessageDigest.isEqual(calculated, HEX.parseHex(found.hash)) || found.disabled) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Username or password is incorrect");
        }
        return new Marketplace.Actor(found.id, found.role, found.tenant);
    }

    private void insert(String email, String username, String password, Marketplace.Actor actor) {
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        sql.update("INSERT INTO accounts (email, username, id, role, tenant, salt, password_hash) VALUES (?, ?, ?, ?, ?, ?, ?)",
            email, username, actor.id(), actor.role(), actor.tenant(), HEX.formatHex(salt), HEX.formatHex(hash(password, salt)));
    }

    private static byte[] hash(String password, byte[] salt) {
        var spec = new PBEKeySpec(password.toCharArray(), salt, 600_000, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("Password hashing is unavailable", error);
        } finally {
            spec.clearPassword();
        }
    }

    private static String email(String input) {
        String normalized = input.strip().toLowerCase(Locale.ROOT);
        Marketplace.check(normalized.length() <= 254 && normalized.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+"), "Enter a valid email address");
        return normalized;
    }

    private static String username(String input) {
        String normalized = input.toLowerCase(Locale.ROOT);
        Marketplace.check(normalized.matches("[a-z0-9][a-z0-9._-]{2,31}"),
            "Use 3–32 characters for your username. Start with a letter or number.");
        return normalized;
    }

    private static String password(JsonNode input) {
        String password = input.path("password").asText("");
        validatePassword(password);
        return password;
    }

    private static void validatePassword(String password) {
        Marketplace.check(password.length() >= 12 && password.length() <= 128, "Use a password between 12 and 128 characters");
    }
}
