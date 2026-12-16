/*
 * Program 208: JDBC Function Spring Boot Multi-Tenant Audit Logging Demo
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
 * HTTP Basic is used only to keep this example focused. Use HTTPS and a
 * production identity provider in real deployments.
 *
 * Endpoints:
 *   POST /api/audit-demo/register
 *     {"username":"alice","password":"StrongPass123"}
 *   POST /api/audit-demo/tenants
 *     {"name":"Acme"}
 *   POST /api/audit-demo/tenants/{tenantId}/members
 *     {"username":"bob","role":"MEMBER"}
 *   POST /api/audit-demo/tenants/{tenantId}/documents
 *     {"title":"Plan","content":"Initial draft"}
 *   PUT /api/audit-demo/tenants/{tenantId}/documents/{documentId}
 *     {"title":"Plan v2","content":"Updated draft"}
 *   DELETE /api/audit-demo/tenants/{tenantId}/documents/{documentId}
 *   GET /api/audit-demo/tenants/{tenantId}/audit
 *
 * Audit events record actor, tenant, action, resource type/id, timestamp,
 * and a small JSONB details object. The audit query is tenant-scoped and
 * restricted to tenant owners.
 *
 * Important:
 *   - Audit writes are performed in the same database transaction as the
 *     business change, so a failed operation does not leave a success event.
 *   - Do not store passwords, access tokens, reset tokens, session cookies,
 *     or other secrets in audit details.
 *   - For high-assurance audit trails, use append-only database permissions,
 *     immutable external storage, retention controls and monitoring.
 *   - Avoid logging full document contents; this demo logs only changed fields'
 *     names and document metadata.
 */

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@SpringBootApplication
public class JDBCFunctionSpringBootAuditLoggingDemo {
    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootAuditLoggingDemo.class, args);
    }
}

@Configuration
class AuditDemoSecurityConfiguration {
    @Bean
    PasswordEncoder auditDemoPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService auditDemoUserDetailsService(AuditDemoRepository repository) {
        return username -> repository.findPasswordHash(username)
                .map(hash -> User.withUsername(username).password(hash)
                        .authorities("AUTHENTICATED_USER").build())
                .orElseThrow(() -> new UsernameNotFoundException("User not found."));
    }

    @Bean
    SecurityFilterChain auditDemoSecurityFilterChain(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/audit-demo/register").permitAll()
                        .requestMatchers("/api/audit-demo/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults())
                .build();
    }
}

record AuditRegisterRequest(
        @NotBlank @Size(min = 3, max = 40)
        @Pattern(regexp = "^[A-Za-z0-9_]+$") String username,
        @NotBlank @Size(min = 10, max = 72) String password) {}

record AuditTenantRequest(@NotBlank @Size(max = 120) String name) {}

record AuditMemberRequest(
        @NotBlank @Size(min = 3, max = 40) String username,
        @NotBlank @Pattern(regexp = "^(OWNER|MEMBER)$") String role) {}

record AuditDocumentRequest(
        @NotBlank @Size(max = 160) String title,
        @NotBlank @Size(max = 20000) String content) {}

record AuditDocument(long id, long tenantId, String ownerUsername,
                     String title, String content) {}

record AuditEvent(long id, long tenantId, String actorUsername,
                  String action, String resourceType, String resourceId,
                  Instant occurredAt, String details) {}

@Repository
class AuditDemoRepository {
    private final JdbcTemplate jdbc;

    AuditDemoRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void createUser(String username, String passwordHash) {
        jdbc.update("INSERT INTO aud_users(username,password_hash) VALUES (?,?)",
                username, passwordHash);
    }

    public Optional<String> findPasswordHash(String username) {
        return jdbc.query("SELECT password_hash FROM aud_users WHERE username=?",
                rs -> rs.next() ? Optional.of(rs.getString(1)) : Optional.empty(),
                username);
    }

