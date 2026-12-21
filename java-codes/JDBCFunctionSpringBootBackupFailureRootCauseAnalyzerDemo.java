/*
 * Program 225: Spring Boot PostgreSQL Backup Failure Root Cause Analyzer
 *
 * Java 17+, Spring Boot 3.x dependencies:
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
 *
 * Features:
 *   - categorizes failed backup records using their stored error text;
 *   - groups recurring failures by normalized category and signature;
 *   - calculates frequency and most recent occurrence;
 *   - stores operator-reviewed root-cause assessments;
 *   - tracks corrective actions and their workflow status.
 *
 * IMPORTANT:
 * The analyzer uses deterministic keyword rules, not machine learning.
 * Its root-cause category is a diagnostic hint, not proof of cause. Avoid
 * storing secrets, credentials, customer data or full connection strings in
 * backup error messages. Restrict access to diagnostic details.
 *
 * APIs (HTTP Basic authentication):
 *   GET  /api/backup-failure-analysis/summary
 *   GET  /api/backup-failure-analysis/failures
 *   GET  /api/backup-failure-analysis/patterns
 *   POST /api/backup-failure-analysis/assessments
 *   GET  /api/backup-failure-analysis/assessments
 *   POST /api/backup-failure-analysis/actions
 *   PUT  /api/backup-failure-analysis/actions/{id}/status
 *
 * Uses existing sb_users and sb_pitr_base_backups tables. The backup table
 * must contain an error_message column; adjust the query if your schema uses
 * a different error-detail column.
 */

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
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
import java.util.regex.Pattern;

@SpringBootApplication
public class JDBCFunctionSpringBootBackupFailureRootCauseAnalyzerDemo {
    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootBackupFailureRootCauseAnalyzerDemo.class, args);
    }
}

@Configuration
class BackupFailureAnalysisSecurityConfiguration {
    @Bean
    UserDetailsService backupFailureAnalysisUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("BACKUP_FAILURE_ANALYST").build();
        };
    }

    @Bean
    SecurityFilterChain backupFailureAnalysisSecurity(HttpSecurity http)
            throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/backup-failure-analysis/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record BackupFailure(long id, String backupName, String errorMessage,
                     Instant createdAt) {}

record FailurePattern(String category, String signature,
                      long occurrences, Instant latestOccurrence,
                      String suggestedInvestigation) {}

record FailureAnalysisSummary(long failedRecords, long categorizedRecords,
                              long uncategorizedRecords,
                              List<FailurePattern> topPatterns) {}

record CreateAssessmentRequest(
        @NotNull Long backupId,
        @NotBlank @Size(max = 80) String confirmedCategory,
        @NotBlank @Size(max = 1500) String rootCause,
        @NotBlank @Size(max = 1500) String evidence,
        @NotBlank @Size(max = 1500) String correctiveRecommendation) {}

record RootCauseAssessment(long id, long backupId, String confirmedCategory,
                           String rootCause, String evidence,
                           String correctiveRecommendation,
                           String assessedBy, Instant assessedAt) {}

record CreateCorrectiveActionRequest(
        @NotNull Long assessmentId,
        @NotBlank @Size(max = 500) String actionDescription,
        @NotBlank @Size(max = 80) String owner,
        @NotNull Instant dueAt) {}

record UpdateCorrectiveActionStatusRequest(
        @NotBlank String status,
        @NotBlank @Size(max = 1000) String completionNotes) {}

record CorrectiveAction(long id, long assessmentId, String actionDescription,
                        String owner, Instant dueAt, String status,
                        String completionNotes, String createdBy,
                        Instant createdAt, Instant updatedAt) {}

@Repository
class BackupFailureAnalysisRepository {
    private final JdbcTemplate jdbc;

    BackupFailureAnalysisRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<BackupFailure> failures(int limit) {
        return jdbc.query("""
                SELECT id,backup_name,error_message,created_at
                FROM sb_pitr_base_backups
                WHERE status='FAILED'
                ORDER BY created_at DESC,id DESC LIMIT ?
                """, (rs, row) -> new BackupFailure(
                rs.getLong("id"), rs.getString("backup_name"),
                rs.getString("error_message"), instant(rs.getTimestamp("created_at"))),
                limit);
    }

