/*
 * Program 228: Spring Boot PostgreSQL Backup Recovery Drill Evidence Manager
 *
 * Java 17+, Spring Boot 3.x dependencies:
 *   spring-boot-starter-web
 *   spring-boot-starter-jdbc
 *   spring-boot-starter-security
 *   spring-boot-starter-validation
 *   PostgreSQL JDBC driver (runtime)
 *
 * Configuration:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *
 * This service stores evidence METADATA and references. It does not upload,
 * download, inspect, or preserve evidence files. Store evidence in a secured,
 * access-controlled evidence repository and provide a stable reference and
 * optional SHA-256 digest. Do not submit credentials or sensitive customer
 * information in descriptions.
 *
 * Features:
 *   - register evidence references against a recovery drill;
 *   - record checklist items and operator results;
 *   - submit a drill evidence package for review;
 *   - approve or reject a submitted package with reviewer comments;
 *   - expose an audit trail for evidence and review changes;
 *   - summarize checklist completion and review state.
 *
 * APIs (HTTP Basic authentication):
 *   POST /api/recovery-drill-evidence
 *   GET  /api/recovery-drill-evidence/drills/{drillId}
 *   POST /api/recovery-drill-evidence/checklist
 *   PUT  /api/recovery-drill-evidence/checklist/{itemId}
 *   POST /api/recovery-drill-evidence/drills/{drillId}/submit
 *   POST /api/recovery-drill-evidence/drills/{drillId}/review
 *   GET  /api/recovery-drill-evidence/drills/{drillId}/audit
 *   GET  /api/recovery-drill-evidence/drills/{drillId}/summary
 *
 * Existing tables:
 *   sb_users(username,password_hash)
 *   sb_backup_recovery_drills(id,...)
 *
 * Apply the SQL schema in the comments before starting the application.
 */

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

@SpringBootApplication
public class JDBCFunctionSpringBootBackupRecoveryDrillEvidenceManagerDemo {
    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootBackupRecoveryDrillEvidenceManagerDemo.class, args);
    }
}

