package com.fieldward.jobs;

import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Resolves an authorized source and keeps an already chosen job version stable. */
@Service
public class InterviewJobContext {
    private final JdbcTemplate db;
    private final List<JobSource> sources;
    InterviewJobContext(JdbcTemplate db,List<JobSource> sources) { this.db=db; this.sources=sources; }
    public record Job(long version, String title, String requirements) {}
    public Job get(long version, boolean requireCurrent) {
        var rows=db.query("""
            SELECT v.id,v.title,v.requirements,j.source_id,v.source_url
            FROM job_versions v JOIN jobs j ON j.id=v.job_id JOIN job_sources s ON s.id=j.source_id
            WHERE v.id=? AND (j.status='ACTIVE' OR (?=false AND j.status='SOURCE_CLOSED')) AND s.authorized
              AND (?=false OR v.id=(SELECT max(v2.id) FROM job_versions v2 WHERE v2.job_id=j.id))
            """,(r,n)->new Object[]{r.getLong(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5)},version,requireCurrent,requireCurrent);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"岗位不可用");
        var row=rows.getFirst();
        if (sources.stream().noneMatch(source -> source.id().equals(row[3]) && JobSourcePolicy.permits(source,(String)row[4])))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"岗位不可用");
        return new Job((long)row[0],(String)row[1],(String)row[2]);
    }
}
