use crate::Project;
use sha2::{Digest, Sha256};
use std::{
    path::{Path, PathBuf},
    process::Command,
    sync::Arc,
};
use uuid::Uuid;

pub struct SourceCheckout {
    pub root: PathBuf,
    pub commit: Option<String>,
    pub branch: Option<String>,
    repository: Option<PathBuf>,
    worktree: Option<PathBuf>,
    reference: Option<String>,
    owned_area: Option<PathBuf>,
    _lease: Option<std::fs::File>,
}
fn git(root: &Path, args: &[&str]) -> Result<String, String> {
    let mut command = Command::new("git");
    command
        .arg("-C")
        .arg(root)
        .args(args)
        .env("GIT_TERMINAL_PROMPT", "0")
        .env("GCM_INTERACTIVE", "Never");
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        command.creation_flags(0x08000000);
    }
    let output = command
        .output()
        .map_err(|e| format!("无法执行 Git，请先安装并配置认证: {e}"))?;
    if !output.status.success() {
        return Err(format!(
            "Git {} 失败: {}",
            args.first().unwrap_or(&""),
            String::from_utf8_lossy(&output.stderr).trim()
        ));
    }
    Ok(String::from_utf8_lossy(&output.stdout).trim().to_string())
}
impl SourceCheckout {
    pub fn prepare(
        project: &Project,
        area: &Path,
        log: &Arc<dyn Fn(String, &str) + Send + Sync>,
    ) -> Result<Self, String> {
        let root =
            dunce::canonicalize(&project.root).map_err(|e| format!("项目目录不可用: {e}"))?;
        if project.source_mode.is_empty() || project.source_mode == "local" {
            return Ok(Self {
                root,
                commit: None,
                branch: None,
                repository: None,
                worktree: None,
                reference: None,
                owned_area: None,
                _lease: None,
            });
        }
        if project.source_mode != "branch" {
            return Err("不支持的代码来源模式".into());
        }
        let remote = if project.git_remote.trim().is_empty() {
            "origin"
        } else {
            project.git_remote.trim()
        };
        if remote.starts_with('-')
            || !remote
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || "-_.".contains(c))
        {
            return Err("Git 远端请填写已配置的远端名称，例如 origin".into());
        }
        let branch = project.git_branch.trim();
        if branch.is_empty() {
            return Err("请填写指定分支".into());
        }
        git(
            &root,
            &["check-ref-format", &format!("refs/heads/{branch}")],
        )?;
        let repository = dunce::canonicalize(git(&root, &["rev-parse", "--show-toplevel"])?)
            .map_err(|e| e.to_string())?;
        let relative_root = root
            .strip_prefix(&repository)
            .map_err(|e| e.to_string())?
            .to_path_buf();
        git(&repository, &["remote", "get-url", remote])?;
        std::fs::create_dir_all(area).map_err(|e| e.to_string())?;
        let area = dunce::canonicalize(area).map_err(|e| e.to_string())?;
        if project.worktree_enabled {
            return Self::prepare_managed(
                project,
                &repository,
                &relative_root,
                &area,
                remote,
                branch,
                log,
            );
        }
        let unique = Uuid::new_v4().to_string();
        let reference = format!("refs/quick-deploy/{unique}");
        log(format!("获取 {remote}/{branch} 最新提交…"), "info");
        git(
            &repository,
            &[
                "fetch",
                "--no-tags",
                "--no-write-fetch-head",
                remote,
                &format!("+refs/heads/{branch}:{reference}"),
            ],
        )?;
        let commit = match git(
            &repository,
            &["rev-parse", "--verify", &format!("{reference}^{{commit}}")],
        ) {
            Ok(commit) => commit,
            Err(error) => {
                let _ = git(&repository, &["update-ref", "-d", &reference]);
                return Err(error);
            }
        };
        let worktree = area.join(unique);
        if let Err(error) = git(
            &repository,
            &[
                "worktree",
                "add",
                "--detach",
                worktree.to_str().ok_or("worktree 路径无效")?,
                &commit,
            ],
        ) {
            let _ = git(&repository, &["update-ref", "-d", &reference]);
            return Err(error);
        }
        let source_root = worktree.join(relative_root);
        log(
            format!(
                "使用 {remote}/{branch} · {commit}，独立目录 {}",
                source_root.display()
            ),
            "info",
        );
        Ok(Self {
            root: source_root,
            commit: Some(commit),
            branch: Some(format!("{remote}/{branch}")),
            repository: Some(repository),
            worktree: Some(worktree),
            reference: Some(reference),
            owned_area: Some(area),
            _lease: None,
        })
    }
    fn prepare_managed(
        project: &Project,
        repository: &Path,
        relative_root: &Path,
        area: &Path,
        remote: &str,
        branch: &str,
        log: &Arc<dyn Fn(String, &str) + Send + Sync>,
    ) -> Result<Self, String> {
        if area.starts_with(repository) || repository.starts_with(area) {
            return Err("工作树管理目录必须与项目仓库分开，不能相互嵌套".into());
        }
        let identity = format!("{}\n{}", repository.display(), project.id);
        let digest = format!("{:x}", Sha256::digest(identity.as_bytes()));
        let name = format!("project-{}", &digest[..20]);
        let lease = std::fs::OpenOptions::new()
            .create(true)
            .truncate(false)
            .read(true)
            .write(true)
            .open(area.join(format!("{name}.lock")))
            .map_err(|error| error.to_string())?;
        lease
            .try_lock()
            .map_err(|_| "该项目的工作树正在构建，请等待任务结束".to_string())?;
        let worktree = area.join(&name);
        let owner = area.join(format!("{name}.owner"));
        if worktree.exists() {
            if std::fs::read_to_string(&owner).ok().as_deref() != Some(identity.as_str())
                || !worktree.join(".git").is_file()
            {
                return Err("构建目录不是此项目的受管工作树，请在设置中更换工作目录".into());
            }
            let canonical = dunce::canonicalize(&worktree).map_err(|error| error.to_string())?;
            if canonical.parent() != Some(area) {
                return Err("工作树路径校验失败".into());
            }
            let expected_common = dunce::canonicalize(git(
                repository,
                &["rev-parse", "--path-format=absolute", "--git-common-dir"],
            )?)
            .map_err(|error| error.to_string())?;
            let actual_common = dunce::canonicalize(git(
                &worktree,
                &["rev-parse", "--path-format=absolute", "--git-common-dir"],
            )?)
            .map_err(|error| error.to_string())?;
            if actual_common != expected_common {
                return Err("工作树关联的仓库不匹配".into());
            }
            if !git(
                &worktree,
                &["status", "--porcelain", "--untracked-files=all"],
            )?
            .is_empty()
            {
                return Err(format!(
                    "构建工作树存在修改或未跟踪文件，已停止切换，请先检查：{}",
                    worktree.display()
                ));
            }
        }
        log(format!("获取 {remote}/{branch} 最新提交…"), "info");
        let reference = format!("refs/quick-deploy/{name}");
        git(
            repository,
            &[
                "fetch",
                "--no-tags",
                "--no-write-fetch-head",
                remote,
                &format!("+refs/heads/{branch}:{reference}"),
            ],
        )?;
        let commit = git(
            repository,
            &["rev-parse", "--verify", &format!("{reference}^{{commit}}")],
        )?;
        if worktree.exists() {
            set_source_readonly(&worktree, false)?;
            let switched = git(&worktree, &["checkout", "--detach", &commit]);
            if let Err(error) = switched {
                let _ = set_source_readonly(&worktree, true);
                return Err(error);
            }
        } else {
            git(
                repository,
                &[
                    "worktree",
                    "add",
                    "--detach",
                    worktree.to_str().ok_or("worktree 路径无效")?,
                    &commit,
                ],
            )?;
            std::fs::write(&owner, &identity).map_err(|error| error.to_string())?;
        }
        protect_worktree(repository, &worktree)?;
        let source_root = worktree.join(relative_root);
        if !source_root.is_dir() {
            return Err("所选分支不存在配置的项目子目录".into());
        }
        log(
            format!(
                "使用 {remote}/{branch} · {commit}，复用受管工作树 {}",
                source_root.display()
            ),
            "info",
        );
        Ok(Self {
            root: source_root,
            commit: Some(commit),
            branch: Some(format!("{remote}/{branch}")),
            repository: None,
            worktree: None,
            reference: None,
            owned_area: None,
            _lease: Some(lease),
        })
    }
    pub fn verify_protection(&self) -> Result<(), String> {
        if self._lease.is_none() {
            return Ok(());
        }
        if git(&self.root, &["rev-parse", "HEAD"])? != self.commit.as_deref().unwrap_or("")
            || git(&self.root, &["symbolic-ref", "-q", "HEAD"]).is_ok()
            || !git(
                &self.root,
                &["status", "--porcelain", "--untracked-files=all"],
            )?
            .is_empty()
        {
            return Err("受保护工作区的源码或提交位置发生变化，已拒绝发布。请检查构建脚本并恢复工作区；产物和缓存目录须加入项目 .gitignore".into());
        }
        Ok(())
    }
    // Failed checkouts are retained for diagnosis. Only this run's owned checkout is removed after success.
    pub fn finish(&self, log: &Arc<dyn Fn(String, &str) + Send + Sync>) {
        if let (Some(repository), Some(worktree)) = (&self.repository, &self.worktree) {
            let checked = dunce::canonicalize(worktree).ok();
            if checked.as_ref().and_then(|p| p.parent()) != self.owned_area.as_deref()
                || !worktree.join(".git").is_file()
            {
                log(
                    format!("保留 worktree，清理路径校验未通过：{}", worktree.display()),
                    "info",
                );
                return;
            }
            match git(
                repository,
                &[
                    "worktree",
                    "remove",
                    "--force",
                    worktree.to_str().unwrap_or(""),
                ],
            ) {
                Ok(_) => {
                    if let Some(reference) = &self.reference {
                        let _ = git(repository, &["update-ref", "-d", reference]);
                    }
                }
                Err(error) => log(
                    format!(
                        "制品已校验；保留本次 worktree {}：{error}",
                        worktree.display()
                    ),
                    "info",
                ),
            }
        }
    }
}