@Configuration
class RecoveryEvidenceSecurityConfiguration {
    @Bean
    UserDetailsService recoveryEvidenceUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("RECOVERY_EVIDENCE_USER").build();
        };
    }

    @Bean
    SecurityFilterChain recoveryEvidenceSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/recovery-drill-evidence/**").authenticated())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record RegisterEvidenceRequest(
        @NotNull Long drillId,
        @NotBlank @Size(max = 120) String evidenceType,
        @NotBlank @Size(max = 500) String evidenceReference,
        @Pattern(regexp = "^[a-fA-F0-9]{64}$|^$",
                message = "SHA-256 must contain exactly 64 hexadecimal characters.")
        String sha256,
        @NotBlank @Size(max = 1000) String description) {}

record EvidenceRecord(long id, long drillId, String evidenceType,
                      String evidenceReference, String sha256,
                      String description, String uploadedBy,
                      Instant createdAt) {}

record CreateChecklistItemRequest(
        @NotNull Long drillId,
        @NotBlank @Size(max = 160) String itemName,
        @NotBlank @Size(max = 600) String acceptanceCriteria) {}

record UpdateChecklistItemRequest(
        @NotBlank String result,
        @NotBlank @Size(max = 1000) String operatorNotes,
        @Size(max = 500) String evidenceReference) {}

record ChecklistItem(long id, long drillId, String itemName,
                     String acceptanceCriteria, String result,
                     String operatorNotes, String evidenceReference,
                     String updatedBy, Instant createdAt, Instant updatedAt) {}

record SubmitEvidenceRequest(
        @NotBlank @Size(max = 1000) String submissionNotes) {}

record ReviewEvidenceRequest(
        @NotBlank String decision,
        @NotBlank @Size(max = 1500) String reviewerComments) {}

record EvidenceReview(long id, long drillId, String decision,
                      String reviewerComments, String reviewedBy,
                      Instant reviewedAt) {}

record EvidenceAuditEvent(long id, long drillId, String eventType,
                          String actor, String details, Instant occurredAt) {}

record EvidenceSummary(long evidenceCount, long checklistTotal,
                       long checklistPassed, long checklistFailed,
                       long checklistPending, String packageStatus,
                       String latestReviewDecision) {}

@Repository
class RecoveryEvidenceRepository {
    private final JdbcTemplate jdbc;

    RecoveryEvidenceRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    boolean drillExists(long drillId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sb_backup_recovery_drills WHERE id=?",
                Integer.class, drillId);
        return count != null && count > 0;
    }

    String drillStatus(long drillId) {
        List<String> statuses = jdbc.query(
                "SELECT status FROM sb_backup_recovery_drills WHERE id=?",
                (rs, row) -> rs.getString(1), drillId);
        return statuses.isEmpty() ? null : statuses.get(0);
    }

    @Transactional
    EvidenceRecord registerEvidence(RegisterEvidenceRequest request, String actor) {
        Long id = jdbc.queryForObject("""
                INSERT INTO sb_recovery_drill_evidence
                  (drill_id,evidence_type,evidence_reference,sha256,
                   description,uploaded_by)
                VALUES (?,?,?,?,?,?) RETURNING id
                """, Long.class, request.drillId(), request.evidenceType().trim(),
                request.evidenceReference().trim(),
                blankToNull(request.sha256()), request.description().trim(), actor);
        if (id == null) throw new IllegalStateException("Evidence insert failed.");
        audit(request.drillId(), "EVIDENCE_REGISTERED", actor,
                "Evidence metadata registered: " + id);
        return evidence(id);
    }

    EvidenceRecord evidence(long id) {
        List<EvidenceRecord> rows = jdbc.query("""
                SELECT * FROM sb_recovery_drill_evidence WHERE id=?
                """, (rs, row) -> new EvidenceRecord(
                rs.getLong("id"), rs.getLong("drill_id"),
                rs.getString("evidence_type"), rs.getString("evidence_reference"),
                rs.getString("sha256"), rs.getString("description"),
                rs.getString("uploaded_by"), instant(rs.getTimestamp("created_at"))), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<EvidenceRecord> evidenceForDrill(long drillId) {
        return jdbc.query("""
                SELECT * FROM sb_recovery_drill_evidence
                WHERE drill_id=? ORDER BY created_at,id
                """, (rs, row) -> new EvidenceRecord(
                rs.getLong("id"), rs.getLong("drill_id"),
                rs.getString("evidence_type"), rs.getString("evidence_reference"),
                rs.getString("sha256"), rs.getString("description"),
                rs.getString("uploaded_by"), instant(rs.getTimestamp("created_at"))),
                drillId);
    }

    @Transactional
    ChecklistItem createChecklistItem(CreateChecklistItemRequest request, String actor) {
        Long id = jdbc.queryForObject("""
                INSERT INTO sb_recovery_drill_checklist
                  (drill_id,item_name,acceptance_criteria,updated_by)
                VALUES (?,?,?,?) RETURNING id
                """, Long.class, request.drillId(), request.itemName().trim(),
                request.acceptanceCriteria().trim(), actor);
        if (id == null) throw new IllegalStateException("Checklist insert failed.");
        audit(request.drillId(), "CHECKLIST_ITEM_CREATED", actor,
                "Checklist item created: " + id);
        return checklistItem(id);
    }

    ChecklistItem checklistItem(long id) {
        List<ChecklistItem> rows = jdbc.query("""
                SELECT * FROM sb_recovery_drill_checklist WHERE id=?
                """, (rs, row) -> mapChecklist(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<ChecklistItem> checklistForDrill(long drillId) {
        return jdbc.query("""
                SELECT * FROM sb_recovery_drill_checklist
                WHERE drill_id=? ORDER BY id
                """, (rs, row) -> mapChecklist(rs), drillId);
    }

    @Transactional
    ChecklistItem updateChecklist(long id, String result, String notes,
                                  String evidenceReference, String actor) {
        int changed = jdbc.update("""
                UPDATE sb_recovery_drill_checklist
                SET result=?,operator_notes=?,evidence_reference=?,
                    updated_by=?,updated_at=CURRENT_TIMESTAMP
                WHERE id=?
                """, result, notes, blankToNull(evidenceReference), actor, id);
        if (changed != 1) return null;
        ChecklistItem item = checklistItem(id);
        audit(item.drillId(), "CHECKLIST_ITEM_UPDATED", actor,
                "Checklist item " + id + " changed to " + result);
        return item;
    }

    @Transactional
    void submit(long drillId, String notes, String actor) {
        jdbc.update("""
                INSERT INTO sb_recovery_drill_evidence_submissions
                  (drill_id,submission_notes,submitted_by,status)
                VALUES (?,?,?,'SUBMITTED')
                """, drillId, notes, actor);
        audit(drillId, "EVIDENCE_SUBMITTED", actor, "Evidence package submitted for review.");
    }

    String packageStatus(long drillId) {
        List<String> statuses = jdbc.query("""
                SELECT status FROM sb_recovery_drill_evidence_submissions
                WHERE drill_id=? ORDER BY submitted_at DESC,id DESC LIMIT 1
                """, (rs, row) -> rs.getString(1), drillId);
        return statuses.isEmpty() ? "NOT_SUBMITTED" : statuses.get(0);
    }

    @Transactional
    EvidenceReview review(long drillId, String decision, String comments, String actor) {
        Long submissionId = jdbc.query("""
                SELECT id FROM sb_recovery_drill_evidence_submissions
                WHERE drill_id=? AND status='SUBMITTED'
                ORDER BY submitted_at DESC,id DESC LIMIT 1
                """, rs -> rs.next() ? rs.getLong(1) : null, drillId);
        if (submissionId == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "No submitted evidence package is awaiting review.");
        }
        Long reviewId = jdbc.queryForObject("""
                INSERT INTO sb_recovery_drill_evidence_reviews
                  (submission_id,drill_id,decision,reviewer_comments,reviewed_by)
                VALUES (?,?,?,?,?) RETURNING id
                """, Long.class, submissionId, drillId, decision, comments, actor);
        String submissionStatus = "APPROVED".equals(decision) ? "APPROVED" : "REJECTED";
        jdbc.update("""
                UPDATE sb_recovery_drill_evidence_submissions
                SET status=?,updated_at=CURRENT_TIMESTAMP WHERE id=?
                """, submissionStatus, submissionId);
        audit(drillId, "EVIDENCE_" + submissionStatus, actor,
                "Evidence review " + submissionStatus + ": review " + reviewId);
        return review(reviewId);
    }

    EvidenceReview review(long id) {
        List<EvidenceReview> rows = jdbc.query("""
                SELECT * FROM sb_recovery_drill_evidence_reviews WHERE id=?
                """, (rs, row) -> new EvidenceReview(
                rs.getLong("id"), rs.getLong("drill_id"), rs.getString("decision"),
                rs.getString("reviewer_comments"), rs.getString("reviewed_by"),
                instant(rs.getTimestamp("reviewed_at"))), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<EvidenceAuditEvent> auditForDrill(long drillId) {
        return jdbc.query("""
                SELECT * FROM sb_recovery_drill_evidence_audit
                WHERE drill_id=? ORDER BY occurred_at,id
                """, (rs, row) -> new EvidenceAuditEvent(
                rs.getLong("id"), rs.getLong("drill_id"), rs.getString("event_type"),
                rs.getString("actor"), rs.getString("details"),
                instant(rs.getTimestamp("occurred_at"))), drillId);
    }

    EvidenceSummary summary(long drillId) {
        long evidenceCount = count("""
                SELECT COUNT(*) FROM sb_recovery_drill_evidence WHERE drill_id=?
                """, drillId);
        long total = count("""
                SELECT COUNT(*) FROM sb_recovery_drill_checklist WHERE drill_id=?
                """, drillId);
        long passed = count("""
                SELECT COUNT(*) FROM sb_recovery_drill_checklist
                WHERE drill_id=? AND result='PASS'
                """, drillId);
        long failed = count("""
                SELECT COUNT(*) FROM sb_recovery_drill_checklist
                WHERE drill_id=? AND result='FAIL'
                """, drillId);
        long pending = total - passed - failed;
        List<String> decisions = jdbc.query("""
                SELECT decision FROM sb_recovery_drill_evidence_reviews
                WHERE drill_id=? ORDER BY reviewed_at DESC,id DESC LIMIT 1
                """, (rs, row) -> rs.getString(1), drillId);
        return new EvidenceSummary(evidenceCount, total, passed, failed, pending,
                packageStatus(drillId), decisions.isEmpty() ? null : decisions.get(0));
    }

    @Transactional
    void audit(long drillId, String eventType, String actor, String details) {
        jdbc.update("""
                INSERT INTO sb_recovery_drill_evidence_audit
                  (drill_id,event_type,actor,details)
                VALUES (?,?,?,?)
                """, drillId, eventType, actor, details);
    }

    private long count(String sql, long drillId) {
        Long value = jdbc.queryForObject(sql, Long.class, drillId);
        return value == null ? 0 : value;
    }

    private ChecklistItem mapChecklist(java.sql.ResultSet rs)
            throws java.sql.SQLException {
        return new ChecklistItem(rs.getLong("id"), rs.getLong("drill_id"),
                rs.getString("item_name"), rs.getString("acceptance_criteria"),
                rs.getString("result"), rs.getString("operator_notes"),
                rs.getString("evidence_reference"), rs.getString("updated_by"),
                instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("updated_at")));
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }
}

@Service
class RecoveryEvidenceService {
    private final RecoveryEvidenceRepository repository;

    RecoveryEvidenceService(RecoveryEvidenceRepository repository) {
        this.repository = repository;
    }

    List<Object> drillEvidence(long drillId) {
        ensureDrill(drillId);
        return List.of(repository.evidenceForDrill(drillId),
                repository.checklistForDrill(drillId));
    }

    EvidenceRecord register(RegisterEvidenceRequest request, String actor) {
        ensureDrill(request.drillId());
        ensureDrillEditable(request.drillId());
        return repository.registerEvidence(request, actor);
    }

    ChecklistItem addChecklist(CreateChecklistItemRequest request, String actor) {
        ensureDrill(request.drillId());
        ensureDrillEditable(request.drillId());
        return repository.createChecklistItem(request, actor);
    }

    ChecklistItem updateChecklist(long itemId, UpdateChecklistItemRequest request,
                                  String actor) {
        String result = request.result().trim().toUpperCase(Locale.ROOT);
        if (!List.of("PASS", "FAIL", "NOT_APPLICABLE", "PENDING").contains(result)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Result must be PASS, FAIL, NOT_APPLICABLE or PENDING.");
        }
        ChecklistItem existing = repository.checklistItem(itemId);
        if (existing == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Checklist item not found.");
        ensureDrillEditable(existing.drillId());
        ChecklistItem updated = repository.updateChecklist(itemId, result,
                request.operatorNotes().trim(), request.evidenceReference(), actor);
        return updated;
    }

    void submit(long drillId, SubmitEvidenceRequest request, String actor) {
        ensureDrill(drillId);
        ensureDrillEditable(drillId);
        List<ChecklistItem> items = repository.checklistForDrill(drillId);
        if (items.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Add checklist items before submitting the package.");
        }
        boolean incomplete = items.stream().anyMatch(item ->
                "PENDING".equals(item.result()));
        if (incomplete) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Resolve all PENDING checklist items before submission.");
        }
        if (items.stream().noneMatch(item -> "PASS".equals(item.result()))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "At least one checklist item must pass before submission.");
        }
        repository.submit(drillId, request.submissionNotes().trim(), actor);
    }

    EvidenceReview review(long drillId, ReviewEvidenceRequest request, String actor) {
        ensureDrill(drillId);
        String decision = request.decision().trim().toUpperCase(Locale.ROOT);
        if (!List.of("APPROVE", "REJECT").contains(decision)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Decision must be APPROVE or REJECT.");
        }
        return repository.review(drillId, decision, request.reviewerComments().trim(), actor);
    }

    List<EvidenceAuditEvent> audit(long drillId) {
        ensureDrill(drillId);
        return repository.auditForDrill(drillId);
    }

    EvidenceSummary summary(long drillId) {
        ensureDrill(drillId);
        return repository.summary(drillId);
    }

    private void ensureDrill(long drillId) {
        if (!repository.drillExists(drillId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "Recovery drill not found.");
        }
    }

    private void ensureDrillEditable(long drillId) {
        String status = repository.packageStatus(drillId);
        if ("SUBMITTED".equals(status) || "APPROVED".equals(status)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Evidence is locked after submission or approval.");
        }
    }
}

@RestController
@RequestMapping("/api/recovery-drill-evidence")
class RecoveryEvidenceController {
    private final RecoveryEvidenceService service;

    RecoveryEvidenceController(RecoveryEvidenceService service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    EvidenceRecord register(@Valid @RequestBody RegisterEvidenceRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.register(request, auth.getName());
    }

    @GetMapping("/drills/{drillId}")
    List<Object> drillEvidence(@PathVariable long drillId) {
        return service.drillEvidence(drillId);
    }

    @PostMapping("/checklist")
    @ResponseStatus(HttpStatus.CREATED)
    ChecklistItem addChecklist(@Valid @RequestBody CreateChecklistItemRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.addChecklist(request, auth.getName());
    }

    @PutMapping("/checklist/{itemId}")
    ChecklistItem updateChecklist(@PathVariable long itemId,
            @Valid @RequestBody UpdateChecklistItemRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.updateChecklist(itemId, request, auth.getName());
    }

    @PostMapping("/drills/{drillId}/submit")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void submit(@PathVariable long drillId,
            @Valid @RequestBody SubmitEvidenceRequest request,
            org.springframework.security.core.Authentication auth) {
        service.submit(drillId, request, auth.getName());
    }

    @PostMapping("/drills/{drillId}/review")
    EvidenceReview review(@PathVariable long drillId,
            @Valid @RequestBody ReviewEvidenceRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.review(drillId, request, auth.getName());
    }

    @GetMapping("/drills/{drillId}/audit")
    List<EvidenceAuditEvent> audit(@PathVariable long drillId) {
        return service.audit(drillId);
    }

    @GetMapping("/drills/{drillId}/summary")
    EvidenceSummary summary(@PathVariable long drillId) {
        return service.summary(drillId);
    }
}

/*
 * PostgreSQL schema:
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_drill_evidence (
 *   id BIGSERIAL PRIMARY KEY,
 *   drill_id BIGINT NOT NULL REFERENCES sb_backup_recovery_drills(id),
 *   evidence_type VARCHAR(120) NOT NULL,
 *   evidence_reference VARCHAR(500) NOT NULL,
 *   sha256 CHAR(64),
 *   description VARCHAR(1000) NOT NULL,
 *   uploaded_by VARCHAR(80) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_drill_checklist (
 *   id BIGSERIAL PRIMARY KEY,
 *   drill_id BIGINT NOT NULL REFERENCES sb_backup_recovery_drills(id),
 *   item_name VARCHAR(160) NOT NULL,
 *   acceptance_criteria VARCHAR(600) NOT NULL,
 *   result VARCHAR(20) NOT NULL DEFAULT 'PENDING'
 *     CHECK (result IN ('PASS','FAIL','NOT_APPLICABLE','PENDING')),
 *   operator_notes VARCHAR(1000),
 *   evidence_reference VARCHAR(500),
 *   updated_by VARCHAR(80) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_drill_evidence_submissions (
 *   id BIGSERIAL PRIMARY KEY,
 *   drill_id BIGINT NOT NULL REFERENCES sb_backup_recovery_drills(id),
 *   submission_notes VARCHAR(1000) NOT NULL,
 *   submitted_by VARCHAR(80) NOT NULL,
 *   status VARCHAR(20) NOT NULL CHECK (status IN ('SUBMITTED','APPROVED','REJECTED')),
 *   submitted_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_drill_evidence_reviews (
 *   id BIGSERIAL PRIMARY KEY,
 *   submission_id BIGINT NOT NULL REFERENCES sb_recovery_drill_evidence_submissions(id),
 *   drill_id BIGINT NOT NULL REFERENCES sb_backup_recovery_drills(id),
 *   decision VARCHAR(10) NOT NULL CHECK (decision IN ('APPROVE','REJECT')),
 *   reviewer_comments VARCHAR(1500) NOT NULL,
 *   reviewed_by VARCHAR(80) NOT NULL,
 *   reviewed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_drill_evidence_audit (
 *   id BIGSERIAL PRIMARY KEY,
 *   drill_id BIGINT NOT NULL REFERENCES sb_backup_recovery_drills(id),
 *   event_type VARCHAR(60) NOT NULL,
 *   actor VARCHAR(80) NOT NULL,
 *   details VARCHAR(1000) NOT NULL,
 *   occurred_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_recovery_evidence_drill
 *   ON sb_recovery_drill_evidence(drill_id,created_at);
 * CREATE INDEX IF NOT EXISTS idx_recovery_checklist_drill
 *   ON sb_recovery_drill_checklist(drill_id,id);
 * CREATE INDEX IF NOT EXISTS idx_recovery_submission_drill
 *   ON sb_recovery_drill_evidence_submissions(drill_id,submitted_at DESC);
 * CREATE INDEX IF NOT EXISTS idx_recovery_evidence_audit_drill
 *   ON sb_recovery_drill_evidence_audit(drill_id,occurred_at);
 *
 * Notes:
 * - Use a separate reviewer role and prevent users from approving their own
 *   submissions in production. This demo authenticates users but does not
 *   implement role separation or self-approval prevention.
 * - The audit table is append-only by application convention, not immutable
 *   against a database administrator. Restrict UPDATE/DELETE privileges.
 * - Evidence references must be authorized by the evidence storage system.
 * - Add transaction-aware integration tests and pagination for large audits.
 */
