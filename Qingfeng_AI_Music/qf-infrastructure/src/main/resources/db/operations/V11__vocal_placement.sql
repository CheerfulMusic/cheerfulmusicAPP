-- Only register a draft. Existing front-end content remains until an explicit publication.
INSERT INTO ops_placement (placement_key, draft_payload)
VALUES ('discover.vocal', '{"enabled":true,"items":[]}');
