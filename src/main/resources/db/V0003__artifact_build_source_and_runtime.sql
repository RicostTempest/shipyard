ALTER TABLE uploaded_file ADD COLUMN git_branch TEXT;
ALTER TABLE uploaded_file ADD COLUMN git_commit TEXT;
ALTER TABLE uploaded_file ADD COLUMN build_source TEXT;
ALTER TABLE deploy_config ADD COLUMN current_artifact_file_id INTEGER;
