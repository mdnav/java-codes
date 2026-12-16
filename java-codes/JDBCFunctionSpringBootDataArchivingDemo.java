/*
 * Program 210: JDBC Function Spring Boot Multi-Tenant Data Archiving Demo
 *
 * Dependencies (Spring Boot 3.x / Java 17+):
 *   spring-boot-starter-web
 *   spring-boot-starter-jdbc
 *   spring-boot-starter-security
 *   spring-boot-starter-validation
 *   postgresql (runtime)
 *
 * application.properties:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   spring.sql.init.mode=always
 *
 * Environment: DB_URL, DB_USER, DB_PASSWORD
 *
 * HTTP Basic is used for this learning example. Use HTTPS and an OIDC/JWT
 * identity provider in production.
 *
 * Endpoints:
 *   POST /api/archive/register
 *     {"username":"alice","password":"StrongPass123"}
 *   POST /api/archive/tenants
 *     {"name":"Acme"}
 *   POST /api/archive/tenants/{tenantId}/members
 *     {"username":"bob","role":"MEMBER"}
 *   POST /api/archive/tenants/{tenantId}/documents
 *     {"title":"Old plan","content":"Document body"}
 *   GET  /api/archive/tenants/{tenantId}/documents
 *   POST /api/archive/tenants/{tenantId}/archive?olderThanDays=90
 *   GET  /api/archive/tenants/{tenantId}/archives
 *   POST /api/archive/tenants/{tenantId}/archives/{archiveId}/restore
 *   DELETE /api/archive/tenants/{tenantId}/archives/{archiveId}
 *
 * OWNER can create, archive, list archives, restore and purge archived data.
 * MEMBER can read active documents.
 *
 * This example archives documents older than the requested age, measured
 * using created_at. Archival is transactional: each row is copied to the
 * archive table and removed from the active table in one transaction.
 * Archived records preserve their original document ID and tenant ID.
 *
 * Production considerations:
 *   - Use a scheduled job with a configured retention policy rather than
 *     allowing arbitrary users to trigger bulk archival.
 *   - Add batch limits, pagination, metrics, retries and audit logging.
 *   - Define backup, legal hold, retention and permanent-purge policies.
 *   - Consider partitioning for very large datasets.
 *   - Do not treat archival as a backup.
 */

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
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
public class JDBCFunctionSpringBootDataArchivingDemo {
    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootDataArchivingDemo.class, args);
    }
}

@Configuration
class ArchiveSecurityConfiguration {
    @Bean
    PasswordEncoder archivePasswordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService archiveUserDetailsService(ArchiveRepository repository) {
        return username -> repository.findPasswordHash(username)
                .map(hash -> User.withUsername(username).password(hash)
                        .authorities("AUTHENTICATED_USER").build())
                .orElseThrow(() -> new UsernameNotFoundException("User not found."));
    }

    @Bean
    SecurityFilterChain archiveSecurityFilterChain(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/archive/register").permitAll()
                        .requestMatchers("/api/archive/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults())
                .build();
    }
}

record ArchiveRegisterRequest(
        @NotBlank @Size(min = 3, max = 40)
        @Pattern(regexp = "^[A-Za-z0-9_]+$") String username,
        @NotBlank @Size(min = 10, max = 72) String password) {}

record ArchiveTenantRequest(@NotBlank @Size(max = 120) String name) {}

record ArchiveMemberRequest(
        @NotBlank @Size(min = 3, max = 40) String username,
        @NotBlank @Pattern(regexp = "^(OWNER|MEMBER)$") String role) {}

record ArchiveDocumentRequest(
        @NotBlank @Size(max = 160) String title,
        @NotBlank @Size(max = 20000) String content) {}

record ArchiveDocument(long id, long tenantId, String ownerUsername,
                       String title, String content, Instant createdAt) {}

record ArchivedDocument(long archiveId, long originalDocumentId, long tenantId,
                        String ownerUsername, String title, String content,
                        Instant createdAt, Instant archivedAt, String archivedBy) {}

@Repository
class ArchiveRepository {
    private final JdbcTemplate jdbc;

    ArchiveRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void createUser(String username, String passwordHash) {
        jdbc.update("INSERT INTO ar_users(username,password_hash) VALUES (?,?)",
                username, passwordHash);
    }

    public Optional<String> findPasswordHash(String username) {
        return jdbc.query("SELECT password_hash FROM ar_users WHERE username=?",
                rs -> rs.next() ? Optional.of(rs.getString(1)) : Optional.empty(),
                username);
    }

    public boolean userExists(String username) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ar_users WHERE username=?",
                Integer.class, username);
        return count != null && count > 0;
    }

    public long createTenant(String name) {
        return jdbc.queryForObject(
                "INSERT INTO ar_tenants(name) VALUES (?) RETURNING id",
                Long.class, name);
    }

    public void addMember(long tenantId, String username, String role) {
        jdbc.update("INSERT INTO ar_tenant_members(tenant_id,username,role) "
                        + "VALUES (?,?,?) ON CONFLICT (tenant_id,username) "
                        + "DO UPDATE SET role=EXCLUDED.role",
                tenantId, username, role);
    }

    public Optional<String> findRole(long tenantId, String username) {
        return jdbc.query("SELECT role FROM ar_tenant_members "
                        + "WHERE tenant_id=? AND username=?",
                rs -> rs.next() ? Optional.of(rs.getString(1)) : Optional.empty(),
                tenantId, username);
    }

    public long createDocument(long tenantId, String owner,
                               String title, String content) {
        return jdbc.queryForObject(
                "INSERT INTO ar_documents(tenant_id,owner_username,title,content) "
                        + "VALUES (?,?,?,?) RETURNING id",
                Long.class, tenantId, owner, title, content);
    }

    public List<ArchiveDocument> listActive(long tenantId) {
        return jdbc.query("SELECT id,tenant_id,owner_username,title,content,created_at "
                        + "FROM ar_documents WHERE tenant_id=? ORDER BY id",
                (rs, row) -> mapActive(rs), tenantId);
    }

    /*
     * SELECT ... FOR UPDATE locks eligible rows while they are copied.
     * The surrounding service method supplies the transaction boundary.
     */
    public List<ArchiveDocument> findEligibleForArchive(long tenantId, int olderThanDays) {
        return jdbc.query("SELECT id,tenant_id,owner_username,title,content,created_at "
                        + "FROM ar_documents WHERE tenant_id=? "
                        + "AND created_at < CURRENT_TIMESTAMP - (? * INTERVAL '1 day') "
                        + "ORDER BY id FOR UPDATE",
                (rs, row) -> mapActive(rs), tenantId, olderThanDays);
    }

    public void insertArchive(ArchiveDocument document, String archivedBy) {
        jdbc.update("INSERT INTO ar_document_archive(original_document_id,tenant_id,"
                        + "owner_username,title,content,created_at,archived_by) "
                        + "VALUES (?,?,?,?,?,?,?)",
                document.id(), document.tenantId(), document.ownerUsername(),
                document.title(), document.content(),
                java.sql.Timestamp.from(document.createdAt()), archivedBy);
    }

    public int deleteActiveDocument(long tenantId, long documentId) {
        return jdbc.update("DELETE FROM ar_documents WHERE tenant_id=? AND id=?",
                tenantId, documentId);
    }

    public List<ArchivedDocument> listArchives(long tenantId) {
        return jdbc.query("SELECT archive_id,original_document_id,tenant_id,"
                        + "owner_username,title,content,created_at,archived_at,archived_by "
                        + "FROM ar_document_archive WHERE tenant_id=? "
                        + "ORDER BY archived_at DESC,archive_id DESC",
                (rs, row) -> mapArchived(rs), tenantId);
    }

    public Optional<ArchivedDocument> findArchive(long tenantId, long archiveId) {
        return jdbc.query("SELECT archive_id,original_document_id,tenant_id,"
                        + "owner_username,title,content,created_at,archived_at,archived_by "
                        + "FROM ar_document_archive WHERE tenant_id=? AND archive_id=? "
                        + "FOR UPDATE",
                rs -> rs.next() ? Optional.of(mapArchived(rs)) : Optional.empty(),
                tenantId, archiveId);
    }

    public void restoreToActive(ArchivedDocument archived) {
        jdbc.update("INSERT INTO ar_documents(id,tenant_id,owner_username,title,content,created_at) "
                        + "VALUES (?,?,?,?,?,?)",
                archived.originalDocumentId(), archived.tenantId(),
                archived.ownerUsername(), archived.title(), archived.content(),
                java.sql.Timestamp.from(archived.createdAt()));
    }

    public int deleteArchive(long tenantId, long archiveId) {
        return jdbc.update("DELETE FROM ar_document_archive "
                        + "WHERE tenant_id=? AND archive_id=?",
                tenantId, archiveId);
    }

    public int purgeArchive(long tenantId, long archiveId) {
        return jdbc.update("DELETE FROM ar_document_archive "
                        + "WHERE tenant_id=? AND archive_id=?",
                tenantId, archiveId);
    }

    private ArchiveDocument mapActive(java.sql.ResultSet rs)
            throws java.sql.SQLException {
        return new ArchiveDocument(rs.getLong("id"), rs.getLong("tenant_id"),
                rs.getString("owner_username"), rs.getString("title"),
                rs.getString("content"), rs.getTimestamp("created_at").toInstant());
    }

    private ArchivedDocument mapArchived(java.sql.ResultSet rs)
            throws java.sql.SQLException {
        return new ArchivedDocument(rs.getLong("archive_id"),
                rs.getLong("original_document_id"), rs.getLong("tenant_id"),
                rs.getString("owner_username"), rs.getString("title"),
                rs.getString("content"), rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("archived_at").toInstant(),
                rs.getString("archived_by"));
    }
}

