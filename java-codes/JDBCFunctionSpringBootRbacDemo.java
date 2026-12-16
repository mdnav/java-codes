/*
 * Program 205: JDBC Function Spring Boot Role-Based Access Control (RBAC) Demo
 *
 * Maven dependencies:
 *   org.springframework.boot:spring-boot-starter-web
 *   org.springframework.boot:spring-boot-starter-jdbc
 *   org.springframework.boot:spring-boot-starter-security
 *   org.springframework.boot:spring-boot-starter-validation
 *   org.postgresql:postgresql (runtime)
 *
 * Java 17+, Spring Boot 3.x, Maven and PostgreSQL.
 *
 * application.properties:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   spring.sql.init.mode=always
 *
 * Environment variables: DB_URL, DB_USER, DB_PASSWORD
 *
 * Endpoints:
 *   POST /api/rbac/register
 *     {"username":"learner","password":"StrongPass123"}
 *   POST /api/rbac/login
 *     HTTP Basic credentials (username/password)
 *   GET /api/rbac/me
 *   GET /api/rbac/user-area
 *   GET /api/rbac/editor-area
 *   GET /api/rbac/admin-area
 *   GET /api/rbac/permissions
 *
 * Default role:
 *   New registrations receive ROLE_USER only.
 *
 * Roles and permissions:
 *   ROLE_USER   -> READ_PROFILE
 *   ROLE_EDITOR -> READ_PROFILE, EDIT_CONTENT
 *   ROLE_ADMIN  -> READ_PROFILE, EDIT_CONTENT, MANAGE_USERS
 *
 * For a simple demonstration this app uses HTTP Basic authentication.
 * Use HTTPS. For browser/mobile applications, prefer a properly configured
 * OAuth2/OIDC authorization server and short-lived access tokens.
 *
 * Security notes:
 *   - The registration request deliberately has no role field.
 *   - Role changes are performed only through a protected admin endpoint.
 *   - The example grants permissions based on roles in application code.
 *   - Use migrations rather than schema.sql for production deployments.
 */

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.UserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.Optional;

@SpringBootApplication
public class JDBCFunctionSpringBootRbacDemo {
    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootRbacDemo.class, args);
    }
}

@Configuration
@EnableMethodSecurity
class RbacSecurityConfiguration {

    @Bean
    PasswordEncoder rbacPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService rbacUserDetailsService(RbacRepository repository) {
        return username -> repository.findUserWithRoles(username)
                .map(user -> User.withUsername(user.username())
                        .password(user.passwordHash())
                        .authorities(user.roles().stream()
                                .map(SimpleGrantedAuthority::new).toList())
                        .build())
                .orElseThrow(() -> new UsernameNotFoundException("User not found."));
    }

    @Bean
    SecurityFilterChain rbacSecurityFilterChain(HttpSecurity http) throws Exception {
        return http
                .csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/rbac/register").permitAll()
                        .requestMatchers("/api/rbac/admin-area",
                                "/api/rbac/permissions/**").hasRole("ADMIN")
                        .requestMatchers("/api/rbac/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults())
                .build();
    }
}

record RbacRegistrationRequest(
        @NotBlank @Size(min = 3, max = 40)
        @Pattern(regexp = "^[A-Za-z0-9_]+$") String username,
        @NotBlank @Size(min = 10, max = 72) String password) {}

record RbacUser(String username, String passwordHash, List<String> roles) {}

record RbacRoleChangeRequest(
        @NotBlank @Pattern(regexp = "^ROLE_(USER|EDITOR|ADMIN)$") String role) {}

@Repository
class RbacRepository {
    private final JdbcTemplate jdbc;

    RbacRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void createUser(String username, String passwordHash) {
        jdbc.update("INSERT INTO rbac_users(username,password_hash) VALUES (?,?)",
                username, passwordHash);
        jdbc.update("INSERT INTO rbac_user_roles(username,role_name) VALUES (?,'ROLE_USER')",
                username);
    }

