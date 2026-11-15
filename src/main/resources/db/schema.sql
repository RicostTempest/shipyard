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