@Service
class ArchiveService {
    private final ArchiveRepository repository;
    private final PasswordEncoder passwordEncoder;

    ArchiveService(ArchiveRepository repository, PasswordEncoder passwordEncoder) {
        this.repository = repository;
        this.passwordEncoder = passwordEncoder;
    }

    public void register(ArchiveRegisterRequest request) {
        repository.createUser(request.username(),
                passwordEncoder.encode(request.password()));
    }

    @Transactional
    public long createTenant(String actor, ArchiveTenantRequest request) {
        long tenantId = repository.createTenant(request.name());
        repository.addMember(tenantId, actor, "OWNER");
        return tenantId;
    }

    @Transactional
    public void addMember(long tenantId, String actor, ArchiveMemberRequest request) {
        requireOwner(tenantId, actor);
        if (!repository.userExists(request.username())) {
            throw new ArchiveUserNotFoundException();
        }
        repository.addMember(tenantId, request.username(), request.role());
    }

    public long createDocument(long tenantId, String actor,
                               ArchiveDocumentRequest request) {
        requireMember(tenantId, actor);
        return repository.createDocument(tenantId, actor,
                request.title(), request.content());
    }

    public List<ArchiveDocument> listActive(long tenantId, String actor) {
        requireMember(tenantId, actor);
        return repository.listActive(tenantId);
    }

    @Transactional
    public int archiveOlderDocuments(long tenantId, String actor, int olderThanDays) {
        requireOwner(tenantId, actor);
        List<ArchiveDocument> eligible =
                repository.findEligibleForArchive(tenantId, olderThanDays);

        for (ArchiveDocument document : eligible) {
            repository.insertArchive(document, actor);
            if (repository.deleteActiveDocument(tenantId, document.id()) != 1) {
                throw new IllegalStateException(
                        "Could not remove archived document " + document.id());
            }
        }
        return eligible.size();
    }