    public Optional<RbacUser> findUserWithRoles(String username) {
        List<RbacUser> users = jdbc.query(
                "SELECT u.username,u.password_hash,r.role_name "
                        + "FROM rbac_users u JOIN rbac_user_roles r "
                        + "ON r.username=u.username WHERE u.username=? ORDER BY r.role_name",
                rs -> {
                    java.util.ArrayList<String> roles = new java.util.ArrayList<>();
                    String foundUsername = null;
                    String passwordHash = null;
                    while (rs.next()) {
                        foundUsername = rs.getString("username");
                        passwordHash = rs.getString("password_hash");
                        roles.add(rs.getString("role_name"));
                    }
                    if (foundUsername == null) return List.of();
                    return List.of(new RbacUser(foundUsername, passwordHash, roles));
                }, username);
        return users.stream().findFirst();
    }

    public List<String> findRoles(String username) {
        return jdbc.queryForList(
                "SELECT role_name FROM rbac_user_roles WHERE username=? ORDER BY role_name",
                String.class, username);
    }

    public void addRole(String username, String role) {
        jdbc.update("INSERT INTO rbac_user_roles(username,role_name) VALUES (?,?) "
                + "ON CONFLICT (username,role_name) DO NOTHING", username, role);
    }

    public void removeRole(String username, String role) {
        jdbc.update("DELETE FROM rbac_user_roles WHERE username=? AND role_name=?",
                username, role);
    }

    public boolean userExists(String username) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM rbac_users WHERE username=?",
                Integer.class, username);
        return count != null && count > 0;
    }
}

@Service
class RbacService {
    private final RbacRepository repository;
    private final PasswordEncoder passwordEncoder;

    RbacService(RbacRepository repository, PasswordEncoder passwordEncoder) {
        this.repository = repository;
        this.passwordEncoder = passwordEncoder;
    }

    @Transactional
    public void register(RbacRegistrationRequest request) {
        repository.createUser(request.username(),
                passwordEncoder.encode(request.password()));
    }

    @Transactional
    public void changeRole(String username, String role) {
        if (!repository.userExists(username)) {
            throw new RbacUserNotFoundException();
        }
        if (!List.of("ROLE_USER", "ROLE_EDITOR", "ROLE_ADMIN").contains(role)) {
            throw new IllegalArgumentException("Unsupported role.");
        }
        repository.addRole(username, role);
    }

    public List<String> permissionsFor(List<String> roles) {
        java.util.Set<String> permissions = new java.util.TreeSet<>();
        for (String role : roles) {
            switch (role) {
                case "ROLE_USER" -> permissions.add("READ_PROFILE");
                case "ROLE_EDITOR" -> {
                    permissions.add("READ_PROFILE");
                    permissions.add("EDIT_CONTENT");
                }
                case "ROLE_ADMIN" -> {
                    permissions.add("READ_PROFILE");
                    permissions.add("EDIT_CONTENT");
                    permissions.add("MANAGE_USERS");
                }
                default -> { }
            }
        }
        return List.copyOf(permissions);
    }
}

class RbacUserNotFoundException extends RuntimeException {}

@RestController
@RequestMapping("/api/rbac")
class RbacController {
    private final RbacService service;
    private final RbacRepository repository;