    public boolean userExists(String username) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM aud_users WHERE username=?",
                Integer.class, username);
        return count != null && count > 0;
    }

    public long createTenant(String name) {
        return jdbc.queryForObject(
                "INSERT INTO aud_tenants(name) VALUES (?) RETURNING id",
                Long.class, name);
    }

    public void addMember(long tenantId, String username, String role) {
        jdbc.update("INSERT INTO aud_tenant_members(tenant_id,username,role) "
                        + "VALUES (?,?,?) ON CONFLICT (tenant_id,username) "
                        + "DO UPDATE SET role=EXCLUDED.role",
                tenantId, username, role);
    }

    public Optional<String> findRole(long tenantId, String username) {
        return jdbc.query("SELECT role FROM aud_tenant_members "
                        + "WHERE tenant_id=? AND username=?",
                rs -> rs.next() ? Optional.of(rs.getString(1)) : Optional.empty(),
                tenantId, username);
    }

    public long createDocument(long tenantId, String owner,
                               String title, String content) {
        return jdbc.queryForObject(
                "INSERT INTO aud_documents(tenant_id,owner_username,title,content) "
                        + "VALUES (?,?,?,?) RETURNING id",
                Long.class, tenantId, owner, title, content);
    }

    public Optional<AuditDocument> findDocument(long tenantId, long documentId) {
        return jdbc.query("SELECT id,tenant_id,owner_username,title,content "
                        + "FROM aud_documents WHERE tenant_id=? AND id=?",
                rs -> rs.next() ? Optional.of(new AuditDocument(
                        rs.getLong("id"), rs.getLong("tenant_id"),
                        rs.getString("owner_username"), rs.getString("title"),
                        rs.getString("content"))) : Optional.empty(),
                tenantId, documentId);
    }

    public void updateDocument(long tenantId, long documentId,
                               String title, String content) {
        jdbc.update("UPDATE aud_documents SET title=?,content=?,"
                        + "updated_at=CURRENT_TIMESTAMP WHERE tenant_id=? AND id=?",
                title, content, tenantId, documentId);
    }

    public void deleteDocument(long tenantId, long documentId) {
        jdbc.update("DELETE FROM aud_documents WHERE tenant_id=? AND id=?",
                tenantId, documentId);
    }

    public void insertAuditEvent(long tenantId, String actor, String action,
                                 String resourceType, String resourceId,
                                 String detailsJson) {
        jdbc.update("INSERT INTO aud_events(tenant_id,actor_username,action,"
                        + "resource_type,resource_id,details) "
                        + "VALUES (?,?,?,?,?,CAST(? AS JSONB))",
                tenantId, actor, action, resourceType, resourceId, detailsJson);
    }

    public List<AuditEvent> findAuditEvents(long tenantId, int limit) {
        return jdbc.query("SELECT id,tenant_id,actor_username,action,resource_type,"
                        + "resource_id,occurred_at,details::text AS details "
                        + "FROM aud_events WHERE tenant_id=? "
                        + "ORDER BY occurred_at DESC,id DESC LIMIT ?",
                (rs, row) -> new AuditEvent(rs.getLong("id"),
                        rs.getLong("tenant_id"), rs.getString("actor_username"),
                        rs.getString("action"), rs.getString("resource_type"),
                        rs.getString("resource_id"),
                        rs.getTimestamp("occurred_at").toInstant(),
                        rs.getString("details")), tenantId, limit);
    }
}

@Service
class AuditDemoService {
    private final AuditDemoRepository repository;
    private final PasswordEncoder passwordEncoder;
    private final ObjectMapper objectMapper;

    AuditDemoService(AuditDemoRepository repository,
                     PasswordEncoder passwordEncoder,
                     ObjectMapper objectMapper) {
        this.repository = repository;
        this.passwordEncoder = passwordEncoder;
        this.objectMapper = objectMapper;
    }

    public void register(AuditRegisterRequest request) {
        repository.createUser(request.username(),
                passwordEncoder.encode(request.password()));
    }

    @Transactional
    public long createTenant(String actor, AuditTenantRequest request) {
        long tenantId = repository.createTenant(request.name());
        repository.addMember(tenantId, actor, "OWNER");
        audit(tenantId, actor, "TENANT_CREATED", "TENANT",
                Long.toString(tenantId), Map.of("name", request.name()));
        return tenantId;
    }

