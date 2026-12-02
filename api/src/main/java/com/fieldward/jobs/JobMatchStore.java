package com.fieldward.jobs;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@Repository
class JobMatchStore {
    private final JdbcTemplate db;
    private final JsonMapper json;
    private final JobMatchService service;
    private static final JobMatchService.Match EMPTY = new JobMatchService.Match(null, List.of(), List.of(), List.of());
    private final TransactionTemplate readSnapshot;

    JobMatchStore(JdbcTemplate db, JsonMapper json, JobMatchService service) {
        this.db = db;
        this.json = json;
        this.service = service;
        this.readSnapshot = new TransactionTemplate(new JdbcTransactionManager(java.util.Objects.requireNonNull(db.getDataSource())));
        readSnapshot.setReadOnly(true);
        readSnapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }
    void saveRequirements(long version, List<JobMatchService.Requirement> requirements) {
        db.update("""
            INSERT INTO job_requirement_snapshots(job_version_id,status,requirements,updated_at) VALUES (?,'READY',CAST(? AS jsonb),now())
            ON CONFLICT(job_version_id) DO UPDATE SET status='READY',requirements=EXCLUDED.requirements,lease_until=NULL,updated_at=now()
            """, version, json.writeValueAsString(requirements));
    }
    View match(long account, long version) {
        return matches(account, List.of(version)).get(version);
    }

    Map<Long, View> matches(long account, List<Long> versions) {
        if (versions.isEmpty()) return Map.of();
        boolean diagnosed = Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM diagnosis_reports WHERE account_id=?)", Boolean.class, account));
        if (!diagnosed) return hidden(versions);