    boolean failedBackupExists(long id) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM sb_pitr_base_backups
                WHERE id=? AND status='FAILED'
                """, Integer.class, id);
        return count != null && count > 0;
    }

    @Transactional
    RootCauseAssessment saveAssessment(CreateAssessmentRequest request, String actor) {
        Long id = jdbc.queryForObject("""
                INSERT INTO sb_backup_failure_assessments
                  (backup_id,confirmed_category,root_cause,evidence,
                   corrective_recommendation,assessed_by)
                VALUES (?,?,?,?,?,?) RETURNING id
                """, Long.class, request.backupId(), request.confirmedCategory(),
                request.rootCause(), request.evidence(),
                request.correctiveRecommendation(), actor);
        if (id == null) throw new IllegalStateException("Could not save assessment.");
        return assessment(id);
    }

    RootCauseAssessment assessment(long id) {
        List<RootCauseAssessment> rows = jdbc.query("""
                SELECT * FROM sb_backup_failure_assessments WHERE id=?
                """, (rs, row) -> new RootCauseAssessment(
                rs.getLong("id"), rs.getLong("backup_id"),
                rs.getString("confirmed_category"), rs.getString("root_cause"),
                rs.getString("evidence"), rs.getString("corrective_recommendation"),
                rs.getString("assessed_by"), instant(rs.getTimestamp("assessed_at"))), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<RootCauseAssessment> assessments(int limit) {
        return jdbc.query("""
                SELECT * FROM sb_backup_failure_assessments
                ORDER BY assessed_at DESC,id DESC LIMIT ?
                """, (rs, row) -> new RootCauseAssessment(
                rs.getLong("id"), rs.getLong("backup_id"),
                rs.getString("confirmed_category"), rs.getString("root_cause"),
                rs.getString("evidence"), rs.getString("corrective_recommendation"),
                rs.getString("assessed_by"), instant(rs.getTimestamp("assessed_at"))),
                limit);
    }

    @Transactional
    CorrectiveAction createAction(CreateCorrectiveActionRequest request, String actor) {
        Long id = jdbc.queryForObject("""
                INSERT INTO sb_backup_corrective_actions
                  (assessment_id,action_description,owner,due_at,status,created_by)
                VALUES (?,?,?,?,'OPEN',?) RETURNING id
                """, Long.class, request.assessmentId(), request.actionDescription(),
                request.owner(), Timestamp.from(request.dueAt()), actor);
        if (id == null) throw new IllegalStateException("Could not create corrective action.");
        return action(id);
    }

    @Transactional
    CorrectiveAction updateAction(long id, String status, String notes) {
        int changed = jdbc.update("""
                UPDATE sb_backup_corrective_actions
                SET status=?,completion_notes=?,updated_at=CURRENT_TIMESTAMP
                WHERE id=?
                """, status, notes, id);
        if (changed != 1) return null;
        return action(id);
    }

    CorrectiveAction action(long id) {
        List<CorrectiveAction> rows = jdbc.query("""
                SELECT * FROM sb_backup_corrective_actions WHERE id=?
                """, (rs, row) -> mapAction(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private CorrectiveAction mapAction(java.sql.ResultSet rs)
            throws java.sql.SQLException {
        return new CorrectiveAction(rs.getLong("id"), rs.getLong("assessment_id"),
                rs.getString("action_description"), rs.getString("owner"),
                instant(rs.getTimestamp("due_at")), rs.getString("status"),
                rs.getString("completion_notes"), rs.getString("created_by"),
                instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("updated_at")));
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }
}

@Service
class BackupFailureAnalysisService {
    private static final Pattern SPACE = Pattern.compile("\\s+");
    private final BackupFailureAnalysisRepository repository;

    BackupFailureAnalysisService(BackupFailureAnalysisRepository repository) {
        this.repository = repository;
    }

    List<BackupFailure> failures(int limit) {
        return repository.failures(Math.max(1, Math.min(limit, 200)));
    }

    List<FailurePattern> patterns(int limit) {
        java.util.Map<String, PatternAccumulator> grouped = new java.util.LinkedHashMap<>();
        for (BackupFailure failure : repository.failures(500)) {
            Classification c = classify(failure.errorMessage());
            if ("UNKNOWN".equals(c.category())) continue;
            PatternAccumulator accumulator = grouped.computeIfAbsent(
                    c.category() + "|" + c.signature(),
                    ignored -> new PatternAccumulator(c, failure.createdAt()));
            accumulator.count++;
            if (failure.createdAt() != null
                    && (accumulator.latest == null
                    || failure.createdAt().isAfter(accumulator.latest))) {
                accumulator.latest = failure.createdAt();
            }
        }
        return grouped.values().stream()
                .sorted((a, b) -> Long.compare(b.count, a.count))
                .limit(Math.max(1, Math.min(limit, 50)))
                .map(a -> new FailurePattern(a.classification.category(),
                        a.classification.signature(), a.count, a.latest,
                        a.classification.suggestion()))
                .toList();
    }

    FailureAnalysisSummary summary() {
        List<BackupFailure> failures = repository.failures(500);
        long categorized = failures.stream()
                .filter(f -> !"UNKNOWN".equals(classify(f.errorMessage()).category()))
                .count();
        return new FailureAnalysisSummary(failures.size(), categorized,
                failures.size() - categorized, patterns(10));
    }

    RootCauseAssessment assess(CreateAssessmentRequest request, String actor) {
        if (!repository.failedBackupExists(request.backupId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "Failed backup record not found.");
        }
        return repository.saveAssessment(request, actor);
    }

    List<RootCauseAssessment> assessments(int limit) {
        return repository.assessments(Math.max(1, Math.min(limit, 200)));
    }

    CorrectiveAction createAction(CreateCorrectiveActionRequest request, String actor) {
        if (repository.assessment(request.assessmentId()) == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "Root-cause assessment not found.");
        }
        if (!request.dueAt().isAfter(Instant.now())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Corrective-action due date must be in the future.");
        }
        return repository.createAction(request, actor);
    }

    CorrectiveAction updateAction(long id, UpdateCorrectiveActionStatusRequest request) {
        String status = request.status().trim().toUpperCase(Locale.ROOT);
        if (!List.of("OPEN", "IN_PROGRESS", "COMPLETED", "CANCELLED").contains(status)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Status must be OPEN, IN_PROGRESS, COMPLETED or CANCELLED.");
        }
        if ("COMPLETED".equals(status) && request.completionNotes().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Completion notes are required.");
        }
        CorrectiveAction updated = repository.updateAction(
                id, status, request.completionNotes().trim());
        if (updated == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Corrective action not found.");
        return updated;
    }

    private Classification classify(String raw) {
        String message = raw == null ? "" : raw.toLowerCase(Locale.ROOT);
        if (containsAny(message, "permission denied", "access denied", "operation not permitted")) {
            return new Classification("PERMISSION", "FILE_PERMISSION_ERROR",
                    "Review service account permissions and directory ownership.");
        }
        if (containsAny(message, "no space left", "disk full", "insufficient storage")) {
            return new Classification("STORAGE_CAPACITY", "STORAGE_FULL",
                    "Check filesystem capacity, quotas and retention policy.");
        }
        if (containsAny(message, "connection refused", "connection timed out",
                "could not connect", "connection reset")) {
            return new Classification("CONNECTIVITY", "DATABASE_CONNECTIVITY",
                    "Check database availability, network path and connection settings.");
        }
        if (containsAny(message, "authentication failed", "password authentication failed",
                "invalid password", "no password supplied")) {
            return new Classification("AUTHENTICATION", "DATABASE_AUTH_FAILURE",
                    "Verify secret rotation, service credentials and authentication policy.");
        }
        if (containsAny(message, "timeout", "timed out", "canceling statement")) {
            return new Classification("TIMEOUT", "OPERATION_TIMEOUT",
                    "Review workload, query duration, resource pressure and timeout settings.");
        }
        if (containsAny(message, "checksum", "corrupt", "invalid page")) {
            return new Classification("INTEGRITY", "DATA_INTEGRITY_WARNING",
                    "Preserve logs and validate backup integrity using an isolated restore.");
        }
        if (containsAny(message, "wal", "archive_command", "archiving")) {
            return new Classification("WAL_ARCHIVING", "WAL_ARCHIVE_FAILURE",
                    "Inspect PostgreSQL archiver statistics, archive destination and WAL pipeline.");
        }
        if (containsAny(message, "file not found", "no such file", "cannot stat")) {
            return new Classification("MISSING_FILE", "SOURCE_FILE_MISSING",
                    "Check backup source paths, mounts and expected file availability.");
        }
        return new Classification("UNKNOWN",
                SPACE.matcher(message).replaceAll(" ").trim(),
                "Review sanitized diagnostic logs and investigate manually.");
    }

    private boolean containsAny(String text, String... terms) {
        for (String term : terms) if (text.contains(term)) return true;
        return false;
    }

    private record Classification(String category, String signature,
                                  String suggestion) {}

    private static class PatternAccumulator {
        final Classification classification;
        long count;
        Instant latest;
        PatternAccumulator(Classification classification, Instant latest) {
            this.classification = classification;
            this.latest = latest;
        }
    }
}

@RestController
@RequestMapping("/api/backup-failure-analysis")
class BackupFailureAnalysisController {
    private final BackupFailureAnalysisService service;

    BackupFailureAnalysisController(BackupFailureAnalysisService service) {
        this.service = service;
    }

    @GetMapping("/summary")
    FailureAnalysisSummary summary() {
        return service.summary();
    }

    @GetMapping("/failures")
    List<BackupFailure> failures(@RequestParam(defaultValue = "50") int limit) {
        return service.failures(limit);
    }

    @GetMapping("/patterns")
    List<FailurePattern> patterns(@RequestParam(defaultValue = "20") int limit) {
        return service.patterns(limit);
    }

    @PostMapping("/assessments")
    @ResponseStatus(HttpStatus.CREATED)
    RootCauseAssessment assess(@Valid @RequestBody CreateAssessmentRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.assess(request, auth.getName());
    }

    @GetMapping("/assessments")
    List<RootCauseAssessment> assessments(
            @RequestParam(defaultValue = "50") int limit) {
        return service.assessments(limit);
    }

    @PostMapping("/actions")
    @ResponseStatus(HttpStatus.CREATED)
    CorrectiveAction createAction(
            @Valid @RequestBody CreateCorrectiveActionRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.createAction(request, auth.getName());
    }

    @PutMapping("/actions/{id}/status")
    CorrectiveAction updateAction(@PathVariable long id,
            @Valid @RequestBody UpdateCorrectiveActionStatusRequest request) {
        return service.updateAction(id, request);
    }
}

/*
 * Schema additions:
 *
 * CREATE TABLE IF NOT EXISTS sb_backup_failure_assessments (
 *   id BIGSERIAL PRIMARY KEY,
 *   backup_id BIGINT NOT NULL REFERENCES sb_pitr_base_backups(id),
 *   confirmed_category VARCHAR(80) NOT NULL,
 *   root_cause VARCHAR(1500) NOT NULL,
 *   evidence VARCHAR(1500) NOT NULL,
 *   corrective_recommendation VARCHAR(1500) NOT NULL,
 *   assessed_by VARCHAR(80) NOT NULL,
 *   assessed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS sb_backup_corrective_actions (
 *   id BIGSERIAL PRIMARY KEY,
 *   assessment_id BIGINT NOT NULL REFERENCES sb_backup_failure_assessments(id),
 *   action_description VARCHAR(500) NOT NULL,
 *   owner VARCHAR(80) NOT NULL,
 *   due_at TIMESTAMPTZ NOT NULL,
 *   status VARCHAR(20) NOT NULL CHECK
 *     (status IN ('OPEN','IN_PROGRESS','COMPLETED','CANCELLED')),
 *   completion_notes VARCHAR(1000),
 *   created_by VARCHAR(80) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * If the existing backup table has no error_message column, add a suitable
 * sanitized diagnostic field or adapt the repository query:
 *   ALTER TABLE sb_pitr_base_backups ADD COLUMN error_message TEXT;
 *
 * Setup:
 * 1. Apply the schema additions.
 * 2. Ensure failed backup records store sanitized error messages.
 * 3. GET /summary and /patterns to inspect recurring categories.
 * 4. Submit an operator-confirmed assessment for a failed backup.
 * 5. Create corrective actions and update their statuses.
 *
 * Production notes:
 * - Prefer structured error codes over parsing free-form text.
 * - Normalize signatures carefully; do not expose raw secrets in API responses.
 * - Add role-based access, audit events and optimistic locking for action updates.
 * - Add pagination and retention controls for large failure histories.
 * - A human operator must validate any suggested root cause before remediation.
 */
