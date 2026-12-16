/*
 * Program 209: JDBC Function Spring Boot Multi-Tenant Soft Delete and Recovery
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
 * HTTP Basic is used for this learning example. Use HTTPS and an OIDC/JWT
 * identity provider in production.
 *
 * Endpoints:
 *   POST /api/soft-delete/register
 *     {"username":"alice","password":"StrongPass123"}
 *   POST /api/soft-delete/tenants
 *     {"name":"Acme"}
 *   POST /api/soft-delete/tenants/{tenantId}/members
 *     {"username":"bob","role":"MEMBER"}
 *   POST /api/soft-delete/tenants/{tenantId}/documents
 *     {"title":"Project Plan","content":"Initial draft"}
 *   GET /api/soft-delete/tenants/{tenantId}/documents
 *   GET /api/soft-delete/tenants/{tenantId}/documents/{documentId}
 *   DELETE /api/soft-delete/tenants/{tenantId}/documents/{documentId}
 *   GET /api/soft-delete/tenants/{tenantId}/trash
 *   POST /api/soft-delete/tenants/{tenantId}/documents/{documentId}/restore
 *   DELETE /api/soft-delete/tenants/{tenantId}/documents/{documentId}/purge
 *
 * OWNER can create, read, soft-delete, restore and permanently purge documents.
 * MEMBER can read active documents in a tenant.
 *
 * Soft delete means setting deleted_at and deleted_by, not removing the row.
 * Normal reads always include deleted_at IS NULL. Trash and recovery queries
 * are tenant-scoped and restricted to OWNER.
 *
 * Production considerations:
 *   - Add retention policies and controlled purge jobs.
 *   - Audit deletion, restoration and purge operations.
 *   - Consider optimistic locking to prevent concurrent restore/delete races.
 *   - Back up data; soft deletion is not a substitute for backups.
 *   - Do not expose permanent purge casually; it is irreversible.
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
public class JDBCFunctionSpringBootSoftDeleteDemo {
    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootSoftDeleteDemo.class, args);
    }
}

@Configuration
class SoftDeleteSecurityConfiguration {
    @Bean
    PasswordEncoder softDeletePasswordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService softDeleteUserDetailsService(SoftDeleteRepository repository) {
        return username -> repository.findPasswordHash(username)
                .map(hash -> User.withUsername(username).password(hash)
                        .authorities("AUTHENTICATED_USER").build())
                .orElseThrow(() -> new UsernameNotFoundException("User not found."));
    }

    @Bean
    SecurityFilterChain softDeleteSecurityFilterChain(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/soft-delete/register").permitAll()
                        .requestMatchers("/api/soft-delete/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults())
                .build();
    }
}

record SoftDeleteRegisterRequest(
        @NotBlank @Size(min = 3, max = 40)
        @Pattern(regexp = "^[A-Za-z0-9_]+$") String username,
        @NotBlank @Size(min = 10, max = 72) String password) {}

record SoftDeleteTenantRequest(@NotBlank @Size(max = 120) String name) {}

record SoftDeleteMemberRequest(
        @NotBlank @Size(min = 3, max = 40) String username,
        @NotBlank @Pattern(regexp = "^(OWNER|MEMBER)$") String role) {}

record SoftDeleteDocumentRequest(
        @NotBlank @Size(max = 160) String title,
        @NotBlank @Size(max = 20000) String content) {}

record SoftDeleteDocument(long id, long tenantId, String ownerUsername,
                          String title, String content,
                          Instant createdAt, Instant deletedAt,
                          String deletedBy) {}

@Repository
class SoftDeleteRepository {
    private final JdbcTemplate jdbc;

    SoftDeleteRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void createUser(String username, String passwordHash) {
        jdbc.update("INSERT INTO sd_users(username,password_hash) VALUES (?,?)",
                username, passwordHash);
    }

    public Optional<String> findPasswordHash(String username) {
        return jdbc.query("SELECT password_hash FROM sd_users WHERE username=?",
                rs -> rs.next() ? Optional.of(rs.getString(1)) : Optional.empty(),
                username);
    }

    public boolean userExists(String username) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sd_users WHERE username=?",
                Integer.class, username);
        return count != null && count > 0;
    }

    public long createTenant(String name) {
        return jdbc.queryForObject(
                "INSERT INTO sd_tenants(name) VALUES (?) RETURNING id",
                Long.class, name);
    }

    public void addMember(long tenantId, String username, String role) {
        jdbc.update("INSERT INTO sd_tenant_members(tenant_id,username,role) "
                        + "VALUES (?,?,?) ON CONFLICT (tenant_id,username) "
                        + "DO UPDATE SET role=EXCLUDED.role",
                tenantId, username, role);
    }

    public Optional<String> findRole(long tenantId, String username) {
        return jdbc.query("SELECT role FROM sd_tenant_members "
                        + "WHERE tenant_id=? AND username=?",
                rs -> rs.next() ? Optional.of(rs.getString(1)) : Optional.empty(),
                tenantId, username);
    }

    public long createDocument(long tenantId, String owner,
                               String title, String content) {
        return jdbc.queryForObject(
                "INSERT INTO sd_documents(tenant_id,owner_username,title,content) "
                        + "VALUES (?,?,?,?) RETURNING id",
                Long.class, tenantId, owner, title, content);
    }

    public List<SoftDeleteDocument> listActive(long tenantId) {
        return jdbc.query("SELECT * FROM sd_documents "
                        + "WHERE tenant_id=? AND deleted_at IS NULL ORDER BY id",
                (rs, row) -> mapDocument(rs), tenantId);
    }

    public Optional<SoftDeleteDocument> findActive(long tenantId, long id) {
        return jdbc.query("SELECT * FROM sd_documents "
                        + "WHERE tenant_id=? AND id=? AND deleted_at IS NULL",
                rs -> rs.next() ? Optional.of(mapDocument(rs)) : Optional.empty(),
                tenantId, id);
    }

    public List<SoftDeleteDocument> listTrash(long tenantId) {
        return jdbc.query("SELECT * FROM sd_documents "
                        + "WHERE tenant_id=? AND deleted_at IS NOT NULL "
                        + "ORDER BY deleted_at DESC,id DESC",
                (rs, row) -> mapDocument(rs), tenantId);
    }

    public int softDelete(long tenantId, long id, String actor) {
        return jdbc.update("UPDATE sd_documents SET deleted_at=CURRENT_TIMESTAMP,"
                        + "deleted_by=? WHERE tenant_id=? AND id=? "
                        + "AND deleted_at IS NULL",
                actor, tenantId, id);
    }

    public int restore(long tenantId, long id) {
        return jdbc.update("UPDATE sd_documents SET deleted_at=NULL,deleted_by=NULL "
                        + "WHERE tenant_id=? AND id=? AND deleted_at IS NOT NULL",
                tenantId, id);
    }

    public int permanentlyDelete(long tenantId, long id) {
        return jdbc.update("DELETE FROM sd_documents "
                        + "WHERE tenant_id=? AND id=? AND deleted_at IS NOT NULL",
                tenantId, id);
    }

    private SoftDeleteDocument mapDocument(java.sql.ResultSet rs)
            throws java.sql.SQLException {
        java.sql.Timestamp created = rs.getTimestamp("created_at");
        java.sql.Timestamp deleted = rs.getTimestamp("deleted_at");
        return new SoftDeleteDocument(
                rs.getLong("id"), rs.getLong("tenant_id"),
                rs.getString("owner_username"), rs.getString("title"),
                rs.getString("content"),
                created == null ? null : created.toInstant(),
                deleted == null ? null : deleted.toInstant(),
                rs.getString("deleted_by"));
    }
}

@Service
class SoftDeleteService {
    private final SoftDeleteRepository repository;
    private final PasswordEncoder passwordEncoder;

    SoftDeleteService(SoftDeleteRepository repository,
                      PasswordEncoder passwordEncoder) {
        this.repository = repository;
        this.passwordEncoder = passwordEncoder;
    }

    public void register(SoftDeleteRegisterRequest request) {
        repository.createUser(request.username(),
                passwordEncoder.encode(request.password()));
    }

    @Transactional
    public long createTenant(String actor, SoftDeleteTenantRequest request) {
        long tenantId = repository.createTenant(request.name());
        repository.addMember(tenantId, actor, "OWNER");
        return tenantId;
    }

    @Transactional
    public void addMember(long tenantId, String actor, SoftDeleteMemberRequest request) {
        requireOwner(tenantId, actor);
        if (!repository.userExists(request.username())) {
            throw new SoftDeleteUserNotFoundException();
        }
        repository.addMember(tenantId, request.username(), request.role());
    }

    public long createDocument(long tenantId, String actor,
                               SoftDeleteDocumentRequest request) {
        requireMember(tenantId, actor);
        return repository.createDocument(tenantId, actor,
                request.title(), request.content());
    }

    public List<SoftDeleteDocument> listActive(long tenantId, String actor) {
        requireMember(tenantId, actor);
        return repository.listActive(tenantId);
    }

    public SoftDeleteDocument readActive(long tenantId, String actor, long id) {
        requireMember(tenantId, actor);
        return repository.findActive(tenantId, id)
                .orElseThrow(SoftDeleteResourceNotFoundException::new);
    }

    @Transactional
    public void softDelete(long tenantId, String actor, long id) {
        requireOwner(tenantId, actor);
        if (repository.softDelete(tenantId, id, actor) == 0) {
            throw new SoftDeleteResourceNotFoundException();
        }
    }

    public List<SoftDeleteDocument> listTrash(long tenantId, String actor) {
        requireOwner(tenantId, actor);
        return repository.listTrash(tenantId);
    }

    @Transactional
    public void restore(long tenantId, String actor, long id) {
        requireOwner(tenantId, actor);
        if (repository.restore(tenantId, id) == 0) {
            throw new SoftDeleteResourceNotFoundException();
        }
    }

    @Transactional
    public void permanentlyDelete(long tenantId, String actor, long id) {
        requireOwner(tenantId, actor);
        if (repository.permanentlyDelete(tenantId, id) == 0) {
            throw new SoftDeleteResourceNotFoundException();
        }
    }

    private void requireOwner(long tenantId, String actor) {
        if (!"OWNER".equals(repository.findRole(tenantId, actor).orElse(null))) {
            throw new SoftDeleteForbiddenException();
        }
    }

    private void requireMember(long tenantId, String actor) {
        if (repository.findRole(tenantId, actor).isEmpty()) {
            throw new SoftDeleteForbiddenException();
        }
    }
}

class SoftDeleteForbiddenException extends RuntimeException {}
class SoftDeleteUserNotFoundException extends RuntimeException {}
class SoftDeleteResourceNotFoundException extends RuntimeException {}
class SoftDeleteDuplicateUserException extends RuntimeException {}

@RestController
@RequestMapping("/api/soft-delete")
class SoftDeleteController {
    private final SoftDeleteService service;

    SoftDeleteController(SoftDeleteService service) {
        this.service = service;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, String> register(
            @Valid @RequestBody SoftDeleteRegisterRequest request) {
        try {
            service.register(request);
            return Map.of("message", "User registered.");
        } catch (DuplicateKeyException exception) {
            throw new SoftDeleteDuplicateUserException();
        }
    }

    @PostMapping("/tenants")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Long> createTenant(Authentication authentication,
            @Valid @RequestBody SoftDeleteTenantRequest request) {
        return Map.of("tenantId", service.createTenant(
                authentication.getName(), request));
    }

    @PostMapping("/tenants/{tenantId}/members")
    public Map<String, String> addMember(Authentication authentication,
            @PathVariable long tenantId,
            @Valid @RequestBody SoftDeleteMemberRequest request) {
        service.addMember(tenantId, authentication.getName(), request);
        return Map.of("message", "Member added.");
    }

    @PostMapping("/tenants/{tenantId}/documents")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Long> createDocument(Authentication authentication,
            @PathVariable long tenantId,
            @Valid @RequestBody SoftDeleteDocumentRequest request) {
        return Map.of("documentId", service.createDocument(
                tenantId, authentication.getName(), request));
    }

    @GetMapping("/tenants/{tenantId}/documents")
    public List<SoftDeleteDocument> listActive(Authentication authentication,
            @PathVariable long tenantId) {
        return service.listActive(tenantId, authentication.getName());
    }

    @GetMapping("/tenants/{tenantId}/documents/{id}")
    public SoftDeleteDocument readActive(Authentication authentication,
            @PathVariable long tenantId, @PathVariable long id) {
        return service.readActive(tenantId, authentication.getName(), id);
    }

    @DeleteMapping("/tenants/{tenantId}/documents/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void softDelete(Authentication authentication,
            @PathVariable long tenantId, @PathVariable long id) {
        service.softDelete(tenantId, authentication.getName(), id);
    }

    @GetMapping("/tenants/{tenantId}/trash")
    public List<SoftDeleteDocument> listTrash(Authentication authentication,
            @PathVariable long tenantId) {
        return service.listTrash(tenantId, authentication.getName());
    }

    @PostMapping("/tenants/{tenantId}/documents/{id}/restore")
    public Map<String, String> restore(Authentication authentication,
            @PathVariable long tenantId, @PathVariable long id) {
        service.restore(tenantId, authentication.getName(), id);
        return Map.of("message", "Document restored.");
    }

    @DeleteMapping("/tenants/{tenantId}/documents/{id}/purge")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void permanentlyDelete(Authentication authentication,
            @PathVariable long tenantId, @PathVariable long id) {
        service.permanentlyDelete(tenantId, authentication.getName(), id);
    }
}

@RestControllerAdvice
class SoftDeleteExceptionHandler {
    @ExceptionHandler(SoftDeleteForbiddenException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public Map<String, String> forbidden() {
        return Map.of("error", "You are not authorized for this tenant or action.");
    }

    @ExceptionHandler(SoftDeleteUserNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> userNotFound() {
        return Map.of("error", "User not found.");
    }

    @ExceptionHandler(SoftDeleteResourceNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> resourceNotFound() {
        return Map.of("error", "Active or deleted document not found in this tenant.");
    }

    @ExceptionHandler(SoftDeleteDuplicateUserException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> duplicateUser() {
        return Map.of("error", "Username is already registered.");
    }
}

/*
 * Create src/main/resources/schema.sql:
 *
 * CREATE TABLE IF NOT EXISTS sd_users (
 *   id BIGSERIAL PRIMARY KEY,
 *   username VARCHAR(40) NOT NULL UNIQUE,
 *   password_hash VARCHAR(100) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS sd_tenants (
 *   id BIGSERIAL PRIMARY KEY,
 *   name VARCHAR(120) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS sd_tenant_members (
 *   tenant_id BIGINT NOT NULL REFERENCES sd_tenants(id) ON DELETE CASCADE,
 *   username VARCHAR(40) NOT NULL REFERENCES sd_users(username) ON DELETE CASCADE,
 *   role VARCHAR(10) NOT NULL CHECK (role IN ('OWNER','MEMBER')),
 *   PRIMARY KEY (tenant_id,username)
 * );
 *
 * CREATE TABLE IF NOT EXISTS sd_documents (
 *   id BIGSERIAL PRIMARY KEY,
 *   tenant_id BIGINT NOT NULL REFERENCES sd_tenants(id) ON DELETE CASCADE,
 *   owner_username VARCHAR(40) NOT NULL REFERENCES sd_users(username),
 *   title VARCHAR(160) NOT NULL,
 *   content TEXT NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   deleted_at TIMESTAMPTZ NULL,
 *   deleted_by VARCHAR(40) NULL REFERENCES sd_users(username),
 *   CHECK ((deleted_at IS NULL) = (deleted_by IS NULL))
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_sd_documents_active
 *   ON sd_documents(tenant_id,id) WHERE deleted_at IS NULL;
 *
 * CREATE INDEX IF NOT EXISTS idx_sd_documents_trash
 *   ON sd_documents(tenant_id,deleted_at DESC) WHERE deleted_at IS NOT NULL;
 *
 * Testing:
 *   1. Register a user and create a tenant; creator becomes OWNER.
 *   2. Create a document and confirm it appears in the normal list.
 *   3. DELETE the document; normal list and direct read no longer return it.
 *   4. GET /trash as OWNER; confirm it appears with deleted_at and deleted_by.
 *   5. POST /restore; confirm it appears in the normal list again.
 *   6. Soft-delete again, then call /purge; confirm it is permanently removed.
 *   7. Try operations with a tenant where the caller is not a member; expect 403.
 *
 * Tenant ID is included in every document query and mutation. Do not fetch by
 * document ID alone and perform tenant validation only after the query.
 */
