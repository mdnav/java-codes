/*
 * Program 207: JDBC Function Spring Boot Multi-Tenant Authorization Demo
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
 * This learning demo uses HTTP Basic authentication. A tenant is selected
 * using the X-Tenant-Id request header, but the service verifies that the
 * authenticated user is an active member of that tenant before any data
 * operation. Never trust a tenant ID supplied by a client on its own.
 *
 * Endpoints:
 *   POST /api/tenant/register
 *     {"username":"alice","password":"StrongPass123"}
 *   POST /api/tenant/organizations
 *     {"name":"Acme"}
 *   POST /api/tenant/organizations/{tenantId}/members
 *     {"username":"bob","role":"MEMBER"}
 *   POST /api/tenant/documents       (X-Tenant-Id: 1)
 *     {"title":"Notes","content":"Tenant-specific content"}
 *   GET /api/tenant/documents        (X-Tenant-Id: 1)
 *   GET /api/tenant/documents/{id}   (X-Tenant-Id: 1)
 *   PUT /api/tenant/documents/{id}   (X-Tenant-Id: 1)
 *   DELETE /api/tenant/documents/{id} (X-Tenant-Id: 1)
 *
 * Authorization:
 *   OWNER: create/read/update/delete documents and manage membership.
 *   MEMBER: read documents belonging to the selected tenant.
 *
 * Bootstrap note:
 *   The first organization creator is inserted as OWNER transactionally.
 *   The add-member endpoint requires OWNER membership in that tenant.
 *
 * Production considerations:
 *   - Use OIDC/JWT and HTTPS; replace HTTP Basic for real deployments.
 *   - Consider PostgreSQL Row-Level Security as defense in depth.
 *   - Apply tenant filters to every query, including joins and background jobs.
 *   - Audit membership and role changes.
 *   - Prevent tenant ID enumeration where appropriate.
 *   - Add CSRF protection if browser cookies are used.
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

import java.util.List;
import java.util.Map;
import java.util.Optional;

@SpringBootApplication
public class JDBCFunctionSpringBootMultiTenantDemo {
    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootMultiTenantDemo.class, args);
    }
}

@Configuration
class MultiTenantSecurityConfiguration {
    @Bean
    PasswordEncoder tenantPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService tenantUserDetailsService(MultiTenantRepository repository) {
        return username -> repository.findPasswordHash(username)
                .map(hash -> User.withUsername(username)
                        .password(hash)
                        .authorities("AUTHENTICATED_USER")
                        .build())
                .orElseThrow(() -> new UsernameNotFoundException("User not found."));
    }

    @Bean
    SecurityFilterChain tenantSecurityFilterChain(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/tenant/register").permitAll()
                        .requestMatchers("/api/tenant/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults())
                .build();
    }
}

record TenantRegistrationRequest(
        @NotBlank @Size(min = 3, max = 40)
        @Pattern(regexp = "^[A-Za-z0-9_]+$") String username,
        @NotBlank @Size(min = 10, max = 72) String password) {}

record CreateTenantRequest(@NotBlank @Size(max = 120) String name) {}

record AddTenantMemberRequest(
        @NotBlank @Size(min = 3, max = 40)
        @Pattern(regexp = "^[A-Za-z0-9_]+$") String username,
        @NotBlank @Pattern(regexp = "^(OWNER|MEMBER)$") String role) {}

record TenantDocumentRequest(
        @NotBlank @Size(max = 160) String title,
        @NotBlank @Size(max = 20000) String content) {}

record TenantDocument(long id, long tenantId, String ownerUsername,
                      String title, String content) {}

record TenantMember(String username, String role) {}

@Repository
class MultiTenantRepository {
    private final JdbcTemplate jdbc;

    MultiTenantRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void createUser(String username, String passwordHash) {
        jdbc.update("INSERT INTO mt_users(username,password_hash) VALUES (?,?)",
                username, passwordHash);
    }

    public Optional<String> findPasswordHash(String username) {
        return jdbc.query("SELECT password_hash FROM mt_users WHERE username=?",
                rs -> rs.next() ? Optional.of(rs.getString(1)) : Optional.empty(),
                username);
    }

    public boolean userExists(String username) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM mt_users WHERE username=?",
                Integer.class, username);
        return count != null && count > 0;
    }

    public long createTenant(String name) {
        return jdbc.queryForObject(
                "INSERT INTO mt_tenants(name) VALUES (?) RETURNING id",
                Long.class, name);
    }

    public void addMember(long tenantId, String username, String role) {
        jdbc.update("INSERT INTO mt_tenant_members(tenant_id,username,role) "
                        + "VALUES (?,?,?) ON CONFLICT (tenant_id,username) "
                        + "DO UPDATE SET role=EXCLUDED.role",
                tenantId, username, role);
    }

    public Optional<String> findMemberRole(long tenantId, String username) {
        return jdbc.query(
                "SELECT role FROM mt_tenant_members "
                        + "WHERE tenant_id=? AND username=?",
                rs -> rs.next() ? Optional.of(rs.getString("role")) : Optional.empty(),
                tenantId, username);
    }

    public List<TenantMember> listMembers(long tenantId) {
        return jdbc.query("SELECT username,role FROM mt_tenant_members "
                        + "WHERE tenant_id=? ORDER BY username",
                (rs, row) -> new TenantMember(
                        rs.getString("username"), rs.getString("role")), tenantId);
    }

    public long createDocument(long tenantId, String owner,
                               String title, String content) {
        return jdbc.queryForObject(
                "INSERT INTO mt_documents(tenant_id,owner_username,title,content) "
                        + "VALUES (?,?,?,?) RETURNING id",
                Long.class, tenantId, owner, title, content);
    }

    public List<TenantDocument> listDocuments(long tenantId) {
        return jdbc.query("SELECT id,tenant_id,owner_username,title,content "
                        + "FROM mt_documents WHERE tenant_id=? ORDER BY id",
                (rs, row) -> mapDocument(rs), tenantId);
    }

    public Optional<TenantDocument> findDocument(long tenantId, long documentId) {
        return jdbc.query("SELECT id,tenant_id,owner_username,title,content "
                        + "FROM mt_documents WHERE tenant_id=? AND id=?",
                rs -> rs.next() ? Optional.of(mapDocument(rs)) : Optional.empty(),
                tenantId, documentId);
    }

    public void updateDocument(long tenantId, long documentId,
                               String title, String content) {
        jdbc.update("UPDATE mt_documents SET title=?,content=?,"
                        + "updated_at=CURRENT_TIMESTAMP "
                        + "WHERE tenant_id=? AND id=?",
                title, content, tenantId, documentId);
    }

    public void deleteDocument(long tenantId, long documentId) {
        jdbc.update("DELETE FROM mt_documents WHERE tenant_id=? AND id=?",
                tenantId, documentId);
    }

    private TenantDocument mapDocument(java.sql.ResultSet rs)
            throws java.sql.SQLException {
        return new TenantDocument(rs.getLong("id"), rs.getLong("tenant_id"),
                rs.getString("owner_username"), rs.getString("title"),
                rs.getString("content"));
    }
}

@Service
class MultiTenantService {
    private final MultiTenantRepository repository;
    private final PasswordEncoder passwordEncoder;

    MultiTenantService(MultiTenantRepository repository,
                       PasswordEncoder passwordEncoder) {
        this.repository = repository;
        this.passwordEncoder = passwordEncoder;
    }

    public void register(TenantRegistrationRequest request) {
        repository.createUser(request.username(),
                passwordEncoder.encode(request.password()));
    }

    @Transactional
    public long createTenant(String username, CreateTenantRequest request) {
        long tenantId = repository.createTenant(request.name());
        repository.addMember(tenantId, username, "OWNER");
        return tenantId;
    }

    @Transactional
    public void addMember(long tenantId, String actingUsername,
                          AddTenantMemberRequest request) {
        requireOwner(tenantId, actingUsername);
        if (!repository.userExists(request.username())) {
            throw new TenantUserNotFoundException();
        }
        repository.addMember(tenantId, request.username(), request.role());
    }

    public List<TenantMember> members(long tenantId, String username) {
        requireMember(tenantId, username);
        return repository.listMembers(tenantId);
    }

    public long createDocument(long tenantId, String username,
                               TenantDocumentRequest request) {
        requireOwnerOrMember(tenantId, username);
        return repository.createDocument(tenantId, username,
                request.title(), request.content());
    }

    public List<TenantDocument> listDocuments(long tenantId, String username) {
        requireOwnerOrMember(tenantId, username);
        return repository.listDocuments(tenantId);
    }

    public TenantDocument readDocument(long tenantId, String username, long id) {
        requireOwnerOrMember(tenantId, username);
        return repository.findDocument(tenantId, id)
                .orElseThrow(TenantResourceNotFoundException::new);
    }

    public void updateDocument(long tenantId, String username, long id,
                               TenantDocumentRequest request) {
        requireOwner(tenantId, username);
        requireDocumentInTenant(tenantId, id);
        repository.updateDocument(tenantId, id, request.title(), request.content());
    }

    public void deleteDocument(long tenantId, String username, long id) {
        requireOwner(tenantId, username);
        requireDocumentInTenant(tenantId, id);
        repository.deleteDocument(tenantId, id);
    }

    private void requireOwner(long tenantId, String username) {
        if (!"OWNER".equals(repository.findMemberRole(tenantId, username)
                .orElse(null))) {
            throw new TenantForbiddenException();
        }
    }

    private void requireOwnerOrMember(long tenantId, String username) {
        if (repository.findMemberRole(tenantId, username).isEmpty()) {
            throw new TenantForbiddenException();
        }
    }

    private void requireMember(long tenantId, String username) {
        requireOwnerOrMember(tenantId, username);
    }

    private void requireDocumentInTenant(long tenantId, long id) {
        if (repository.findDocument(tenantId, id).isEmpty()) {
            throw new TenantResourceNotFoundException();
        }
    }
}

class TenantForbiddenException extends RuntimeException {}
class TenantUserNotFoundException extends RuntimeException {}
class TenantResourceNotFoundException extends RuntimeException {}
class TenantDuplicateUserException extends RuntimeException {}

@RestController
@RequestMapping("/api/tenant")
class MultiTenantController {
    private final MultiTenantService service;

    MultiTenantController(MultiTenantService service) {
        this.service = service;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, String> register(
            @Valid @RequestBody TenantRegistrationRequest request) {
        try {
            service.register(request);
            return Map.of("message", "User registered.");
        } catch (DuplicateKeyException exception) {
            throw new TenantDuplicateUserException();
        }
    }

    @PostMapping("/organizations")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Long> createTenant(Authentication authentication,
            @Valid @RequestBody CreateTenantRequest request) {
        return Map.of("tenantId",
                service.createTenant(authentication.getName(), request));
    }

    @PostMapping("/organizations/{tenantId}/members")
    public Map<String, String> addMember(Authentication authentication,
            @PathVariable long tenantId,
            @Valid @RequestBody AddTenantMemberRequest request) {
        service.addMember(tenantId, authentication.getName(), request);
        return Map.of("message", "Tenant membership updated.");
    }

    @GetMapping("/organizations/{tenantId}/members")
    public List<TenantMember> members(Authentication authentication,
                                      @PathVariable long tenantId) {
        return service.members(tenantId, authentication.getName());
    }

    @PostMapping("/documents")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Long> createDocument(Authentication authentication,
            @RequestHeader("X-Tenant-Id") long tenantId,
            @Valid @RequestBody TenantDocumentRequest request) {
        return Map.of("documentId", service.createDocument(
                tenantId, authentication.getName(), request));
    }

    @GetMapping("/documents")
    public List<TenantDocument> listDocuments(Authentication authentication,
            @RequestHeader("X-Tenant-Id") long tenantId) {
        return service.listDocuments(tenantId, authentication.getName());
    }

    @GetMapping("/documents/{id}")
    public TenantDocument readDocument(Authentication authentication,
            @RequestHeader("X-Tenant-Id") long tenantId,
            @PathVariable long id) {
        return service.readDocument(tenantId, authentication.getName(), id);
    }

    @PutMapping("/documents/{id}")
    public Map<String, String> updateDocument(Authentication authentication,
            @RequestHeader("X-Tenant-Id") long tenantId,
            @PathVariable long id,
            @Valid @RequestBody TenantDocumentRequest request) {
        service.updateDocument(tenantId, authentication.getName(), id, request);
        return Map.of("message", "Document updated.");
    }

    @DeleteMapping("/documents/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteDocument(Authentication authentication,
            @RequestHeader("X-Tenant-Id") long tenantId,
            @PathVariable long id) {
        service.deleteDocument(tenantId, authentication.getName(), id);
    }
}

@RestControllerAdvice
class MultiTenantExceptionHandler {
    @ExceptionHandler(TenantForbiddenException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public Map<String, String> forbidden() {
        return Map.of("error", "You are not authorized for this tenant or action.");
    }

    @ExceptionHandler(TenantUserNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> userNotFound() {
        return Map.of("error", "User not found.");
    }

    @ExceptionHandler(TenantResourceNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> resourceNotFound() {
        return Map.of("error", "Resource not found in this tenant.");
    }

    @ExceptionHandler(TenantDuplicateUserException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> duplicateUser() {
        return Map.of("error", "Username is already registered.");
    }
}

/*
 * Create src/main/resources/schema.sql:
 *
 * CREATE TABLE IF NOT EXISTS mt_users (
 *   id BIGSERIAL PRIMARY KEY,
 *   username VARCHAR(40) NOT NULL UNIQUE,
 *   password_hash VARCHAR(100) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS mt_tenants (
 *   id BIGSERIAL PRIMARY KEY,
 *   name VARCHAR(120) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS mt_tenant_members (
 *   tenant_id BIGINT NOT NULL REFERENCES mt_tenants(id) ON DELETE CASCADE,
 *   username VARCHAR(40) NOT NULL REFERENCES mt_users(username) ON DELETE CASCADE,
 *   role VARCHAR(10) NOT NULL CHECK (role IN ('OWNER','MEMBER')),
 *   PRIMARY KEY (tenant_id, username)
 * );
 *
 * CREATE TABLE IF NOT EXISTS mt_documents (
 *   id BIGSERIAL PRIMARY KEY,
 *   tenant_id BIGINT NOT NULL REFERENCES mt_tenants(id) ON DELETE CASCADE,
 *   owner_username VARCHAR(40) NOT NULL REFERENCES mt_users(username),
 *   title VARCHAR(160) NOT NULL,
 *   content TEXT NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_mt_documents_tenant
 *   ON mt_documents(tenant_id, id);
 *
 * Test isolation:
 *   1. Register alice and bob.
 *   2. Sign in as alice and create tenant A; alice becomes OWNER.
 *   3. Add bob as MEMBER of tenant A.
 *   4. Create a second tenant as bob or another account.
 *   5. Send requests with a tenant ID where the user is not a member.
 *      The API must return 403 and must not return that tenant's documents.
 *
 * Every document lookup/update/delete includes tenant_id in its SQL predicate.
 * This is essential: checking membership alone is insufficient if the data
 * query itself can return a row from another tenant.
 */
