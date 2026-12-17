/*
 * Program 215: Spring Boot PostgreSQL Backup Operations Dashboard
 *
 * Java 17+, Spring Boot 3.x dependencies:
 *   spring-boot-starter-web
 *   spring-boot-starter-jdbc
 *   spring-boot-starter-security
 *   postgresql (runtime)
 *
 * Integrates with the catalog and notification tables introduced in
 * Programs 212-214:
 *   sb_backup_runs
 *   sb_backup_notification_outbox
 *
 * application.properties:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   spring.sql.init.mode=never
 *
 * Endpoints:
 *   GET /dashboard                 - browser dashboard
 *   GET /api/backup-dashboard/summary
 *   GET /api/backup-dashboard/trend?days=7
 *   GET /api/backup-dashboard/recent?limit=20
 *
 * Authentication:
 *   HTTP Basic authentication backed by Program 212's sb_users table.
 *   This is a learning example. Use HTTPS and OIDC/JWT in production.
 *
 * Metrics:
 *   - total, completed, failed and running backup runs;
 *   - success rate and most recent successful backup;
 *   - total bytes in completed backup files (catalog estimate);
 *   - average completed backup duration;
 *   - daily completed/failed trend;
 *   - recent backup runs and notification delivery states.
 *
 * Important:
 *   Storage usage is calculated from catalog file_size_bytes, not by scanning
 *   the filesystem/object store. It is therefore an estimate of recorded
 *   backup sizes, not a live measurement of all storage consumption.
 */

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
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@SpringBootApplication
public class JDBCFunctionSpringBootBackupDashboardDemo {
    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootBackupDashboardDemo.class, args);
    }
}

