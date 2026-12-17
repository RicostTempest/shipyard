//! @author xiesong
//! @date 2026-11-22
//! @description Per-user installation identity and protected release-center credentials.
use super::*;
use std::io::{Error, ErrorKind};

pub(super) struct CredentialStore(PathBuf);

impl CredentialStore {
    pub(super) fn new(directory: PathBuf) -> Self {
        Self(directory)
    }

    pub(super) async fn lock(&self) -> Result<File, String> {
        let directory = self.0.clone();
        tokio::task::spawn_blocking(move || {
            fs::create_dir_all(&directory)?;
            let file = fs::OpenOptions::new()
                .read(true)
                .write(true)
                .create(true)
                .truncate(false)
                .open(directory.join("credentials.lock"))?;
            file.lock()?;
            Ok::<_, Error>(file)
        })
        .await
        .map_err(|error| format!("等待工作台凭据锁失败: {error}"))?
        .map_err(|error| format!("获取工作台凭据锁失败: {error}"))
    }

    pub(super) fn installation_id(&self) -> Result<Uuid, String> {
        let path = self.0.join("installation-id");
        match fs::read_to_string(&path) {
            Ok(value) => return Uuid::parse_str(&value).map_err(|_| "工作台安装标识无效".into()),
            Err(error) if error.kind() == ErrorKind::NotFound => {}
            Err(error) => return Err(format!("读取工作台安装标识失败: {error}")),
        }
        let id = Uuid::new_v4();
        let file = self.temporary(id.to_string().as_bytes())?;
        match file.persist_noclobber(&path) {
            Ok(_) => Ok(id),
            Err(error) if error.error.kind() == ErrorKind::AlreadyExists => self.installation_id(),
            Err(error) => Err(format!("保存工作台安装标识失败: {}", error.error)),
        }
    }

    pub(super) fn token(&self, center: &str) -> Result<Option<String>, String> {
        let encrypted = match fs::read(self.token_path(center)) {
            Ok(value) => value,
            Err(error) if error.kind() == ErrorKind::NotFound => return Ok(None),
            Err(error) => return Err(format!("读取本机工作台令牌失败: {error}")),
        };
        protect(&encrypted, center, false)
            .and_then(|bytes| String::from_utf8(bytes).map_err(Error::other))
            .map(Some)
            .map_err(|_| "本机工作台令牌无法解密，请重新登录发布中心".into())
    }

    pub(super) fn save(&self, center: &str, token: &str) -> Result<(), String> {
        let encrypted = protect(token.as_bytes(), center, true)
            .map_err(|error| format!("加密本机工作台令牌失败: {error}"))?;
        self.temporary(&encrypted)?
            .persist(self.token_path(center))
            .map_err(|error| format!("保存本机工作台令牌失败: {}", error.error))?;
        Ok(())
    }

    pub(super) fn remove(&self, center: &str) -> Result<(), String> {
        match fs::remove_file(self.token_path(center)) {
            Ok(()) => Ok(()),
            Err(error) if error.kind() == ErrorKind::NotFound => Ok(()),
            Err(error) => Err(format!("清除本机工作台令牌失败: {error}")),
        }
    }

    fn token_path(&self, center: &str) -> PathBuf {
        self.0
            .join(format!("{:x}.token", Sha256::digest(center.as_bytes())))
    }

    fn temporary(&self, bytes: &[u8]) -> Result<tempfile::NamedTempFile, String> {
        let write = || -> std::io::Result<_> {
            fs::create_dir_all(&self.0)?;
            let mut file = tempfile::NamedTempFile::new_in(&self.0)?;
            file.write_all(bytes)?;
            file.as_file().sync_all()?;
            Ok(file)
        };
        write().map_err(|error| format!("写入本机工作台凭据失败: {error}"))
    }
}

#[cfg(windows)]
fn protect(bytes: &[u8], center: &str, encrypt: bool) -> std::io::Result<Vec<u8>> {
    use std::ptr::{null, null_mut};
    use windows_sys::Win32::{
        Foundation::LocalFree,
        Security::Cryptography::{
            CryptProtectData, CryptUnprotectData, CRYPTPROTECT_UI_FORBIDDEN, CRYPT_INTEGER_BLOB,
        },
    };

    let input = CRYPT_INTEGER_BLOB {
        cbData: bytes.len().try_into().map_err(Error::other)?,
        pbData: bytes.as_ptr() as *mut u8,
    };
    let entropy = CRYPT_INTEGER_BLOB {
        cbData: center.len().try_into().map_err(Error::other)?,
        pbData: center.as_ptr() as *mut u8,
    };
    let mut output = CRYPT_INTEGER_BLOB {
        cbData: 0,
        pbData: null_mut(),
    };
    // DPAPI grants decryption to the Windows user who saved the credential.
    let success = unsafe {
        if encrypt {
            CryptProtectData(
                &input,
                null(),
                &entropy,
                null(),
                null(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut output,
            )
        } else {
            CryptUnprotectData(
                &input,
                null_mut(),
                &entropy,
                null(),
                null(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut output,
            )
        }
    };
    if success == 0 {
        return Err(Error::last_os_error());
    }
    let data = if output.cbData == 0 {
        Vec::new()
    } else {
        // The buffer is owned by DPAPI until LocalFree.
        unsafe { std::slice::from_raw_parts(output.pbData, output.cbData as usize) }.to_vec()
    };
    unsafe { LocalFree(output.pbData.cast()) };
    Ok(data)
}

#[cfg(not(windows))]
fn protect(bytes: &[u8], _center: &str, _encrypt: bool) -> std::io::Result<Vec<u8>> {
    // NamedTempFile is owner-only on Unix, including after its atomic rename.
    Ok(bytes.to_vec())
}