    @Transactional
    public void addMember(long tenantId, String actor, AuditMemberRequest request) {
        requireOwner(tenantId, actor);
        if (!repository.userExists(request.username())) {
            throw new AuditDemoUserNotFoundException();
        }
        repository.addMember(tenantId, request.username(), request.role());
        audit(tenantId, actor, "MEMBER_ROLE_CHANGED", "TENANT_MEMBER",
                request.username(), Map.of("role", request.role()));
    }

    @Transactional
    public long createDocument(long tenantId, String actor,
                               AuditDocumentRequest request) {
        requireMember(tenantId, actor);
        long id = repository.createDocument(tenantId, actor,
                request.title(), request.content());
        audit(tenantId, actor, "DOCUMENT_CREATED", "DOCUMENT",
                Long.toString(id), Map.of("title", request.title()));
        return id;
    }

    @Transactional
    public void updateDocument(long tenantId, String actor, long id,
                               AuditDocumentRequest request) {
        requireOwner(tenantId, actor);
        requireDocument(tenantId, id);
        repository.updateDocument(tenantId, id, request.title(), request.content());
        audit(tenantId, actor, "DOCUMENT_UPDATED", "DOCUMENT",
                Long.toString(id), Map.of("changedFields", List.of("title", "content")));
    }

    @Transactional
    public void deleteDocument(long tenantId, String actor, long id) {
        requireOwner(tenantId, actor);
        AuditDocument document = requireDocument(tenantId, id);
        repository.deleteDocument(tenantId, id);
        audit(tenantId, actor, "DOCUMENT_DELETED", "DOCUMENT",
                Long.toString(id), Map.of("title", document.title()));
    }

    public List<AuditEvent> auditTrail(long tenantId, String actor, int requestedLimit) {
        requireOwner(tenantId, actor);
        int safeLimit = Math.max(1, Math.min(requestedLimit, 100));
        return repository.findAuditEvents(tenantId, safeLimit);
    }

    private void requireOwner(long tenantId, String actor) {
        if (!"OWNER".equals(repository.findRole(tenantId, actor).orElse(null))) {
            throw new AuditDemoForbiddenException();
        }
    }

    private void requireMember(long tenantId, String actor) {
        if (repository.findRole(tenantId, actor).isEmpty()) {
            throw new AuditDemoForbiddenException();
        }
    }

    private AuditDocument requireDocument(long tenantId, long id) {
        return repository.findDocument(tenantId, id)
                .orElseThrow(AuditDemoResourceNotFoundException::new);
    }

    private void audit(long tenantId, String actor, String action,
                       String resourceType, String resourceId,
                       Map<String, Object> details) {
        try {
            repository.insertAuditEvent(tenantId, actor, action,
                    resourceType, resourceId, objectMapper.writeValueAsString(details));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Could not serialize audit details.", exception);
        }
    }
}

class AuditDemoForbiddenException extends RuntimeException {}
class AuditDemoUserNotFoundException extends RuntimeException {}
class AuditDemoResourceNotFoundException extends RuntimeException {}
class AuditDemoDuplicateUserException extends RuntimeException {}

@RestController
@RequestMapping("/api/audit-demo")
class AuditDemoController {
    private final AuditDemoService service;