@Configuration
class BackupDashboardSecurityConfiguration {
    @Bean
    UserDetailsService backupDashboardUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) {
                throw new UsernameNotFoundException("User not found.");
            }
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("BACKUP_DASHBOARD_USER").build();
        };
    }

    @Bean
    SecurityFilterChain backupDashboardSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/dashboard", "/api/backup-dashboard/**")
                        .authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults())
                .build();
    }
}

record BackupDashboardSummary(
        long totalRuns,
        long completedRuns,
        long failedRuns,
        long runningRuns,
        double successRatePercent,
        Long latestSuccessfulBackupEpochMillis,
        long recordedStorageBytes,
        Long averageDurationSeconds,
        long pendingNotifications,
        long sentNotifications,
        long failedNotifications) {}

record BackupDashboardDailyTrend(
        LocalDate day, long completedRuns, long failedRuns) {}

record BackupDashboardRecentRun(
        long id, long tenantId, String fileName, String status,
        Long sizeBytes, Long durationSeconds, Instant createdAt,
        Instant finishedAt, String createdBy, String message) {}

@Repository
class BackupDashboardRepository {
    private final JdbcTemplate jdbc;

    BackupDashboardRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public BackupDashboardSummary summary() {
        return jdbc.query("""
                SELECT
                  COUNT(*) AS total_runs,
                  COUNT(*) FILTER (WHERE status='COMPLETED') AS completed_runs,
                  COUNT(*) FILTER (WHERE status='FAILED') AS failed_runs,
                  COUNT(*) FILTER (WHERE status='RUNNING') AS running_runs,
                  COALESCE(SUM(file_size_bytes)
                    FILTER (WHERE status='COMPLETED'),0) AS storage_bytes,
                  AVG(EXTRACT(EPOCH FROM (finished_at-created_at)))
                    FILTER (WHERE status='COMPLETED') AS average_duration,
                  (SELECT MAX(finished_at) FROM sb_backup_runs
                    WHERE status='COMPLETED') AS latest_success
                FROM sb_backup_runs
                """, rs -> {
            rs.next();
            long total = rs.getLong("total_runs");
            long completed = rs.getLong("completed_runs");
            long failed = rs.getLong("failed_runs");
            long running = rs.getLong("running_runs");
            long storage = rs.getLong("storage_bytes");
            double average = rs.getDouble("average_duration");
            Long averageSeconds = rs.wasNull() ? null : Math.round(average);
            Timestamp latest = rs.getTimestamp("latest_success");

            long pending = notificationCount("PENDING");
            long sent = notificationCount("SENT");
            long notificationFailed = notificationCount("FAILED");

            double successRate = total == 0 ? 0.0
                    : completed * 100.0 / total;
            return new BackupDashboardSummary(
                    total, completed, failed, running, successRate,
                    latest == null ? null : latest.getTime(),
                    storage, averageSeconds, pending, sent, notificationFailed);
        });
    }

    private long notificationCount(String status) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sb_backup_notification_outbox WHERE status=?",
                Long.class, status);
        return count == null ? 0 : count;
    }

    public List<BackupDashboardDailyTrend> trend(int days) {
        LocalDate start = LocalDate.now().minusDays(days - 1L);
        return jdbc.query("""
                SELECT created_at::date AS backup_day,
                  COUNT(*) FILTER (WHERE status='COMPLETED') AS completed_count,
                  COUNT(*) FILTER (WHERE status='FAILED') AS failed_count
                FROM sb_backup_runs
                WHERE created_at >= ?
                GROUP BY created_at::date
                ORDER BY backup_day
                """, (rs, row) -> new BackupDashboardDailyTrend(
                rs.getDate("backup_day").toLocalDate(),
                rs.getLong("completed_count"),
                rs.getLong("failed_count")),
                java.sql.Date.valueOf(start));
    }

    public List<BackupDashboardRecentRun> recent(int limit) {
        return jdbc.query("""
                SELECT id,tenant_id,file_name,status,file_size_bytes,
                  CASE WHEN finished_at IS NULL THEN NULL
                    ELSE EXTRACT(EPOCH FROM (finished_at-created_at))::BIGINT
                  END AS duration_seconds,
                  created_at,finished_at,created_by,message
                FROM sb_backup_runs
                ORDER BY created_at DESC,id DESC
                LIMIT ?
                """, (rs, row) -> {
            long sizeValue = rs.getLong("file_size_bytes");
            Long size = rs.wasNull() ? null : sizeValue;
            long durationValue = rs.getLong("duration_seconds");
            Long duration = rs.wasNull() ? null : durationValue;
            Timestamp created = rs.getTimestamp("created_at");
            Timestamp finished = rs.getTimestamp("finished_at");
            return new BackupDashboardRecentRun(
                    rs.getLong("id"), rs.getLong("tenant_id"),
                    rs.getString("file_name"), rs.getString("status"),
                    size, duration,
                    created == null ? null : created.toInstant(),
                    finished == null ? null : finished.toInstant(),
                    rs.getString("created_by"), rs.getString("message"));
        }, limit);
    }
}

@Service
class BackupDashboardService {
    private final BackupDashboardRepository repository;

    BackupDashboardService(BackupDashboardRepository repository) {
        this.repository = repository;
    }

    public BackupDashboardSummary summary() {
        return repository.summary();
    }

    public List<BackupDashboardDailyTrend> trend(int days) {
        if (days < 1 || days > 90) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "days must be between 1 and 90.");
        }
        return repository.trend(days);
    }

    public List<BackupDashboardRecentRun> recent(int limit) {
        if (limit < 1 || limit > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "limit must be between 1 and 100.");
        }
        return repository.recent(limit);
    }
}

@RestController
class BackupDashboardController {
    private final BackupDashboardService service;

    BackupDashboardController(BackupDashboardService service) {
        this.service = service;
    }

    @GetMapping(value = "/dashboard", produces = "text/html")
    public String dashboard() {
        return DASHBOARD_HTML;
    }

    @GetMapping("/api/backup-dashboard/summary")
    public BackupDashboardSummary summary() {
        return service.summary();
    }

    @GetMapping("/api/backup-dashboard/trend")
    public List<BackupDashboardDailyTrend> trend(
            @RequestParam(defaultValue = "7") int days) {
        return service.trend(days);
    }

    @GetMapping("/api/backup-dashboard/recent")
    public List<BackupDashboardRecentRun> recent(
            @RequestParam(defaultValue = "20") int limit) {
        return service.recent(limit);
    }

    private static final String DASHBOARD_HTML = """
            <!doctype html>
            <html lang="en">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width,initial-scale=1">
              <title>Backup Operations Dashboard</title>
              <style>
                *{box-sizing:border-box}
                body{margin:0;background:#f4f6fa;color:#172033;
                  font:15px system-ui,-apple-system,Segoe UI,sans-serif}
                header{background:#172033;color:white;padding:24px 5vw}
                header h1{margin:0 0 6px;font-size:25px}
                header p{margin:0;color:#c8d0df}
                main{max-width:1200px;margin:28px auto;padding:0 20px}
                .grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(180px,1fr));
                  gap:14px}
                .card{background:white;border:1px solid #e2e7ef;border-radius:12px;
                  padding:18px;box-shadow:0 2px 8px #1720330a}
                .metric{font-size:27px;font-weight:700;margin-top:8px}
                .muted{color:#647087;font-size:13px}
                h2{font-size:18px;margin:28px 0 12px}
                .status{font-weight:700}
                .ok{color:#16834a}.bad{color:#c13a3a}.warn{color:#a56b00}
                table{width:100%;border-collapse:collapse;background:white;
                  border-radius:12px;overflow:hidden}
                th,td{text-align:left;padding:12px;border-bottom:1px solid #edf0f5;
                  font-size:13px}
                th{background:#f8f9fc;color:#566176}
                .table-wrap{overflow-x:auto;border:1px solid #e2e7ef;border-radius:12px}
                button{border:0;background:#263b63;color:white;padding:9px 13px;
                  border-radius:8px;cursor:pointer}
                .bar{height:9px;background:#e9edf4;border-radius:8px;overflow:hidden}
                .bar span{display:block;height:100%;background:#3478d4}
                .trend-row{display:grid;grid-template-columns:100px 1fr 65px;
                  gap:10px;align-items:center;margin:12px 0;font-size:13px}
                footer{color:#788398;font-size:12px;margin:22px 0}
                @media(max-width:600px){header{padding:20px}main{padding:0 12px}
                  th,td{padding:9px}}
              </style>
            </head>
            <body>
              <header>
                <h1>Backup Operations</h1>
                <p>PostgreSQL backup health, execution history and notifications</p>
              </header>
              <main>
                <button onclick="loadDashboard()">Refresh dashboard</button>
                <p class="muted" id="updated">Loading metrics…</p>
                <section class="grid" id="metrics"></section>
                <h2>Backup execution trend (last 7 days)</h2>
                <section class="card" id="trend">Loading trend…</section>
                <h2>Recent backup runs</h2>
                <div class="table-wrap">
                  <table>
                    <thead><tr><th>ID</th><th>Status</th><th>File</th>
                      <th>Size</th><th>Duration</th><th>Created</th></tr></thead>
                    <tbody id="runs"><tr><td colspan="6">Loading…</td></tr></tbody>
                  </table>
                </div>
                <footer>Storage is calculated from completed backup catalog entries.
                  SMTP status indicates application-level send status, not confirmed
                  mailbox delivery. Refresh to retrieve the latest data.</footer>
              </main>
              <script>
                const fmtBytes=n=>{if(n==null)return "—";if(n===0)return "0 B";
                  const u=["B","KB","MB","GB","TB"];let i=0,v=n;
                  while(v>=1024&&i<u.length-1){v/=1024;i++}
                  return v.toFixed(1)+" "+u[i]};
                const fmtDuration=n=>n==null?"—":n+" sec";
                const esc=s=>String(s??"").replace(/[&<>"']/g,c=>({
                  "&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;","'":"&#39;"
                }[c]));
                async function get(path){
                  const r=await fetch(path,{headers:{"Accept":"application/json"}});
                  if(!r.ok)throw new Error("Request failed: "+r.status);
                  return r.json();
                }
                function metric(label,value,note=""){
                  return '<article class="card"><div class="muted">'+label+
                    '</div><div class="metric">'+value+'</div><div class="muted">'+
                    note+'</div></article>';
                }
                async function loadDashboard(){
                  try{
                    const [s,t,r]=await Promise.all([
                      get("/api/backup-dashboard/summary"),
                      get("/api/backup-dashboard/trend?days=7"),
                      get("/api/backup-dashboard/recent?limit=20")
                    ]);
                    const rate=Number(s.successRatePercent||0).toFixed(1)+"%";
                    document.getElementById("metrics").innerHTML=
                      metric("Total runs",s.totalRuns)+
                      metric("Completed",s.completedRuns,'<span class="ok">Successful backups</span>')+
                      metric("Failed",s.failedRuns,'<span class="bad">Requires investigation</span>')+
                      metric("Running",s.runningRuns)+
                      metric("Success rate",rate)+
                      metric("Recorded storage",fmtBytes(s.recordedStorageBytes))+
                      metric("Average duration",fmtDuration(s.averageDurationSeconds))+
                      metric("Pending notifications",s.pendingNotifications)+
                      metric("Sent notifications",s.sentNotifications)+
                      metric("Failed notifications",s.failedNotifications);
                    document.getElementById("updated").textContent=
                      "Last refreshed: "+new Date().toLocaleString()+
                      (s.latestSuccessfulBackupEpochMillis?
                        " · Last successful backup: "+
                        new Date(s.latestSuccessfulBackupEpochMillis).toLocaleString():
                        " · No successful backup recorded");
                    const max=Math.max(1,...t.map(x=>x.completedRuns+x.failedRuns));
                    document.getElementById("trend").innerHTML=t.length?t.map(x=>{
                      const total=x.completedRuns+x.failedRuns;
                      return '<div class="trend-row"><span>'+esc(x.day)+'</span>'+
                        '<div class="bar"><span style="width:'+(total/max*100)+
                        '%"></span></div><span>'+x.completedRuns+' ok / '+
                        x.failedRuns+' failed</span></div>';
                    }).join(""):'No backup runs in this period.';
                    document.getElementById("runs").innerHTML=r.length?r.map(x=>
                      '<tr><td>'+x.id+'</td><td class="status '+(
                        x.status==="COMPLETED"?"ok":x.status==="FAILED"?"bad":"warn")+
                        '">'+esc(x.status)+'</td><td>'+esc(x.fileName)+
                        '</td><td>'+fmtBytes(x.sizeBytes)+'</td><td>'+
                        fmtDuration(x.durationSeconds)+'</td><td>'+
                        (x.createdAt?new Date(x.createdAt).toLocaleString():"—")+
                        '</td></tr>').join("") :
                        '<tr><td colspan="6">No backup records found.</td></tr>';
                  }catch(e){
                    document.getElementById("updated").textContent=e.message+
                      ". Check authentication and database configuration.";
                  }
                }
                loadDashboard();
              </script>
            </body>
            </html>
            """;
}

/*
 * Setup and test:
 * 1. Run Programs 212-214 or apply their database schemas.
 * 2. Ensure sb_users contains a registered user and configure datasource.
 * 3. Start this Spring Boot application.
 * 4. Open http://localhost:8080/dashboard and authenticate when prompted.
 * 5. Inspect JSON endpoints directly:
 *      /api/backup-dashboard/summary
 *      /api/backup-dashboard/trend?days=14
 *      /api/backup-dashboard/recent?limit=20
 * 6. Insert test backup rows in a disposable database and refresh the page.
 *
 * Note: This is a single-file teaching example. The embedded HTML is suitable
 * for demonstrating data flow, but a production UI should use a dedicated
 * frontend, role-based access, pagination, accessibility testing, and
 * observability. All metrics are global across the backup catalog in this
 * version; tenant-level dashboard authorization is not implemented.
 */
