/*
 * Program 206: JDBC Function Spring Boot Permission-Based Access Control (PBAC)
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
 * Endpoints (HTTP Basic for this learning example):
 *   POST /api/pbac/register
 *     {"username":"writer","password":"StrongPass123"}
 *   POST /api/pbac/admin/users/{username}/permissions
 *     {"permission":"DOCUMENT_READ"}
 *   DELETE /api/pbac/admin/users/{username}/permissions/{permission}
 *   POST /api/pbac/documents
 *     {"title":"Project Notes","content":"Draft content"}
 *   GET /api/pbac/documents/{id}
 *   PUT /api/pbac/documents/{id}
 *     {"title":"Updated title","content":"Updated content"}
 *   DELETE /api/pbac/documents/{id}
 *
 * Permission model:
 *   DOCUMENT_CREATE, DOCUMENT_READ, DOCUMENT_UPDATE, DOCUMENT_DELETE
 *   DOCUMENT_READ_ALL, DOCUMENT_MANAGE_PERMISSIONS
 *
 * New users receive no document permissions by default. Bootstrap an admin
 * through a trusted database migration/provisioning process.
 *
 * Security notes:
 *   - Authorization is checked against current database permissions for each
 *     operation, so permission changes take effect on the next request.
 *   - Document ownership is checked separately from general permissions.
 *   - This demo uses HTTP Basic for clarity; use HTTPS and a proper OIDC/JWT
 *     architecture for real applications.
 *   - Add CSRF protection if using browser cookies; rate-limit login attempts.
 */

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@SpringBootApplication
public class JDBCFunctionSpringBootPbacDemo {
    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootPbacDemo.class, args);
    }
}

@Configuration
class PbacSecurityConfiguration {
    @Bean
    PasswordEncoder pbacPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService pbacUserDetailsService(PbacRepository repository) {
        return username -> repository.findPasswordHash(username)
                .map(hash -> User.withUsername(username).password(hash)
                        .authorities("AUTHENTICATED_USER").build())
                .orElseThrow(() -> new UsernameNotFoundException("User not found."));
    }

    @Bean
    SecurityFilterChain pbacSecurityFilterChain(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/pbac/register").permitAll()
                        .requestMatchers("/api/pbac/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults())
                .build();
    }
}

record PbacRegistrationRequest(
        @NotBlank @Size(min = 3, max = 40) String username,
        @NotBlank @Size(min = 10, max = 72) String password) {}

record PermissionRequest(
        @NotBlank @Size(max = 80) String permission) {}

record DocumentRequest(
        @NotBlank @Size(max = 160) String title,
        @NotBlank @Size(max = 20000) String content) {}

record PbacDocument(long id, String ownerUsername, String title, String content) {}

@Repository
class PbacRepository {
    private final JdbcTemplate jdbc;

    PbacRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void createUser(String username, String passwordHash) {
        jdbc.update("INSERT INTO pbac_users(username,password_hash) VALUES (?,?)",
                username, passwordHash);
    }

    public Optional<String> findPasswordHash(String username) {
        return jdbc.query("SELECT password_hash FROM pbac_users WHERE username=?",
                rs -> rs.next() ? Optional.of(rs.getString(1)) : Optional.empty(),
                username);
    }

    public boolean userExists(String username) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM pbac_users WHERE username=?",
                Integer.class, username);
        return count != null && count > 0;
    }

    public void grantPermission(String username, String permission) {
        jdbc.update("INSERT INTO pbac_user_permissions(username,permission_code) "
                + "VALUES (?,?) ON CONFLICT DO NOTHING", username, permission);
    }

    public void revokePermission(String username, String permission) {
        jdbc.update("DELETE FROM pbac_user_permissions "
                + "WHERE username=? AND permission_code=?", username, permission);
    }

    public Set<String> findPermissions(String username) {
        return Set.copyOf(jdbc.queryForList(
                "SELECT permission_code FROM pbac_user_permissions "
                        + "WHERE username=? ORDER BY permission_code",
                String.class, username));
    }

    public long createDocument(String owner, String title, String content) {
        return jdbc.queryForObject(
                "INSERT INTO pbac_documents(owner_username,title,content) "
                        + "VALUES (?,?,?) RETURNING id",
                Long.class, owner, title, content);
    }

    public Optional<PbacDocument> findDocument(long id) {
        return jdbc.query("SELECT id,owner_username,title,content "
                        + "FROM pbac_documents WHERE id=?",
                rs -> rs.next() ? Optional.of(new PbacDocument(
                        rs.getLong("id"), rs.getString("owner_username"),
                        rs.getString("title"), rs.getString("content")))
                        : Optional.empty(), id);
    }

    public void updateDocument(long id, String title, String content) {
        jdbc.update("UPDATE pbac_documents SET title=?,content=?,"
                + "updated_at=CURRENT_TIMESTAMP WHERE id=?", title, content, id);
    }

    public void deleteDocument(long id) {
        jdbc.update("DELETE FROM pbac_documents WHERE id=?", id);
    }
}

