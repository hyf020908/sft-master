-- Apply after 001_concurrency.sql, once, with API writes and Workers stopped.
-- Endpoint ownership is host:port, independent of URL path, trailing slash or scheme.
-- Resolve all duplicates and invalid active configurations reported below before ALTERs.
CREATE TEMPORARY TABLE migration_managed_endpoints AS
SELECT id,base_url,
 LOWER(SUBSTRING_INDEX(SUBSTRING_INDEX(SUBSTRING_INDEX(SUBSTRING_INDEX(
 REGEXP_REPLACE(base_url,'^https?://','',1,0,'i'),'/',1),'?',1),'#',1),'@',-1)) AS authority
FROM (
 SELECT id,TRIM(JSON_UNQUOTE(JSON_EXTRACT(
 CASE WHEN JSON_VALID(config_json) THEN config_json ELSE '{}' END,'$.baseUrl'))) AS base_url
 FROM model_deployments WHERE backend_type <> 'EXTERNAL_OPENAI_COMPATIBLE'
) AS legacy_endpoints
WHERE base_url REGEXP '^https?://' AND base_url IS NOT NULL;

ALTER TABLE migration_managed_endpoints ADD COLUMN endpoint VARCHAR(512);
UPDATE migration_managed_endpoints SET endpoint=CONCAT(
 CASE WHEN LEFT(authority,1)='[' THEN CONCAT(SUBSTRING_INDEX(authority,']',1),']')
 ELSE TRIM(TRAILING '.' FROM SUBSTRING_INDEX(authority,':',1)) END,':',
 CASE WHEN authority REGEXP ':[0-9]+$' THEN CAST(SUBSTRING_INDEX(authority,':',-1) AS UNSIGNED)
 WHEN LOWER(base_url) LIKE 'https://%' THEN 443 ELSE 80 END);

SELECT e.endpoint,COUNT(*) AS active_count
FROM model_deployments d JOIN migration_managed_endpoints e ON e.id=d.id
WHERE d.status IN ('QUEUED','STARTING','RUNNING','STOPPING')
GROUP BY e.endpoint HAVING COUNT(*)>1;
SELECT d.id,d.deployment_name,d.config_json
FROM model_deployments d LEFT JOIN migration_managed_endpoints e ON e.id=d.id
WHERE d.backend_type <> 'EXTERNAL_OPENAI_COMPATIBLE'
 AND d.status IN ('QUEUED','STARTING','RUNNING','STOPPING') AND (e.id IS NULL OR e.authority='');

ALTER TABLE model_deployments ADD COLUMN managed_endpoint VARCHAR(512) NULL;
UPDATE model_deployments d JOIN migration_managed_endpoints e ON e.id=d.id SET d.managed_endpoint=e.endpoint;
ALTER TABLE model_deployments
 ADD COLUMN active_managed_endpoint VARCHAR(512) GENERATED ALWAYS AS
 (CASE WHEN backend_type <> 'EXTERNAL_OPENAI_COMPATIBLE' AND status IN ('QUEUED','STARTING','RUNNING','STOPPING') THEN managed_endpoint ELSE NULL END) STORED,
 ADD UNIQUE KEY uk_active_managed_endpoint(active_managed_endpoint);
DROP TEMPORARY TABLE migration_managed_endpoints;
