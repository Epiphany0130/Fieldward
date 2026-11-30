package com.fieldward.mentor;

import java.time.OffsetDateTime;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface MentorConversationMapper {
    @Insert("""
            INSERT INTO mentor_main_conversations (account_id, first_resume_version)
            VALUES (#{accountId}, CASE WHEN #{firstVersion} = 1 THEN 1 ELSE NULL END)
            ON CONFLICT (account_id) DO NOTHING
            """)
    void createMain(@Param("accountId") long accountId, @Param("firstVersion") long firstVersion);

    @Select("""
            SELECT CAST(conversation.id AS text) AS conversation_id, conversation.created_at,
                   latest.version AS latest_resume_version,
                   COALESCE(latest.content -> 'profile' ->> 'name', upload.file_name) AS resume_name,
                   conversation.career_onboarding_required
            FROM mentor_main_conversations conversation
            LEFT JOIN LATERAL (
                SELECT version, content, upload_request_id FROM resume_versions
                WHERE account_id = conversation.account_id
                ORDER BY version DESC LIMIT 1
            ) latest ON TRUE
            LEFT JOIN resume_uploads upload ON upload.account_id = conversation.account_id
                                           AND upload.request_id = latest.upload_request_id
            WHERE conversation.account_id = #{accountId}
            """)
    Workspace findWorkspace(long accountId);

    record Workspace(String conversationId, OffsetDateTime createdAt, Long latestResumeVersion, String resumeName,
                     boolean careerOnboardingRequired) {}
}