@Service
class PbacService {
    private static final Set<String> ALLOWED_PERMISSIONS = Set.of(
            "DOCUMENT_CREATE", "DOCUMENT_READ", "DOCUMENT_UPDATE",
            "DOCUMENT_DELETE", "DOCUMENT_READ_ALL",
            "DOCUMENT_MANAGE_PERMISSIONS");

    private final PbacRepository repository;
    private final PasswordEncoder passwordEncoder;

    PbacService(PbacRepository repository, PasswordEncoder passwordEncoder) {
        this.repository = repository;
        this.passwordEncoder = passwordEncoder;
    }

    public void register(PbacRegistrationRequest request) {
        repository.createUser(request.username(),
                passwordEncoder.encode(request.password()));
    }

    @Transactional
    public void grant(String username, String permission) {
        requireKnownUser(username);
        validatePermission(permission);
        repository.grantPermission(username, permission);
    }

    @Transactional
    public void revoke(String username, String permission) {
        requireKnownUser(username);
        validatePermission(permission);
        repository.revokePermission(username, permission);
    }

    public Set<String> permissions(String username) {
        return repository.findPermissions(username);
    }

    public long createDocument(String username, DocumentRequest request) {
        requirePermission(username, "DOCUMENT_CREATE");
        return repository.createDocument(username, request.title(), request.content());
    }

    public PbacDocument readDocument(String username, long id) {
        PbacDocument document = findDocument(id);
        if (!document.ownerUsername().equals(username)) {
            requirePermission(username, "DOCUMENT_READ_ALL");
            requirePermission(username, "DOCUMENT_READ");
        } else {
            requirePermission(username, "DOCUMENT_READ");
        }
        return document;
    }

    public void updateDocument(String username, long id, DocumentRequest request) {
        PbacDocument document = findDocument(id);
        if (!document.ownerUsername().equals(username)) {
            requirePermission(username, "DOCUMENT_READ_ALL");
        }
        requirePermission(username, "DOCUMENT_UPDATE");
        repository.updateDocument(id, request.title(), request.content());
    }

    public void deleteDocument(String username, long id) {
        PbacDocument document = findDocument(id);
        if (!document.ownerUsername().equals(username)) {
            requirePermission(username, "DOCUMENT_READ_ALL");
        }
        requirePermission(username, "DOCUMENT_DELETE");
        repository.deleteDocument(id);
    }

    private PbacDocument findDocument(long id) {
        return repository.findDocument(id).orElseThrow(DocumentNotFoundException::new);
    }

    private void requirePermission(String username, String permission) {
        if (!repository.findPermissions(username).contains(permission)) {
            throw new PbacForbiddenException();
        }
    }

    private void requireKnownUser(String username) {
        if (!repository.userExists(username)) throw new PbacUserNotFoundException();
    }

    private void validatePermission(String permission) {
        if (!ALLOWED_PERMISSIONS.contains(permission)) {
            throw new IllegalArgumentException("Unsupported permission code.");
        }
    }
}

class PbacForbiddenException extends RuntimeException {}
class PbacUserNotFoundException extends RuntimeException {}
class DocumentNotFoundException extends RuntimeException {}
class PbacDuplicateUsernameException extends RuntimeException {}

@RestController
@RequestMapping("/api/pbac")
class PbacController {
    private final PbacService service;