    AuditDemoController(AuditDemoService service) {
        this.service = service;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, String> register(@Valid @RequestBody AuditRegisterRequest request) {
        try {
            service.register(request);
            return Map.of("message", "User registered.");
        } catch (DuplicateKeyException exception) {
            throw new AuditDemoDuplicateUserException();
        }
    }

    @PostMapping("/tenants")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Long> createTenant(Authentication authentication,
            @Valid @RequestBody AuditTenantRequest request) {
        return Map.of("tenantId", service.createTenant(
                authentication.getName(), request));
    }

    @PostMapping("/tenants/{tenantId}/members")
    public Map<String, String> addMember(Authentication authentication,
            @PathVariable long tenantId,
            @Valid @RequestBody AuditMemberRequest request) {
        service.addMember(tenantId, authentication.getName(), request);
        return Map.of("message", "Tenant membership updated and audited.");
    }

    @PostMapping("/tenants/{tenantId}/documents")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Long> createDocument(Authentication authentication,
            @PathVariable long tenantId,
            @Valid @RequestBody AuditDocumentRequest request) {
        return Map.of("documentId", service.createDocument(
                tenantId, authentication.getName(), request));
    }

    @PutMapping("/tenants/{tenantId}/documents/{documentId}")
    public Map<String, String> updateDocument(Authentication authentication,
            @PathVariable long tenantId, @PathVariable long documentId,
            @Valid @RequestBody AuditDocumentRequest request) {
        service.updateDocument(tenantId, authentication.getName(), documentId, request);
        return Map.of("message", "Document updated and audit event recorded.");
    }

    @DeleteMapping("/tenants/{tenantId}/documents/{documentId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteDocument(Authentication authentication,
            @PathVariable long tenantId, @PathVariable long documentId) {
        service.deleteDocument(tenantId, authentication.getName(), documentId);
    }

    @GetMapping("/tenants/{tenantId}/audit")
    public List<AuditEvent> auditTrail(Authentication authentication,
            @PathVariable long tenantId,
            @RequestParam(defaultValue = "50") int limit) {
        return service.auditTrail(tenantId, authentication.getName(), limit);
    }
}

@RestControllerAdvice
class AuditDemoExceptionHandler {
    @ExceptionHandler(AuditDemoForbiddenException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public Map<String, String> forbidden() {
        return Map.of("error", "You are not authorized for this tenant or action.");
    }

    @ExceptionHandler(AuditDemoUserNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> userNotFound() {
        return Map.of("error", "User not found.");
    }

    @ExceptionHandler(AuditDemoResourceNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> resourceNotFound() {
        return Map.of("error", "Resource not found in this tenant.");
    }

    @ExceptionHandler(AuditDemoDuplicateUserException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> duplicateUser() {
        return Map.of("error", "Username is already registered.");
    }
}

/*
 * Create src/main/resources/schema.sql:
 *
 * CREATE TABLE IF NOT EXISTS aud_users (
 *   id BIGSERIAL PRIMARY KEY,
 *   username VARCHAR(40) NOT NULL UNIQUE,
 *   password_hash VARCHAR(100) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS aud_tenants (
 *   id BIGSERIAL PRIMARY KEY,
 *   name VARCHAR(120) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS aud_tenant_members (
 *   tenant_id BIGINT NOT NULL REFERENCES aud_tenants(id) ON DELETE CASCADE,
 *   username VARCHAR(40) NOT NULL REFERENCES aud_users(username) ON DELETE CASCADE,
 *   role VARCHAR(10) NOT NULL CHECK (role IN ('OWNER','MEMBER')),
 *   PRIMARY KEY(tenant_id,username)
 * );
 *
 * CREATE TABLE IF NOT EXISTS aud_documents (
 *   id BIGSERIAL PRIMARY KEY,
 *   tenant_id BIGINT NOT NULL REFERENCES aud_tenants(id) ON DELETE CASCADE,
 *   owner_username VARCHAR(40) NOT NULL REFERENCES aud_users(username),
 *   title VARCHAR(160) NOT NULL,
 *   content TEXT NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS aud_events (
 *   id BIGSERIAL PRIMARY KEY,
 *   tenant_id BIGINT NOT NULL REFERENCES aud_tenants(id) ON DELETE CASCADE,
 *   actor_username VARCHAR(40) NOT NULL,
 *   action VARCHAR(80) NOT NULL,
 *   resource_type VARCHAR(80) NOT NULL,
 *   resource_id VARCHAR(100) NOT NULL,
 *   occurred_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   details JSONB NOT NULL DEFAULT '{}'::jsonb
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_aud_events_tenant_time
 *   ON aud_events(tenant_id, occurred_at DESC, id DESC);
 *
 * Testing:
 *   1. Register a user and create a tenant; creator becomes OWNER.
 *   2. Create a document and update/delete it.
 *   3. Query the tenant audit endpoint as OWNER.
 *   4. Confirm events are ordered newest first and scoped to that tenant.
 *   5. Attempt the audit endpoint as a MEMBER; expect HTTP 403.
 *
 * For tamper resistance, the application DB role should have INSERT and SELECT
 * but not UPDATE or DELETE privileges on aud_events. A database owner or
 * privileged operator can still alter records, so export critical audit events
 * to independently controlled append-only storage for stronger assurance.
 */