    RbacController(RbacService service, RbacRepository repository) {
        this.service = service;
        this.repository = repository;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, String> register(
            @Valid @RequestBody RbacRegistrationRequest request) {
        try {
            service.register(request);
            return Map.of("message", "Account created with ROLE_USER.");
        } catch (DuplicateKeyException exception) {
            throw new RbacDuplicateUsernameException();
        }
    }

    @GetMapping("/me")
    public Map<String, Object> me(Authentication authentication) {
        List<String> roles = authentication.getAuthorities().stream()
                .map(authority -> authority.getAuthority()).sorted().toList();
        return Map.of("username", authentication.getName(),
                "roles", roles,
                "permissions", service.permissionsFor(roles));
    }

    @GetMapping("/user-area")
    public Map<String, String> userArea(Authentication authentication) {
        return Map.of("message", "Authenticated user access granted.",
                "username", authentication.getName());
    }

    @GetMapping("/editor-area")
    @org.springframework.security.access.prepost.PreAuthorize("hasAnyRole('EDITOR','ADMIN')")
    public Map<String, String> editorArea(Authentication authentication) {
        return Map.of("message", "Editor access granted.",
                "username", authentication.getName());
    }

    @GetMapping("/admin-area")
    @org.springframework.security.access.prepost.PreAuthorize("hasRole('ADMIN')")
    public Map<String, String> adminArea(Authentication authentication) {
        return Map.of("message", "Administrator access granted.",
                "username", authentication.getName());
    }

    @PostMapping("/permissions/{username}/roles")
    @org.springframework.security.access.prepost.PreAuthorize("hasRole('ADMIN')")
    public Map<String, String> grantRole(@PathVariable String username,
                                         @Valid @RequestBody RbacRoleChangeRequest request) {
        service.changeRole(username, request.role());
        return Map.of("message", "Role granted.",
                "username", username, "role", request.role());
    }

    @DeleteMapping("/permissions/{username}/roles/{role}")
    @org.springframework.security.access.prepost.PreAuthorize("hasRole('ADMIN')")
    public Map<String, String> revokeRole(@PathVariable String username,
                                         @PathVariable String role) {
        if (!List.of("ROLE_USER", "ROLE_EDITOR", "ROLE_ADMIN").contains(role)) {
            throw new IllegalArgumentException("Unsupported role.");
        }
        if (!repository.userExists(username)) throw new RbacUserNotFoundException();
        if ("ROLE_ADMIN".equals(role)
                && repository.findRoles(username).size() == 1) {
            throw new IllegalArgumentException(
                    "Cannot remove the user's only role; grant another role first.");
        }
        repository.removeRole(username, role);
        return Map.of("message", "Role revoked.",
                "username", username, "role", role);
    }
}

class RbacDuplicateUsernameException extends RuntimeException {}

@RestControllerAdvice
class RbacExceptionHandler {
    @ExceptionHandler(RbacDuplicateUsernameException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> duplicateUsername() {
        return Map.of("error", "Username is already registered.");
    }

    @ExceptionHandler(RbacUserNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> userNotFound() {
        return Map.of("error", "User not found.");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidRole(IllegalArgumentException exception) {
        return Map.of("error", exception.getMessage());
    }
}

/*
 * Create src/main/resources/schema.sql:
 *
 * CREATE TABLE IF NOT EXISTS rbac_users (
 *   id BIGSERIAL PRIMARY KEY,
 *   username VARCHAR(40) NOT NULL UNIQUE,
 *   password_hash VARCHAR(100) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS rbac_user_roles (
 *   username VARCHAR(40) NOT NULL REFERENCES rbac_users(username) ON DELETE CASCADE,
 *   role_name VARCHAR(30) NOT NULL
 *     CHECK (role_name IN ('ROLE_USER','ROLE_EDITOR','ROLE_ADMIN')),
 *   PRIMARY KEY(username, role_name)
 * );
 *
 * Bootstrap the first administrator using a controlled database migration or
 * secure administrative provisioning process. Example after creating account:
 *   INSERT INTO rbac_user_roles(username, role_name)
 *   VALUES ('admin', 'ROLE_ADMIN')
 *   ON CONFLICT DO NOTHING;
 *
 * Do not make a public "choose your role" registration field.
 *
 * IMPORTANT: HTTP Basic is used here for clarity. Disable it in production
 * unless protected by HTTPS and appropriate client-side credential handling.
 * For JWT/OIDC deployments, map trusted role claims to Spring authorities.
 */