        Long[] ids = versions.toArray(Long[]::new);
        db.update("""
                INSERT INTO job_requirement_snapshots(job_version_id,status)
                SELECT v.id,'PENDING' FROM job_versions v WHERE v.id=ANY(?::bigint[])
                  AND NOT EXISTS (SELECT 1 FROM job_requirement_snapshots s WHERE s.job_version_id=v.id)
                ORDER BY v.id ON CONFLICT DO NOTHING
                """, (Object) ids);
        expireExhausted();
        return readSnapshot.execute(tx -> readMatches(account, ids, versions));
    }

    private Map<Long, View> hidden(List<Long> versions) {
        var views = new LinkedHashMap<Long, View>();
        for (long version : versions) views.put(version, new View("DIAGNOSIS_REQUIRED", version, 0, null, EMPTY));
        return views;
    }

    private Map<Long, View> readMatches(long account, Long[] ids, List<Long> versions) {
        var snapshots = db.query("""
                SELECT s.job_version_id,s.status,s.requirements::text,s.updated_at,v.requirements
                FROM job_requirement_snapshots s JOIN job_versions v ON v.id=s.job_version_id
                WHERE s.job_version_id=ANY(?::bigint[])
                  AND EXISTS (SELECT 1 FROM diagnosis_reports WHERE account_id=?)
                """, (r,n) -> new Snapshot(r.getLong(1), r.getString(2), r.getString(3),
                        r.getObject(4,OffsetDateTime.class), r.getString(5)), ids, account);
        if (snapshots.isEmpty()) return hidden(versions);
        var evidence = db.query("""
                SELECT id,capability_id,source_type,source_id,outcome FROM capability_evidence WHERE account_id=? ORDER BY id
                """, (r,n) -> new JobMatchService.Evidence(r.getLong(1),r.getString(2),r.getString(3),
                        r.getString(4),r.getString(5)), account);
        String digest;
        try { digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(evidence))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        long evidenceVersion = evidence.isEmpty() ? 0 : evidence.getLast().id();
        boolean hasReady = snapshots.stream().anyMatch(s -> s.status().equals("READY"));
        var latest = hasReady ? service.latestEvidence(evidence) : Map.<String, JobMatchService.Evidence>of();
        Set<String> capabilities = hasReady ? catalog().keySet() : Set.of();
        var views = new LinkedHashMap<Long, View>();
        for (Snapshot snapshot : snapshots) {
            views.put(snapshot.version(), toView(snapshot, evidenceVersion, digest, latest, capabilities));
        }
        return views;
    }

    private View toView(Snapshot snapshot, long evidenceVersion, String digest,
                        Map<String, JobMatchService.Evidence> latest, Set<String> capabilities) {
        String status = snapshot.status();
        var result = EMPTY;
        if (status.equals("READY")) {
            List<JobMatchService.Requirement> requirements;
            try {
                requirements = JobRequirementExtractor.validate(snapshot.originalText(),
                        List.of(json.readValue(snapshot.requirements(), JobMatchService.Requirement[].class)), capabilities);
            } catch (RuntimeException invalid) {
                return new View("UNVERIFIED", snapshot.version(), evidenceVersion, snapshot.updatedAt(), EMPTY, digest);
            }
            var match = service.calculate(requirements, latest);
            result = new JobMatchService.Match(null, match.matched(), match.pending(), match.missing());
            status = "ESTIMATE";
        }
        return new View(status, snapshot.version(), evidenceVersion, snapshot.updatedAt(), result, digest);
    }

    void enqueue(long version) {
        db.update("INSERT INTO job_requirement_snapshots(job_version_id,status) VALUES (?,'PENDING') ON CONFLICT DO NOTHING",version);
    }
    void expireExhausted() {
        db.update("UPDATE job_requirement_snapshots SET status='FAILED',lease_until=NULL,lease_token=NULL,updated_at=now() WHERE status='PROCESSING' AND attempts>=3 AND lease_until<now()");
    }
    Claim claim() {
        expireExhausted();
        var token = java.util.UUID.randomUUID();
        var rows = db.query("""
            UPDATE job_requirement_snapshots SET status='PROCESSING',lease_token=?,lease_until=now()+interval '2 minutes',attempts=attempts+1,updated_at=now()
            WHERE job_version_id=(SELECT job_version_id FROM job_requirement_snapshots
              WHERE attempts < 3 AND (status='PENDING' OR (status IN ('FAILED','PROCESSING') AND lease_until < now()))
              AND EXISTS (SELECT 1 FROM job_versions v JOIN jobs j ON j.id=v.job_id JOIN job_sources s ON s.id=j.source_id
                WHERE v.id=job_version_id AND j.status='ACTIVE' AND s.authorized
                  AND v.id=(SELECT max(v2.id) FROM job_versions v2 WHERE v2.job_id=j.id))
              ORDER BY updated_at FOR UPDATE SKIP LOCKED LIMIT 1)
            RETURNING job_version_id
            """, (r,n)->r.getLong(1),token);
        return rows.isEmpty() ? null : new Claim(rows.getFirst(),token);
    }
    void fail(Claim claim) {
        db.update("UPDATE job_requirement_snapshots SET status='FAILED',lease_until=now()+interval '1 minute',lease_token=NULL,updated_at=now() WHERE job_version_id=? AND lease_token=? AND lease_until>now()",claim.version(),claim.token());
    }
    void complete(Claim claim, List<JobMatchService.Requirement> requirements) {
        db.update("UPDATE job_requirement_snapshots SET status='READY',requirements=CAST(? AS jsonb),lease_until=NULL,lease_token=NULL,updated_at=now() WHERE job_version_id=? AND lease_token=? AND lease_until>now() AND EXISTS (SELECT 1 FROM job_versions v JOIN jobs j ON j.id=v.job_id JOIN job_sources s ON s.id=j.source_id WHERE v.id=job_version_id AND j.status='ACTIVE' AND s.authorized AND v.id=(SELECT max(v2.id) FROM job_versions v2 WHERE v2.job_id=j.id))",json.writeValueAsString(requirements),claim.version(),claim.token());
    }
    String text(long version) { return db.queryForObject("SELECT requirements FROM job_versions WHERE id=?", String.class,version); }
    java.util.Map<String,String> catalog() {
        var result = new java.util.LinkedHashMap<String,String>();
        db.query("SELECT id,title FROM career_capabilities ORDER BY id", (org.springframework.jdbc.core.RowCallbackHandler) r -> result.put(r.getString(1),r.getString(2)));
        return result;
    }
    boolean permitted(Claim claim, List<JobSource> sources) {
        return db.query("SELECT j.source_id,v.source_url FROM job_versions v JOIN jobs j ON j.id=v.job_id JOIN job_sources s ON s.id=j.source_id WHERE v.id=? AND j.status='ACTIVE' AND s.authorized AND v.id=(SELECT max(v2.id) FROM job_versions v2 WHERE v2.job_id=j.id)",
            (r,n)-> { String id=r.getString(1), url=r.getString(2); return sources.stream().anyMatch(source -> source.id().equals(id) && JobSourcePolicy.permits(source,url)); },claim.version()).stream().findFirst().orElse(false);
    }
    record Claim(long version, java.util.UUID token) {}
    private record Snapshot(long version,String status,String requirements,OffsetDateTime updatedAt,String originalText) {}
    record View(String status,long jobVersion,long evidenceVersion,OffsetDateTime updatedAt,JobMatchService.Match result,String evidenceDigest) {
        View(String status,long jobVersion,long evidenceVersion,OffsetDateTime updatedAt,JobMatchService.Match result) { this(status,jobVersion,evidenceVersion,updatedAt,result,null); }
    }
}
