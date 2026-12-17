-- 将旧版本的服务脚本元数据和执行台账迁入服务表。
-- 新安装和已提前手工迁移的库也可执行。
CREATE TABLE IF NOT EXISTS project_sql_script AS
SELECT id, config_id, file_name, sha256, size, create_time, update_time
FROM service_sql_script WHERE 0;

CREATE TABLE IF NOT EXISTS project_sql_execution AS
SELECT id, config_id, script_id, batch_id, target_key, connection_id, database_name,
       schema_name, script_hash, state, execution_id, error, started_at, finished_at,
       create_time, update_time
FROM service_sql_execution WHERE 0;

INSERT INTO service_sql_script (id, config_id, file_name, sha256, size, create_time, update_time)
SELECT id, config_id, file_name, sha256, size, create_time, update_time FROM project_sql_script;

INSERT INTO service_sql_execution (id, config_id, script_id, batch_id, target_key, connection_id,
    database_name, schema_name, script_hash, state, execution_id, error, started_at, finished_at,
    create_time, update_time)
SELECT id, config_id, script_id, batch_id, target_key, connection_id, database_name, schema_name,
       script_hash, state, execution_id, error, started_at, finished_at, create_time, update_time
FROM project_sql_execution;

DROP TABLE project_sql_execution;
DROP TABLE project_sql_script;
