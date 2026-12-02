-- The accounts insert trigger copies this template only when a new account is created.
-- Preserve installations where an administrator has already customized the factory allocation.
INSERT INTO credit_stage_config(stage, points)
SELECT additions.stage, additions.points
FROM (VALUES ('INTERVIEW',1), ('LEARNING',2), ('VERIFICATION',2), ('JOB_ANALYSIS',1)) AS additions(stage,points)
WHERE (SELECT initial_points FROM credit_allocation_config WHERE id) = 50
  AND (SELECT jsonb_object_agg(stage,points) FROM credit_stage_config) = '{"DIAGNOSIS":10,"SKILLS":10}'::jsonb
ON CONFLICT (stage) DO NOTHING;
