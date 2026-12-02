package com.fieldward.jobs;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class JobMapper {
    private final JdbcTemplate db;
    JobMapper(JdbcTemplate db) { this.db = db; }

    void revokeAllSources() { db.update("UPDATE job_sources SET authorized=false"); }
    void register(String id, boolean authorized) {
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES (?,?,?) ON CONFLICT(id) DO UPDATE SET authorized=EXCLUDED.authorized", id, id, authorized);
    }
    void setTimeout(long milliseconds) {
        String value = milliseconds + "ms";
        db.queryForObject("SELECT set_config('lock_timeout', ?, true)", String.class, value);
        db.queryForObject("SELECT set_config('statement_timeout', ?, true)", String.class, value);
    }
    SyncPosition position(String sourceId, boolean lock) {
        var rows = db.query("SELECT cursor, sync_generation FROM job_sources WHERE id=? AND authorized=true" + (lock ? " FOR UPDATE" : ""),
            (rs, n) -> new SyncPosition(rs.getString(1), rs.getLong(2)), sourceId);
        if (rows.isEmpty()) throw new IllegalArgumentException("Unknown job source");
        return rows.getFirst();
    }
    record SyncPosition(String cursor, long generation) {}
    String lockCursor(String sourceId) {
        var rows = db.query("SELECT cursor FROM job_sources WHERE id=? AND authorized=true FOR UPDATE", (rs, n) -> new Cursor(rs.getString(1)), sourceId);
        if (rows.isEmpty()) throw new IllegalArgumentException("Unknown job source");
        return rows.getFirst().value();
    }
    void save(String sourceId, JobSource.SourceJob job) {
        saveBatch(sourceId,List.of(job));
    }
    /** The sync transaction holds the source generation lock. Keys are unique within this batch. */
    void saveBatch(String sourceId, List<JobSource.SourceJob> jobs) {
        if (jobs.isEmpty()) return;
        String[] keys = jobs.stream().map(JobSource.SourceJob::sourceJobId).toArray(String[]::new);
        String[] states = jobs.stream().map(job -> job.active() ? "ACTIVE" : "SOURCE_CLOSED").toArray(String[]::new);
        db.update("""
                INSERT INTO jobs(source_id,source_job_id,status,needs_verification)
                SELECT ?, feed.key, feed.state, false FROM unnest(?::text[],?::text[]) feed(key,state)
                WHERE NOT EXISTS (SELECT 1 FROM jobs j WHERE j.source_id=? AND j.source_job_id=feed.key)
                ON CONFLICT (source_id,source_job_id) DO NOTHING
                """,sourceId,keys,states,sourceId);
        db.update("""
                UPDATE jobs j SET needs_verification=false,
                    status=CASE WHEN j.status='REMOVED' THEN j.status ELSE feed.state END
                FROM unnest(?::text[],?::text[]) feed(key,state)
                WHERE j.source_id=? AND j.source_job_id=feed.key
                    AND (j.needs_verification OR (j.status<>'REMOVED' AND j.status<>feed.state))
                """,keys,states,sourceId);
        db.update("""
                WITH compared AS (
                    SELECT j.id AS job_id, latest.id AS version_id, feed.title, feed.requirements, feed.url,
                        (latest.title, latest.requirements, latest.source_url)
                            IS DISTINCT FROM (feed.title, feed.requirements, feed.url) AS changed
                    FROM unnest(?::text[],?::text[],?::text[],?::text[]) feed(key,title,requirements,url)
                    JOIN jobs j ON j.source_id=? AND j.source_job_id=feed.key
                    LEFT JOIN LATERAL (
                        SELECT id,title,requirements,source_url FROM job_versions
                        WHERE job_id=j.id ORDER BY id DESC LIMIT 1
                    ) latest ON true
                ), added AS (
                    INSERT INTO job_versions(job_id,title,requirements,source_url)
                    SELECT job_id,title,requirements,url FROM compared WHERE changed
                )
                UPDATE job_versions v SET verified_at=now()
                FROM compared c WHERE NOT c.changed AND v.id=c.version_id AND v.verified_at<>now()
                """,keys,jobs.stream().map(JobSource.SourceJob::title).toArray(String[]::new),
                jobs.stream().map(JobSource.SourceJob::requirements).toArray(String[]::new),
                jobs.stream().map(JobSource.SourceJob::sourceUrl).toArray(String[]::new),sourceId);
    }
    void markUnseen(String sourceId, String[] seen) {
        db.update("""
                UPDATE jobs SET needs_verification=true WHERE source_id=? AND status='ACTIVE'
                    AND NOT needs_verification AND NOT (source_job_id=ANY(?::text[]))
                """,sourceId,seen);
    }
    void closeMissing(String sourceId, String[] seen) {
        db.update("""
                UPDATE jobs SET status='SOURCE_CLOSED' WHERE source_id=? AND status='ACTIVE'
                    AND NOT (source_job_id=ANY(?::text[]))
                """,sourceId,seen);
    }
    void advance(String sourceId, String cursor) {
        db.update("UPDATE job_sources SET cursor=?, last_verified_at=now(), sync_generation=sync_generation+1 WHERE id=?", cursor, sourceId);
    }
    int remove(long id) { return db.update("UPDATE jobs SET status='REMOVED' WHERE id=?", id); }
    List<JobView> list() {
        return db.query("""
          SELECT j.id,j.source_id,j.source_job_id,j.status,v.title,v.requirements,v.source_url,v.verified_at,(j.needs_verification OR v.verified_at < now() - interval '2 hours')
          FROM jobs j JOIN LATERAL (SELECT * FROM job_versions WHERE job_id=j.id ORDER BY id DESC LIMIT 1) v ON true
          ORDER BY j.id DESC
          """, (rs, n) -> new JobView(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getObject(8, java.time.OffsetDateTime.class), rs.getBoolean(9)));
    }
    List<JobView> listActive() {
        return db.query("""
          SELECT j.id,j.source_id,j.source_job_id,j.status,v.title,v.requirements,v.source_url,v.verified_at,(j.needs_verification OR v.verified_at < now() - interval '2 hours')
          FROM jobs j JOIN LATERAL (SELECT * FROM job_versions WHERE job_id=j.id ORDER BY id DESC LIMIT 1) v ON true
          WHERE j.status='ACTIVE' AND EXISTS (SELECT 1 FROM job_sources s WHERE s.id=j.source_id AND s.authorized) ORDER BY j.id DESC
          """, (rs, n) -> new JobView(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getObject(8, java.time.OffsetDateTime.class), rs.getBoolean(9)));
    }
    List<JobView> listTrackedClosed(long account) {
        return db.query("""
          SELECT j.id,j.source_id,j.source_job_id,j.status,v.title,v.requirements,v.source_url,v.verified_at,true
          FROM job_applications a JOIN jobs j ON j.id=a.job_id
          JOIN job_sources s ON s.id=j.source_id AND s.authorized
          JOIN LATERAL (SELECT * FROM job_versions WHERE job_id=j.id ORDER BY id DESC LIMIT 1) v ON true
          WHERE a.account_id=? AND j.status='SOURCE_CLOSED' ORDER BY a.updated_at DESC
          """, (rs,n) -> new JobView(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getString(6),rs.getString(7),rs.getObject(8,java.time.OffsetDateTime.class),rs.getBoolean(9)),account);
    }
    List<VersionedJob> listActiveVersioned() {
        return db.query("""
          SELECT j.id,j.source_id,j.source_job_id,j.status,v.title,v.requirements,v.source_url,v.verified_at,v.id,(j.needs_verification OR v.verified_at < now() - interval '2 hours')
          FROM jobs j JOIN LATERAL (SELECT * FROM job_versions WHERE job_id=j.id ORDER BY id DESC LIMIT 1) v ON true
          WHERE j.status='ACTIVE' AND EXISTS (SELECT 1 FROM job_sources s WHERE s.id=j.source_id AND s.authorized) ORDER BY j.id DESC
          """, (rs,n) -> new VersionedJob(new JobView(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getString(6),rs.getString(7),rs.getObject(8,java.time.OffsetDateTime.class),rs.getBoolean(10)),rs.getLong(9)));
    }
    record VersionedJob(JobView job,long version) {}
    record Cursor(String value) {}
    record JobView(long id, String sourceId, String sourceJobId, String status, String title, String requirements, String sourceUrl, java.time.OffsetDateTime verifiedAt, boolean needsVerification) {
        JobView(long id, String sourceId, String sourceJobId, String status, String title, String requirements, String sourceUrl, java.time.OffsetDateTime verifiedAt) {
            this(id, sourceId, sourceJobId, status, title, requirements, sourceUrl, verifiedAt, true);
        }
    }
}