    public List<ArchivedDocument> listArchives(long tenantId, String actor) {
        requireOwner(tenantId, actor);
        return repository.listArchives(tenantId);
    }

    @Transactional
    public void restore(long tenantId, String actor, long archiveId) {
        requireOwner(tenantId, actor);
        ArchivedDocument archived = repository.findArchive(tenantId, archiveId)
                .orElseThrow(ArchiveResourceNotFoundException::new);
        repository.restoreToActive(archived);
        if (repository.deleteArchive(tenantId, archiveId) != 1) {
            throw new IllegalStateException("Could not remove restored archive entry.");
        }
    }

    @Transactional
    public void purge(long tenantId, String actor, long archiveId) {
        requireOwner(tenantId, actor);
        if (repository.purgeArchive(tenantId, archiveId) != 1) {
            throw new ArchiveResourceNotFoundException();
        }
    }

    private void requireOwner(long tenantId, String actor) {
        if (!"OWNER".equals(repository.findRole(tenantId, actor).orElse(null))) {
            throw new ArchiveForbiddenException();
        }
    }

    private void requireMember(long tenantId, String actor) {
        if (repository.findRole(tenantId, actor).isEmpty()) {
            throw new ArchiveForbiddenException();
        }
    }
}

class ArchiveForbiddenException extends RuntimeException {}
class ArchiveUserNotFoundException extends RuntimeException {}
class ArchiveResourceNotFoundException extends RuntimeException {}
class ArchiveDuplicateUserException extends RuntimeException {}

@RestController
@RequestMapping("/api/archive")
class ArchiveController {
    private final ArchiveService service;

