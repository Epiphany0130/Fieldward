package com.fieldward.resume;

import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
interface ResumeOcrMapper {
    @Select("""
            SELECT account_id, sha256 FROM (
                SELECT file.account_id, file.sha256, COALESCE(result.available_at, MIN(file.created_at)) AS eligible_at FROM mentor_pdf_scans file
                LEFT JOIN mentor_document_ocr result ON result.account_id=file.account_id AND result.sha256=file.sha256
                WHERE result.account_id IS NULL OR (result.status IN ('PROCESSING','RETRY')
                    AND result.attempt < 3 AND result.available_at <= CURRENT_TIMESTAMP)
                GROUP BY file.account_id, file.sha256, result.available_at
                UNION
                SELECT account_id, sha256, available_at AS eligible_at FROM mentor_document_ocr
                WHERE status='PROCESSING' AND attempt=3 AND available_at <= CURRENT_TIMESTAMP
            ) candidates ORDER BY eligible_at, account_id, sha256 LIMIT 100 OFFSET #{offset}
            """)
    List<Candidate> candidates(int offset);

    @Update("""
            UPDATE mentor_document_ocr SET status='FAILED' WHERE account_id=#{accountId} AND sha256=#{sha256}
                AND status='PROCESSING' AND attempt=3 AND available_at <= CURRENT_TIMESTAMP
            """)
    int expire(Candidate candidate);

    @Select(value = """
            INSERT INTO mentor_document_ocr AS result (account_id, sha256, status, attempt, available_at, claim_token)
            SELECT #{accountId}, #{sha256}, 'PROCESSING', 1, CURRENT_TIMESTAMP + INTERVAL '3 minutes', gen_random_uuid()
            WHERE EXISTS (SELECT 1 FROM mentor_pdf_scans WHERE account_id=#{accountId} AND sha256=#{sha256})
            ON CONFLICT (account_id, sha256) DO UPDATE
                SET status='PROCESSING', attempt=result.attempt+1, available_at=EXCLUDED.available_at,
                    claim_token=EXCLUDED.claim_token
                WHERE result.status IN ('PROCESSING','RETRY') AND result.attempt < 3
                    AND result.available_at <= CURRENT_TIMESTAMP
            RETURNING account_id, sha256, attempt, claim_token::text AS claim_token
            """, affectData = true)
    Job claim(Candidate candidate);

    @Select("""
            SELECT file_bytes AS bytes FROM mentor_pdf_scans
            WHERE account_id = #{job.accountId} AND sha256 = #{job.sha256}
            LIMIT 1
            """)
    Input input(@Param("job") Job job);

    @Update("""
            UPDATE mentor_document_ocr SET body = #{text}, status = #{status},
                available_at = CURRENT_TIMESTAMP + INTERVAL '1 minute'
            WHERE account_id = #{job.accountId} AND sha256 = #{job.sha256}
                AND claim_token = CAST(#{job.claimToken} AS uuid) AND status = 'PROCESSING'
            """)
    void settle(@Param("job") Job job, @Param("status") String status, @Param("text") String text);

    record Candidate(long accountId, String sha256) {}
    record Job(long accountId, String sha256, int attempt, String claimToken) {}
    record Input(byte[] bytes) {}
}
