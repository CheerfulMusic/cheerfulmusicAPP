-- Run after V2 with distribution writes paused. The backfill can be rerun on the same data.
START TRANSACTION;

INSERT INTO distribution_order_channel (order_id, platform_id, progress)
SELECT o.id, channel_data.platform_id, channel_data.progress
FROM distribution_order o
CROSS JOIN JSON_TABLE(o.payload, '$.platforms[*]' COLUMNS (
    platform_id VARCHAR(32) PATH '$.id' ERROR ON EMPTY ERROR ON ERROR,
    progress VARCHAR(24) PATH '$.progress' ERROR ON EMPTY ERROR ON ERROR
)) AS channel_data
WHERE TRUE
ON DUPLICATE KEY UPDATE progress = channel_data.progress;

UPDATE distribution_order o
LEFT JOIN distribution_submission s ON s.order_id=o.id
    AND s.revision=(SELECT MAX(last_submission.revision) FROM distribution_submission last_submission
                    WHERE last_submission.order_id=o.id)
SET o.recording_title=JSON_UNQUOTE(JSON_EXTRACT(o.payload, '$.recording.title')),
    o.submitted_title=NULLIF(JSON_UNQUOTE(JSON_EXTRACT(s.payload, '$.draft.title')), 'null'),
    o.workbench_stage=CASE
        WHEN JSON_UNQUOTE(JSON_EXTRACT(o.payload, '$.review'))='DRAFT' THEN
            CASE WHEN JSON_UNQUOTE(JSON_EXTRACT(o.payload, '$.payment')) IN ('PAID', 'SIMULATED_PAID')
                 THEN 'PAID_DRAFT' END
        WHEN JSON_UNQUOTE(JSON_EXTRACT(o.payload, '$.payment')) NOT IN ('PAID','SIMULATED_PAID')
            THEN 'PAYMENT_HOLD'
        WHEN JSON_UNQUOTE(JSON_EXTRACT(o.payload, '$.review'))='APPROVED' AND EXISTS (
            SELECT 1 FROM distribution_order_channel c WHERE c.order_id=o.id AND c.progress='CHECKING'
        ) THEN 'TO_DELIVER'
        ELSE JSON_UNQUOTE(JSON_EXTRACT(o.payload, '$.review'))
    END;

COMMIT;