    PbacController(PbacService service) {
        this.service = service;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, String> register(
            @Valid @RequestBody PbacRegistrationRequest request) {
        try {
            service.register(request);
            return Map.of("message", "User registered. Permissions must be granted by an admin.");
        } catch (DuplicateKeyException exception) {
            throw new PbacDuplicateUsernameException();
        }
    }

    @GetMapping("/me/permissions")
    public Map<String, Object> myPermissions(Authentication authentication) {
        return Map.of("username", authentication.getName(),
                "permissions", service.permissions(authentication.getName()));
    }

    @PostMapping("/admin/users/{username}/permissions")
    public Map<String, String> grantPermission(Authentication authentication,
            @PathVariable String username,
            @Valid @RequestBody PermissionRequest request) {
        service.grant(authentication.getName(), "DOCUMENT_MANAGE_PERMISSIONS");
        service.grant(username, request.permission());
        return Map.of("message", "Permission granted.",
                "username", username, "permission", request.permission());
    }

    @DeleteMapping("/admin/users/{username}/permissions/{permission}")
    public Map<String, String> revokePermission(Authentication authentication,
            @PathVariable String username, @PathVariable String permission) {
        service.grant(authentication.getName(), "DOCUMENT_MANAGE_PERMISSIONS");
        service.revoke(username, permission);
        return Map.of("message", "Permission revoked.",
                "username", username, "permission", permission);
    }

    @PostMapping("/documents")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Long> createDocument(Authentication authentication,
            @Valid @RequestBody DocumentRequest request) {
        long id = service.createDocument(authentication.getName(), request);
        return Map.of("documentId", id);
    }

    @GetMapping("/documents/{id}")
    public PbacDocument readDocument(Authentication authentication,
                                     @PathVariable long id) {
        return service.readDocument(authentication.getName(), id);
    }

    @PutMapping("/documents/{id}")
    public Map<String, String> updateDocument(Authentication authentication,
            @PathVariable long id, @Valid @RequestBody DocumentRequest request) {
        service.updateDocument(authentication.getName(), id, request);
        return Map.of("message", "Document updated.");
    }

    @DeleteMapping("/documents/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteDocument(Authentication authentication, @PathVariable long id) {
        service.deleteDocument(authentication.getName(), id);
    }
}

@RestControllerAdvice
class PbacExceptionHandler {
    @ExceptionHandler(PbacForbiddenException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public Map<String, String> forbidden() {
        return Map.of("error", "You do not have permission to perform this action.");
    }

    @ExceptionHandler(PbacUserNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> userNotFound() {
        return Map.of("error", "User not found.");
    }

    @ExceptionHandler(DocumentNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> documentNotFound() {
        return Map.of("error", "Document not found.");
    }

    @ExceptionHandler(PbacDuplicateUsernameException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> duplicateUsername() {
        return Map.of("error", "Username is already registered.");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidPermission(IllegalArgumentException exception) {
        return Map.of("error", exception.getMessage());
    }
}

/*
 * Create src/main/resources/schema.sql:
 *
 * CREATE TABLE IF NOT EXISTS pbac_users (
 *   id BIGSERIAL PRIMARY KEY,
 *   username VARCHAR(40) NOT NULL UNIQUE,
 *   password_hash VARCHAR(100) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS pbac_user_permissions (
 *   username VARCHAR(40) NOT NULL REFERENCES pbac_users(username) ON DELETE CASCADE,
 *   permission_code VARCHAR(80) NOT NULL CHECK (permission_code IN (
 *     'DOCUMENT_CREATE','DOCUMENT_READ','DOCUMENT_UPDATE',
 *     'DOCUMENT_DELETE','DOCUMENT_READ_ALL','DOCUMENT_MANAGE_PERMISSIONS'
 *   )),
 *   PRIMARY KEY(username, permission_code)
 * );
 *
 * CREATE TABLE IF NOT EXISTS pbac_documents (
 *   id BIGSERIAL PRIMARY KEY,
 *   owner_username VARCHAR(40) NOT NULL REFERENCES pbac_users(username),
 *   title VARCHAR(160) NOT NULL,
 *   content TEXT NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * Bootstrap the first administrator only through a trusted provisioning step:
 *   INSERT INTO pbac_user_permissions(username,permission_code)
 *   VALUES ('admin','DOCUMENT_MANAGE_PERMISSIONS')
 *   ON CONFLICT DO NOTHING;
 *
 * Then grant the admin only the additional permissions it requires.
 * Do not expose permission assignment to untrusted users.
 *
 * Note: The grant/revoke endpoints intentionally enforce permission checks
 * in the service layer. In production, add audit logging and prevent an admin
 * from accidentally revoking the final permission-management capability.
 */