// Worktree-scoped config keeps the developer checkout's hooks and push URL intact.
// These guards prevent accidental edits/commits; a process with filesystem access can bypass Git hooks.
fn protect_worktree(repository: &Path, worktree: &Path) -> Result<(), String> {
    let enabled = git(
        repository,
        &["config", "--local", "--get", "extensions.worktreeConfig"],
    )
    .unwrap_or_default();
    if enabled != "true" {
        if !git(repository, &["config", "--local", "--get", "core.worktree"])
            .unwrap_or_default()
            .is_empty()
            || git(repository, &["config", "--local", "--get", "core.bare"]).unwrap_or_default()
                == "true"
        {
            return Err("此仓库使用特殊 Git 目录配置，暂不能安全启用独立工作区保护".into());
        }
        git(
            repository,
            &["config", "--local", "extensions.worktreeConfig", "true"],
        )?;
    }
    let git_dir = PathBuf::from(git(worktree, &["rev-parse", "--absolute-git-dir"])?);
    let hooks = git_dir.join("quick-deploy-hooks");
    std::fs::create_dir_all(&hooks).map_err(|e| e.to_string())?;
    for name in [
        "pre-commit",
        "prepare-commit-msg",
        "commit-msg",
        "pre-push",
        "pre-rebase",
        "pre-merge-commit",
        "pre-applypatch",
        "applypatch-msg",
    ] {
        let hook = hooks.join(name);
        std::fs::write(&hook, "#!/bin/sh\necho 'Shipyard: protected build workspace; commits, merges and pushes are disabled.' >&2\nexit 1\n").map_err(|e| e.to_string())?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            std::fs::set_permissions(&hook, std::fs::Permissions::from_mode(0o755))
                .map_err(|e| e.to_string())?;
        }
    }
    git(
        worktree,
        &[
            "config",
            "--worktree",
            "core.hooksPath",
            hooks.to_str().ok_or("保护路径无效")?,
        ],
    )?;
    git(
        worktree,
        &["config", "--worktree", "push.default", "nothing"],
    )?;
    for remote in git(repository, &["remote"])?.lines() {
        git(
            worktree,
            &[
                "config",
                "--worktree",
                &format!("remote.{remote}.pushurl"),
                "quick-deploy-protected://push-disabled",
            ],
        )?;
    }
    set_source_readonly(worktree, true)
}

