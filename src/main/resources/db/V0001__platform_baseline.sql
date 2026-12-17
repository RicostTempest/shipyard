-- 创建发布配置表
CREATE TABLE IF NOT EXISTS deploy_config (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    code TEXT,
    name TEXT NOT NULL,
    file_pattern TEXT NOT NULL,
    command TEXT NOT NULL,
    deploy_path TEXT NOT NULL,
    command_executor TEXT NOT NULL,
    working_directory TEXT,
    deploy_type TEXT NOT NULL,
    frontend_preserve_paths TEXT NOT NULL DEFAULT '["config.js"]',
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS uk_deploy_config_code ON deploy_config(code)
    WHERE code IS NOT NULL AND code <> '';

-- 发布项目与服务归属
CREATE TABLE IF NOT EXISTS deployment_project (
    id INTEGER PRIMARY KEY NOT NULL,
    code TEXT NOT NULL UNIQUE,
    name TEXT NOT NULL,
    create_time INTEGER NOT NULL,
    update_time INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS deployment_project_member (
    config_id INTEGER PRIMARY KEY NOT NULL REFERENCES deploy_config(id),
    project_id INTEGER NOT NULL REFERENCES deployment_project(id)
);

CREATE INDEX IF NOT EXISTS idx_deployment_project_member_project ON deployment_project_member(project_id);

-- 创建上传文件表
CREATE TABLE IF NOT EXISTS uploaded_file (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    name TEXT NOT NULL,
    size INTEGER NOT NULL,
    path TEXT NOT NULL,
    content_type TEXT,
    config_id INTEGER,
    upload_time TIMESTAMP NOT NULL,
    status TEXT NOT NULL,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL
);

-- 创建部署历史表
CREATE TABLE IF NOT EXISTS deploy_history (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    deploy_id TEXT NOT NULL UNIQUE,
    file_id INTEGER NOT NULL,
    config_id INTEGER NOT NULL,
    file_name TEXT,
    deploy_time TIMESTAMP NOT NULL,
    status TEXT NOT NULL,
    error_message TEXT,
    log_path TEXT,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL
);

-- 创建异步部署任务表
CREATE TABLE IF NOT EXISTS deployment_task (
    task_id TEXT PRIMARY KEY,
    file_id INTEGER NOT NULL,
    config_id INTEGER NOT NULL,
    file_name TEXT NOT NULL,
    state TEXT NOT NULL,
    progress INTEGER NOT NULL DEFAULT 0,
    message TEXT,
    error TEXT,
    deployment_id INTEGER,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    finish_time TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_deployment_task_update_time ON deployment_task(update_time);

-- Console relational persistence; SQLite 3.42, timestamps are epoch milliseconds (existing project convention).
-- Non-autoincrement snowflake IDs; flags are numeric; logical relations are indexed.

-- console_account
CREATE TABLE IF NOT EXISTS console_account (
    id INTEGER PRIMARY KEY NOT NULL,
    username TEXT NOT NULL,
    is_enabled INTEGER NOT NULL CHECK (is_enabled IN (0,1)),
    is_password_change_required INTEGER NOT NULL CHECK (is_password_change_required IN (0,1)),
    revision INTEGER NOT NULL CHECK (revision >= 0),
    password_salt TEXT NOT NULL,
    password_hash TEXT NOT NULL,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    UNIQUE (username)
);

-- console_login_token
CREATE TABLE IF NOT EXISTS console_login_token (
    id INTEGER PRIMARY KEY NOT NULL,
    token_digest TEXT NOT NULL,
    username TEXT NOT NULL,
    account_revision INTEGER NOT NULL CHECK (account_revision >= 0),
    expires_at INTEGER NOT NULL,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    UNIQUE (token_digest)
);

-- console_work_directory
CREATE TABLE IF NOT EXISTS console_work_directory (
    id INTEGER PRIMARY KEY NOT NULL,
    settings_code TEXT NOT NULL,
    java_root TEXT NOT NULL,
    python_root TEXT NOT NULL,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    UNIQUE (settings_code)
);

-- console_project_profile
CREATE TABLE IF NOT EXISTS console_project_profile (
    id INTEGER PRIMARY KEY NOT NULL,
    config_id INTEGER NOT NULL,
    runtime_type TEXT NOT NULL,
    script_name TEXT NOT NULL,
    health_url TEXT NOT NULL,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    UNIQUE (config_id)
);

-- console_project_parameter
CREATE TABLE IF NOT EXISTS console_project_parameter (
    id INTEGER PRIMARY KEY NOT NULL,
    config_id INTEGER NOT NULL,
    parameter_name TEXT NOT NULL,
    display_label TEXT NOT NULL,
    default_value TEXT,
    project_value TEXT,
    is_secret INTEGER NOT NULL CHECK (is_secret IN (0,1)),
    is_required INTEGER NOT NULL CHECK (is_required IN (0,1)),
    sort_order INTEGER NOT NULL CHECK (sort_order >= 0),
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    UNIQUE (config_id, parameter_name)
);

-- console_database_connection
CREATE TABLE IF NOT EXISTS console_database_connection (
    id INTEGER PRIMARY KEY NOT NULL,
    connection_code TEXT NOT NULL,
    connection_name TEXT NOT NULL,
    database_type TEXT NOT NULL CHECK (database_type IN ('MYSQL','ORACLE','POSTGRESQL')),
    host TEXT NOT NULL,
    port INTEGER NOT NULL CHECK (port BETWEEN 1 AND 65535),
    database_name TEXT NOT NULL,
    username TEXT NOT NULL,
    encrypted_password TEXT,
    ssl_mode TEXT,
    oracle_mode TEXT,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    UNIQUE (connection_code)
);

-- console_credential_key
CREATE TABLE IF NOT EXISTS console_credential_key (
    id INTEGER PRIMARY KEY NOT NULL,
    key_code TEXT NOT NULL,
    key_material TEXT NOT NULL,
    algorithm TEXT NOT NULL CHECK (algorithm = 'AES-256-GCM'),
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    UNIQUE (key_code)
);

-- console_runtime_binding
CREATE TABLE IF NOT EXISTS console_runtime_binding (
    id INTEGER PRIMARY KEY NOT NULL,
    config_id INTEGER NOT NULL,
    runtime_type TEXT,
    runtime_id TEXT,
    fingerprint TEXT,
    start_command TEXT,
    health_url TEXT,
    is_start_uncertain INTEGER NOT NULL CHECK (is_start_uncertain IN (0,1)),
    control_disabled_reason TEXT,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    UNIQUE (config_id)
);

-- console_platform_default
CREATE TABLE IF NOT EXISTS console_platform_default (
    id INTEGER PRIMARY KEY NOT NULL,
    settings_code TEXT NOT NULL,
    artifact_name TEXT NOT NULL,
    upload_directory TEXT NOT NULL,
    startup_script TEXT NOT NULL,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    UNIQUE (settings_code)
);

-- console_storage_migration
CREATE TABLE IF NOT EXISTS console_storage_migration (
    id INTEGER PRIMARY KEY NOT NULL,
    migration_code TEXT NOT NULL,
    source_fingerprint TEXT NOT NULL,
    source_file_count INTEGER NOT NULL CHECK (source_file_count >= 0),
    imported_row_count INTEGER NOT NULL CHECK (imported_row_count >= 0),
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    UNIQUE (migration_code)
);

CREATE INDEX IF NOT EXISTS idx_console_login_token_username ON console_login_token(username);

CREATE INDEX IF NOT EXISTS idx_console_login_token_expires ON console_login_token(expires_at);

CREATE INDEX IF NOT EXISTS idx_console_project_parameter_order ON console_project_parameter(config_id,sort_order,id);

CREATE INDEX IF NOT EXISTS idx_console_runtime_binding_instance ON console_runtime_binding(runtime_type,runtime_id);

-- Project SQL repository and release artifacts; SQLite 3.42.
CREATE TABLE IF NOT EXISTS service_sql_script (
 id INTEGER PRIMARY KEY, config_id INTEGER NOT NULL, file_name TEXT NOT NULL,
 sha256 TEXT NOT NULL, size INTEGER NOT NULL, create_time INTEGER, update_time INTEGER,
 FOREIGN KEY(config_id) REFERENCES deploy_config(id));
CREATE UNIQUE INDEX IF NOT EXISTS uk_service_sql_file ON service_sql_script(config_id,file_name);
CREATE TABLE IF NOT EXISTS service_sql_execution (
 id INTEGER PRIMARY KEY, config_id INTEGER NOT NULL, script_id INTEGER NOT NULL,
 batch_id TEXT NOT NULL, target_key TEXT NOT NULL, connection_id TEXT NOT NULL,
 database_name TEXT, schema_name TEXT, script_hash TEXT NOT NULL,
 state TEXT NOT NULL, execution_id TEXT, error TEXT, started_at INTEGER, finished_at INTEGER,
 create_time INTEGER, update_time INTEGER,
 FOREIGN KEY(config_id) REFERENCES deploy_config(id), FOREIGN KEY(script_id) REFERENCES service_sql_script(id));
CREATE INDEX IF NOT EXISTS idx_service_sql_target ON service_sql_execution(config_id,target_key,script_id,id);
CREATE INDEX IF NOT EXISTS idx_service_sql_batch ON service_sql_execution(config_id,batch_id,id);

-- 服务 SQL 仓库在当前平台保存的目标。MySQL 用 schema_name 表示目标数据库。
CREATE TABLE IF NOT EXISTS service_sql_schema_binding (
    id INTEGER PRIMARY KEY NOT NULL,
    config_id INTEGER NOT NULL,
    connection_id TEXT NOT NULL,
    database_name TEXT NOT NULL DEFAULT '',
    schema_name TEXT NOT NULL CHECK (length(schema_name) BETWEEN 1 AND 256),
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_service_sql_schema_binding_target
    ON service_sql_schema_binding(config_id,connection_id,database_name,schema_name);
CREATE INDEX IF NOT EXISTS idx_service_sql_schema_binding_connection
    ON service_sql_schema_binding(connection_id);
CREATE TABLE IF NOT EXISTS project_release (
 id INTEGER PRIMARY KEY, config_id INTEGER NOT NULL, version TEXT NOT NULL,
 file_name TEXT NOT NULL, sha256 TEXT NOT NULL, size INTEGER NOT NULL,
 create_time INTEGER, update_time INTEGER, FOREIGN KEY(config_id) REFERENCES deploy_config(id));
CREATE UNIQUE INDEX IF NOT EXISTS uk_project_release_version ON project_release(config_id,version);
CREATE UNIQUE INDEX IF NOT EXISTS uk_project_release_file ON project_release(config_id,file_name);
