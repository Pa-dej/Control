use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Write};
use std::path::{Path, PathBuf};

use uuid::Uuid;

use crate::Account;

pub struct AccountStore {
    path: PathBuf,
}

impl AccountStore {
    pub fn new(path: PathBuf) -> Self {
        Self { path }
    }

    pub fn load(&self) -> io::Result<HashMap<Uuid, Account>> {
        match fs::read(&self.path) {
            Ok(bytes) => Ok(serde_json::from_slice(&bytes)?),
            Err(error) if error.kind() == io::ErrorKind::NotFound => {
                let accounts = HashMap::new();
                self.save(&accounts)?;
                Ok(accounts)
            }
            Err(error) => Err(error),
        }
    }

    pub fn save(&self, accounts: &HashMap<Uuid, Account>) -> io::Result<()> {
        let parent = self.directory();
        fs::create_dir_all(parent)?;
        let temp = parent.join(format!(".control-{}.tmp", Uuid::new_v4().simple()));
        let result = (|| {
            let mut file = private_file(&temp)?;
            serde_json::to_writer_pretty(&mut file, accounts)?;
            writeln!(file)?;
            file.sync_all()?;
            drop(file);
            fs::rename(&temp, &self.path)
        })();
        if result.is_err() {
            let _ = fs::remove_file(&temp);
        }
        result
    }

    fn directory(&self) -> &Path {
        self.path
            .parent()
            .filter(|path| !path.as_os_str().is_empty())
            .unwrap_or_else(|| Path::new("."))
    }
}

fn private_file(path: &Path) -> io::Result<File> {
    let mut options = OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    options.open(path)
}