    ArchiveController(ArchiveService service) {
        this.service = service;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, String> register(@Valid @RequestBody ArchiveRegisterRequest request) {
        try {
            service.register(request);
            return Map.of("message", "User registered.");
        } catch (DuplicateKeyException exception) {
            throw new ArchiveDuplicateUserException();
        }
    }

    @PostMapping("/tenants")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Long> createTenant(Authentication authentication,
            @Valid @RequestBody ArchiveTenantRequest request) {
        return Map.of("tenantId", service.createTenant(authentication.getName(), request));
    }

    @PostMapping("/tenants/{tenantId}/members")
    public Map<String, String> addMember(Authentication authentication,
            @PathVariable long tenantId,
            @Valid @RequestBody ArchiveMemberRequest request) {
        service.addMember(tenantId, authentication.getName(), request);
        return Map.of("message", "Member added.");
    }

    @PostMapping("/tenants/{tenantId}/documents")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Long> createDocument(Authentication authentication,
            @PathVariable long tenantId,
            @Valid @RequestBody ArchiveDocumentRequest request) {
        return Map.of("documentId", service.createDocument(
                tenantId, authentication.getName(), request));
    }

    @GetMapping("/tenants/{tenantId}/documents")
    public List<ArchiveDocument> listActive(Authentication authentication,
            @PathVariable long tenantId) {
        return service.listActive(tenantId, authentication.getName());
    }

    @PostMapping("/tenants/{tenantId}/archive")
    public Map<String, Object> archive(Authentication authentication,
            @PathVariable long tenantId,
            @RequestParam(defaultValue = "90") @Min(1) @Max(3650) int olderThanDays) {
        int count = service.archiveOlderDocuments(
                tenantId, authentication.getName(), olderThanDays);
        return Map.of("archivedCount", count, "olderThanDays", olderThanDays);
    }

    @GetMapping("/tenants/{tenantId}/archives")
    public List<ArchivedDocument> listArchives(Authentication authentication,
            @PathVariable long tenantId) {
        return service.listArchives(tenantId, authentication.getName());
    }

    @PostMapping("/tenants/{tenantId}/archives/{archiveId}/restore")
    public Map<String, String> restore(Authentication authentication,
            @PathVariable long tenantId, @PathVariable long archiveId) {
        service.restore(tenantId, authentication.getName(), archiveId);
        return Map.of("message", "Archived document restored.");
    }

    @DeleteMapping("/tenants/{tenantId}/archives/{archiveId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void purge(Authentication authentication,
            @PathVariable long tenantId, @PathVariable long archiveId) {
        service.purge(tenantId, authentication.getName(), archiveId);
    }
}

@RestControllerAdvice
class ArchiveExceptionHandler {
    @ExceptionHandler(ArchiveForbiddenException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public Map<String, String> forbidden() {
        return Map.of("error", "You are not authorized for this tenant or action.");
    }

    @ExceptionHandler(ArchiveUserNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> userNotFound() {
        return Map.of("error", "User not found.");
    }

    @ExceptionHandler(ArchiveResourceNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> resourceNotFound() {
        return Map.of("error", "Archive entry not found in this tenant.");
    }

    @ExceptionHandler(ArchiveDuplicateUserException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> duplicateUser() {
        return Map.of("error", "Username is already registered.");
    }
}

/*
 * Create src/main/resources/schema.sql:
 *
 * CREATE TABLE IF NOT EXISTS ar_users (
 *   id BIGSERIAL PRIMARY KEY,
 *   username VARCHAR(40) NOT NULL UNIQUE,
 *   password_hash VARCHAR(100) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS ar_tenants (
 *   id BIGSERIAL PRIMARY KEY,
 *   name VARCHAR(120) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS ar_tenant_members (
 *   tenant_id BIGINT NOT NULL REFERENCES ar_tenants(id) ON DELETE CASCADE,
 *   username VARCHAR(40) NOT NULL REFERENCES ar_users(username) ON DELETE CASCADE,
 *   role VARCHAR(10) NOT NULL CHECK (role IN ('OWNER','MEMBER')),
 *   PRIMARY KEY (tenant_id,username)
 * );
 *
 * CREATE TABLE IF NOT EXISTS ar_documents (
 *   id BIGSERIAL PRIMARY KEY,
 *   tenant_id BIGINT NOT NULL REFERENCES ar_tenants(id) ON DELETE CASCADE,
 *   owner_username VARCHAR(40) NOT NULL REFERENCES ar_users(username),
 *   title VARCHAR(160) NOT NULL,
 *   content TEXT NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS ar_document_archive (
 *   archive_id BIGSERIAL PRIMARY KEY,
 *   original_document_id BIGINT NOT NULL,
 *   tenant_id BIGINT NOT NULL REFERENCES ar_tenants(id) ON DELETE CASCADE,
 *   owner_username VARCHAR(40) NOT NULL,
 *   title VARCHAR(160) NOT NULL,
 *   content TEXT NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL,
 *   archived_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   archived_by VARCHAR(40) NOT NULL
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_ar_documents_tenant_created
 *   ON ar_documents(tenant_id,created_at,id);
 * CREATE INDEX IF NOT EXISTS idx_ar_archive_tenant_time
 *   ON ar_document_archive(tenant_id,archived_at DESC,archive_id DESC);
 *
 * Testing:
 *   1. Register a user, authenticate, and create a tenant.
 *   2. Create a document, then make its created_at old in a development DB:
 *        UPDATE ar_documents SET created_at = CURRENT_TIMESTAMP - INTERVAL '120 days'
 *        WHERE id = <document_id>;
 *   3. POST /tenants/{tenantId}/archive?olderThanDays=90.
 *   4. Verify it disappears from active documents and appears in archives.
 *   5. Restore it and verify it returns to the active table with the same ID.
 *   6. Archive again and permanently purge the archive entry.
 *   7. Verify a non-member receives 403 and cannot inspect another tenant.
 *
 * Note: archive_id is distinct from original_document_id. This allows multiple
 * archival cycles for the same original ID after a restore.
 */
