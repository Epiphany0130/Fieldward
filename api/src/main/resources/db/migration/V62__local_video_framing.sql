ALTER TABLE realtime_sessions ADD COLUMN local_video_framing text CHECK (
    local_video_framing IS NULL OR
    (local_synthetic AND purpose IN ('DIAGNOSIS','INTERVIEW') AND mode='VIDEO'
     AND local_video_framing IN ('UNASSESSED','FRAMED','EDGE','TILTED'))
), ADD COLUMN local_interview_lighting text CHECK (
    local_interview_lighting IS NULL OR
    (local_synthetic AND purpose='INTERVIEW' AND mode='VIDEO'
     AND local_interview_lighting IN ('DARK','BRIGHT','BACKLIT','EVEN'))
);

-- Preserve normalized inputs for old completed reports and mark only unfinished diagnoses as unassessed.
UPDATE realtime_sessions s SET local_video_framing='UNASSESSED'
WHERE s.local_diagnosis_lighting IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM diagnosis_reports r WHERE r.session_id=s.id);
