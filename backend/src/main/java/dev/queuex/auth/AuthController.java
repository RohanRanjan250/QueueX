package dev.queuex.auth;

import dev.queuex.common.ApiException;
import dev.queuex.config.QueueXProperties;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final JdbcTemplate jdbc;
    private final TokenService tokens;
    private final QueueXProperties props;

    public AuthController(JdbcTemplate jdbc, TokenService tokens, QueueXProperties props) {
        this.jdbc = jdbc;
        this.tokens = tokens;
        this.props = props;
    }

    public record Credentials(
            @NotBlank @Pattern(regexp = "^[a-zA-Z0-9_.-]{3,32}$") String username,
            @NotBlank @Size(min = 8, max = 128) String password) {}

    @PostMapping("/register")
    public Map<String, Object> register(@Valid @RequestBody Credentials c) {
        try {
            Long id = jdbc.queryForObject("INSERT INTO users (username, password_hash) VALUES (?, ?) RETURNING id",
                    Long.class, c.username().toLowerCase(), PasswordHasher.hash(c.password()));
            return session(id, c.username().toLowerCase());
        } catch (DuplicateKeyException e) {
            throw new ApiException(HttpStatus.CONFLICT, "USERNAME_TAKEN", "That username is taken");
        }
    }

    @PostMapping("/login")
    public Map<String, Object> login(@Valid @RequestBody Credentials c) {
        String username = c.username().toLowerCase();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, password_hash FROM users WHERE username = ?", username);
        // Hash even for unknown users, so response time does not reveal which usernames exist.
        String stored = rows.isEmpty() ? PasswordHasher.hash("dummy-password") : (String) rows.get(0).get("password_hash");
        if (!PasswordHasher.matches(c.password(), stored) || rows.isEmpty()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "BAD_CREDENTIALS", "Wrong username or password");
        }
        return session(((Number) rows.get(0).get("id")).longValue(), username);
    }

    @GetMapping("/me")
    public Map<String, Object> me(AuthUser user) {
        String name = jdbc.query("SELECT username FROM users WHERE id = ?",
                rs -> rs.next() ? rs.getString(1) : "user-" + user.id(), user.id());
        return Map.of("userId", user.id(), "username", name);
    }

    private Map<String, Object> session(long id, String username) {
        long exp = System.currentTimeMillis() + props.queue().sessionHours() * 3_600_000L;
        return Map.of("token", tokens.session(id, exp), "userId", id, "username", username, "expiresAt", exp);
    }
}