fn set_source_readonly(worktree: &Path, readonly: bool) -> Result<(), String> {
    // Keep directories and ignored output/cache files writable. Never follow tracked symlinks.
    for name in git(worktree, &["ls-files", "-z"])?
        .split('\0')
        .filter(|name| !name.is_empty())
    {
        let path = worktree.join(name);
        let metadata = match std::fs::symlink_metadata(&path) {
            Ok(metadata) => metadata,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => continue,
            Err(error) => return Err(error.to_string()),
        };
        if !metadata.file_type().is_file() {
            continue;
        }
        let mut permissions = metadata.permissions();
        #[cfg(windows)]
        permissions.set_readonly(readonly);
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = permissions.mode();
            permissions.set_mode(if readonly {
                mode & !0o222
            } else {
                mode | 0o200
            });
        }
        std::fs::set_permissions(&path, permissions)
            .map_err(|error| format!("无法设置工作区源码保护 {}: {error}", path.display()))?;
    }
    Ok(())
}

pub fn remote_branches(root: &Path, remote: &str) -> Result<Vec<String>, String> {
    let remote = if remote.trim().is_empty() {
        "origin"
    } else {
        remote.trim()
    };
    if remote.starts_with('-')
        || !remote
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || "-_.".contains(c))
    {
        return Err("Git 远端名称无效".into());
    }
    git(root, &["remote", "get-url", remote])?;
    let output = git(root, &["ls-remote", "--heads", remote])?;
    let mut branches: Vec<String> = output
        .lines()
        .filter_map(|line| {
            line.split_once("\trefs/heads/")
                .map(|(_, branch)| branch.to_string())
        })
        .collect();
    branches.sort();
    branches.dedup();
    Ok(branches)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn run(root: &Path, args: &[&str]) {
        git(root, args).unwrap();
    }
    #[test]
    fn fetches_latest_branch_without_mutating_dirty_source() {
        let tmp = tempfile::tempdir().unwrap();
        let remote = tmp.path().join("remote");
        let local = tmp.path().join("local");
        std::fs::create_dir(&remote).unwrap();
        run(&remote, &["init", "-b", "main"]);
        run(&remote, &["config", "user.email", "test@example.invalid"]);
        run(&remote, &["config", "user.name", "test"]);
        std::fs::write(remote.join("version.txt"), "first").unwrap();
        run(&remote, &["add", "."]);
        run(&remote, &["commit", "-m", "first"]);
        run(
            tmp.path(),
            &["clone", remote.to_str().unwrap(), local.to_str().unwrap()],
        );
        std::fs::write(remote.join("version.txt"), "latest").unwrap();
        run(&remote, &["add", "."]);
        run(&remote, &["commit", "-m", "latest"]);
        std::fs::write(local.join("version.txt"), "dirty local").unwrap();
        let before = git(&local, &["status", "--porcelain"]).unwrap();
        let mut project = crate::tests::fixture_project(&local);
        project.source_mode = "branch".into();
        project.git_remote = "origin".into();
        project.git_branch = "main".into();
        let log: Arc<dyn Fn(String, &str) + Send + Sync> = Arc::new(|_, _| {});
        let checkout =
            SourceCheckout::prepare(&project, &tmp.path().join("worktrees"), &log).unwrap();
        assert_eq!(
            std::fs::read_to_string(checkout.root.join("version.txt")).unwrap(),
            "latest"
        );
        assert_eq!(git(&local, &["status", "--porcelain"]).unwrap(), before);
        assert_eq!(
            std::fs::read_to_string(local.join("version.txt")).unwrap(),
            "dirty local"
        );
        assert_eq!(
            checkout.commit.as_deref(),
            Some(git(&remote, &["rev-parse", "HEAD"]).unwrap().as_str())
        );
        checkout.finish(&log);
        assert!(!checkout.root.exists());
        let script=crate::ScriptPreset {id:"script".into(),name:"branch-build".into(),description:String::new(),file_path:None,
            command: format!("New-Item -ItemType Directory -Force (Split-Path -Parent $env:QD_OUTPUT_DIR) | Out-Null; Copy-Item -LiteralPath (Join-Path $env:QD_PROJECT_DIR 'version.txt') -Destination $env:QD_ARTIFACT_PATH; {}",crate::tests::receipt())};
        let artifact = crate::package_project(
            project.clone(),
            script,
            &tmp.path().join("artifacts"),
            log.clone(),
        )
        .unwrap();
        assert_eq!(
            std::fs::read_to_string(&artifact.artifact_path).unwrap(),
            "latest"
        );
        assert_eq!(artifact.git_branch.as_deref(), Some("origin/main"));
        assert_eq!(
            artifact.git_commit.as_deref(),
            Some(git(&remote, &["rev-parse", "HEAD"]).unwrap().as_str())
        );
        assert_eq!(
            std::fs::read_to_string(local.join("version.txt")).unwrap(),
            "dirty local"
        );
        assert_eq!(
            git(&local, &["diff", "--", "version.txt"])
                .unwrap()
                .contains("dirty local"),
            true
        );
        project.git_branch = "missing".into();
        assert!(SourceCheckout::prepare(&project, &tmp.path().join("worktrees"), &log).is_err());
        assert!(git(&local, &["diff", "--", "version.txt"])
            .unwrap()
            .contains("dirty local"));
    }
    fn managed_fixture() -> (tempfile::TempDir, PathBuf, crate::Project) {
        let tmp = tempfile::tempdir().unwrap();
        let remote = tmp.path().join("remote");
        let local = tmp.path().join("local");
        std::fs::create_dir(&remote).unwrap();
        run(&remote, &["init", "-b", "main"]);
        run(&remote, &["config", "user.email", "test@example.invalid"]);
        run(&remote, &["config", "user.name", "test"]);
        std::fs::write(remote.join("version.txt"), "first").unwrap();
        std::fs::write(remote.join(".gitignore"), "cache/\noutput/\n").unwrap();
        run(&remote, &["add", "."]);
        run(&remote, &["commit", "-m", "first"]);
        run(&remote, &["checkout", "-b", "release/test"]);
        std::fs::write(remote.join("version.txt"), "release").unwrap();
        run(&remote, &["commit", "-am", "release"]);
        run(&remote, &["checkout", "main"]);
        run(
            tmp.path(),
            &["clone", remote.to_str().unwrap(), local.to_str().unwrap()],
        );
        let mut project = crate::tests::fixture_project(&local);
        project.source_mode = "branch".into();
        project.worktree_enabled = true;
        project.git_remote = "origin".into();
        project.git_branch = "main".into();
        (tmp, remote, project)
    }
    #[test]
    fn managed_workspace_reuses_directory_fetches_latest_and_preserves_source_and_cache() {
        let (tmp, remote, mut project) = managed_fixture();
        let area = tmp.path().join("managed");
        let local = Path::new(&project.root);
        std::fs::write(local.join("version.txt"), "local dirty").unwrap();
        let branch_before = git(local, &["symbolic-ref", "HEAD"]).unwrap();
        let source_config_before = std::fs::read(local.join(".git/config")).unwrap();
        let log: Arc<dyn Fn(String, &str) + Send + Sync> = Arc::new(|_, _| {});
        let first = SourceCheckout::prepare(&project, &area, &log).unwrap();
        let fixed = first.root.clone();
        first.verify_protection().unwrap();
        assert!(SourceCheckout::prepare(&project, &area, &log)
            .unwrap_err_string()
            .contains("正在构建"));
        std::fs::create_dir(fixed.join("cache")).unwrap();
        std::fs::write(fixed.join("cache/deps"), "cached").unwrap();
        first.finish(&log);
        drop(first);
        assert!(fixed.exists());
        std::fs::write(remote.join("version.txt"), "latest").unwrap();
        run(&remote, &["commit", "-am", "latest"]);
        let latest = SourceCheckout::prepare(&project, &area, &log).unwrap();
        assert_eq!(latest.root, fixed);
        assert_eq!(
            std::fs::read_to_string(fixed.join("version.txt")).unwrap(),
            "latest"
        );
        assert_eq!(
            latest.commit.as_deref(),
            Some(git(&remote, &["rev-parse", "HEAD"]).unwrap().as_str())
        );
        drop(latest);
        project.git_branch = "release/test".into();
        let release = SourceCheckout::prepare(&project, &area, &log).unwrap();
        assert_eq!(release.root, fixed);
        assert_eq!(
            std::fs::read_to_string(fixed.join("version.txt")).unwrap(),
            "release"
        );
        assert_eq!(
            std::fs::read_to_string(fixed.join("cache/deps")).unwrap(),
            "cached"
        );
        assert_eq!(
            std::fs::read_to_string(local.join("version.txt")).unwrap(),
            "local dirty"
        );
        assert_eq!(
            git(local, &["symbolic-ref", "HEAD"]).unwrap(),
            branch_before
        );
        assert!(git(local, &["config", "--get", "core.hooksPath"]).is_err());
        assert_eq!(
            git(local, &["remote", "get-url", "--push", "origin"]).unwrap(),
            remote.to_string_lossy()
        );
        // The only shared config addition enables Git's documented per-worktree config.
        assert!(String::from_utf8(source_config_before)
            .unwrap()
            .contains("[remote \"origin\"]"));
        assert_eq!(
            remote_branches(local, "origin").unwrap(),
            vec!["main", "release/test"]
        );
        assert!(remote_branches(local, "--invalid").is_err());
    }
    trait CheckoutError {
        fn unwrap_err_string(self) -> String;
    }
    impl CheckoutError for Result<SourceCheckout, String> {
        fn unwrap_err_string(self) -> String {
            match self {
                Ok(_) => panic!("expected failure"),
                Err(error) => error,
            }
        }
    }
    #[test]
    fn managed_workspace_blocks_commits_pushes_and_modified_code() {
        let (tmp, remote, project) = managed_fixture();
        let area = tmp.path().join("managed");
        let log: Arc<dyn Fn(String, &str) + Send + Sync> = Arc::new(|_, _| {});
        let checkout = SourceCheckout::prepare(&project, &area, &log).unwrap();
        let root = checkout.root.clone();
        let head = git(&root, &["rev-parse", "HEAD"]).unwrap();
        let commit = git(
            &root,
            &[
                "-c",
                "user.name=test",
                "-c",
                "user.email=test@example.invalid",
                "commit",
                "--allow-empty",
                "--no-verify",
                "-m",
                "blocked",
            ],
        );
        assert!(commit.unwrap_err().contains("protected build workspace"));
        assert!(git(&root, &["push", "origin", "HEAD:refs/heads/forbidden"]).is_err());
        assert!(git(
            &root,
            &[
                "push",
                remote.to_str().unwrap(),
                "HEAD:refs/heads/forbidden"
            ]
        )
        .unwrap_err()
        .contains("protected build workspace"));
        assert_eq!(git(&root, &["rev-parse", "HEAD"]).unwrap(), head);
        assert!(std::fs::metadata(root.join("version.txt"))
            .unwrap()
            .permissions()
            .readonly());
        set_source_readonly(&root, false).unwrap(); // Emulate an external program deliberately removing the file guard.
        std::fs::write(root.join("version.txt"), "changed by build").unwrap();
        assert!(checkout
            .verify_protection()
            .unwrap_err()
            .contains("拒绝发布"));
        drop(checkout);
        assert!(SourceCheckout::prepare(&project, &area, &log)
            .unwrap_err_string()
            .contains("存在修改"));
        run(&root, &["restore", "version.txt"]);
        let clean = SourceCheckout::prepare(&project, &area, &log).unwrap();
        clean.verify_protection().unwrap();
    }
    #[test]
    fn project_identity_isolated_and_foreign_directory_rejected() {
        let (tmp, _, mut project) = managed_fixture();
        let area = tmp.path().join("managed");
        let log: Arc<dyn Fn(String, &str) + Send + Sync> = Arc::new(|_, _| {});
        let first = SourceCheckout::prepare(&project, &area, &log).unwrap();
        let root = first.root.clone();
        drop(first);
        let owner = area.join(format!(
            "{}.owner",
            root.file_name().unwrap().to_string_lossy()
        ));
        std::fs::write(owner, "foreign").unwrap();
        assert!(SourceCheckout::prepare(&project, &area, &log)
            .unwrap_err_string()
            .contains("不是此项目"));
        project.id = "another-project".into();
        let another = SourceCheckout::prepare(&project, &area, &log).unwrap();
        assert_ne!(root, another.root);
    }
    #[test]
    fn packaging_rejects_valid_artifact_if_script_modified_workspace_source() {
        let (tmp, _, project) = managed_fixture();
        let log: Arc<dyn Fn(String, &str) + Send + Sync> = Arc::new(|_, _| {});
        let script = crate::ScriptPreset { id: "script".into(), name: "dirty-build".into(), description: String::new(), file_path: None,
            command: format!("New-Item -ItemType Directory -Force $env:QD_ARTIFACT_DIR | Out-Null; [IO.File]::WriteAllText($env:QD_ARTIFACT_PATH,'artifact'); (Get-Item (Join-Path $env:QD_PROJECT_DIR 'version.txt')).IsReadOnly=$false; [IO.File]::WriteAllText((Join-Path $env:QD_PROJECT_DIR 'version.txt'),'changed'); {}", crate::tests::receipt()) };
        let result = crate::package_project(project, script, &tmp.path().join("artifacts"), log);
        assert!(result.unwrap_err().contains("拒绝发布"));
    }
}
