//! The Linux installer: puts the AppImage in the user's own programs, with its place in the applications menu, and takes it out.
//! It needs no password: everything goes in the user's folder. Installing over another version updates it. The linked
//! devices and the options are kept elsewhere and are never touched.
use std::ffi::{OsStr, OsString};
use std::fs::{self, File};
use std::io::{self, BufReader, Read};
use std::os::unix::fs::PermissionsExt;
use std::os::unix::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::thread;
use std::time::Duration;

pub const VERSION: &str = env!("CARGO_PKG_VERSION");
/// The file that tells the installer's AppImage from the one that only opens Hop: see tools/installer.sh.
const MARK: &str = "installer";
/// The name of the window's program: with it, the desktop gives the window its icon and its place in the panel.
const NAME: &str = "hop-app";
/// The name that an open Hop has on the session's bus (tauri-plugin-single-instance).
const OPEN: &str = "io.github.aidem12.hop.SingleInstance";
const ICONS: [(&str, &[u8]); 2] = [("128x128", include_bytes!("../icons/128x128.png")), ("512x512", include_bytes!("../icons/icon.png"))];

#[derive(Clone, Copy, PartialEq, Debug)]
pub enum Task { Install, Remove }

/// What an installer is for the Hop already there. `Changes`: the same version, from another build.
#[derive(Clone, Copy, PartialEq, Debug, serde::Serialize)]
#[serde(rename_all = "lowercase")]
pub enum Offer { New, Update, Changes, Same, Older }

pub struct Place {
    folder: PathBuf,
    /// The AppImage. It always has the same name, for the menu and for starting with the session.
    pub app: PathBuf,
    entry: PathBuf,
    icons: PathBuf,
    autostart: PathBuf,
}

impl Place {
    pub fn new(home: &Path, share: Option<PathBuf>) -> Place {
        let folder = home.join(".local/opt/hop");
        let share = share.filter(|share| share.is_absolute()).unwrap_or_else(|| home.join(".local/share"));
        Place {
            app: folder.join("Hop.AppImage"),
            entry: share.join(format!("applications/{NAME}.desktop")),
            icons: share.join("icons/hicolor"),
            autostart: home.join(".config/autostart/Hop.desktop"),
            folder,
        }
    }

    pub fn of_user() -> Option<Place> {
        let home = std::env::var_os("HOME").map(PathBuf::from).filter(|home| home.is_absolute())?;
        Some(Place::new(&home, std::env::var_os("XDG_DATA_HOME").map(PathBuf::from)))
    }

    fn version_file(&self) -> PathBuf {
        self.folder.join("version")
    }

    pub fn installed(&self) -> Option<String> {
        self.app.is_file().then(|| fs::read_to_string(self.version_file()).unwrap_or_default().trim().to_string())
    }

    /// What installing `source`, of this version, would be.
    pub fn offer(&self, source: &Path, version: &str) -> Offer {
        let Some(there) = self.installed() else { return Offer::New };
        match parts(&there).cmp(&parts(version)) {
            std::cmp::Ordering::Less => Offer::Update,
            std::cmp::Ordering::Greater => Offer::Older,
            std::cmp::Ordering::Equal if same(source, &self.app).unwrap_or(false) => Offer::Same,
            std::cmp::Ordering::Equal => Offer::Changes,
        }
    }

    /// The one there is only replaced when the new one is whole.
    pub fn install(&self, source: &Path, version: &str) -> io::Result<()> {
        fs::create_dir_all(&self.folder)?;
        let fresh = self.folder.join("Hop.AppImage.new");
        let copied = (|| {
            // Not over a file that something may still be running.
            remove(&fresh)?;
            fs::copy(source, &fresh)?;
            fs::set_permissions(&fresh, fs::Permissions::from_mode(0o755))?;
            File::open(&fresh)?.sync_all()?;
            fs::rename(&fresh, &self.app)
        })();
        if copied.is_err() {
            let _ = remove(&fresh);
        }
        copied?;
        fs::write(self.version_file(), format!("{version}\n"))?;
        for (size, picture) in ICONS {
            let icon = self.icon(size);
            fs::create_dir_all(icon.parent().unwrap_or(&self.icons))?;
            fs::write(icon, picture)?;
        }
        if let Some(folder) = self.entry.parent() {
            fs::create_dir_all(folder)?;
        }
        fs::write(&self.entry, self.entry_text())?;
        self.keep_autostart()
    }

    /// Only what was put there: any other file in the folder stays, and the folder with it.
    pub fn uninstall(&self) -> io::Result<()> {
        remove(&self.entry)?;
        for (size, _) in ICONS {
            remove(&self.icon(size))?;
        }
        if fs::read_to_string(&self.autostart).is_ok_and(|text| text.contains(&*self.app.to_string_lossy())) {
            remove(&self.autostart)?;
        }
        remove(&self.app)?;
        remove(&self.version_file())?;
        let _ = fs::remove_dir(&self.folder);
        Ok(())
    }

    fn icon(&self, size: &str) -> PathBuf {
        self.icons.join(size).join("apps").join(format!("{NAME}.png"))
    }

    fn entry_text(&self) -> String {
        let app = quoted(&self.app);
        format!("[Desktop Entry]\nType=Application\nName=Hop\nComment=Send files between a PC, a phone and a Steam Deck\n\
            Comment[es]=Envía archivos entre una PC, un celular y una Steam Deck\nExec={app}\nIcon={NAME}\nTerminal=false\nCategories=Utility;\n\
            Keywords=files;send;share;bluetooth;wifi;archivos;enviar;compartir;\nStartupWMClass={NAME}\nActions=Uninstall;\n\n\
            [Desktop Action Uninstall]\nName=Uninstall\nName[es]=Desinstalar\nExec={app} --uninstall\n")
    }

    /// Starting with the session was perhaps turned on from an AppImage somewhere else, that is about to be deleted.
    fn keep_autostart(&self) -> io::Result<()> {
        let Ok(text) = fs::read_to_string(&self.autostart) else { return Ok(()) };
        let exec = format!("Exec={} --hidden", quoted(&self.app));
        let lines: Vec<_> = text.lines().map(|line| if line.starts_with("Exec=") { exec.as_str() } else { line }).collect();
        fs::write(&self.autostart, lines.join("\n") + "\n")
    }
}

/// As the Desktop Entry format wants a path with any character in it.
fn quoted(path: &Path) -> String {
    let mut text = String::from("\"");
    for one in path.to_string_lossy().chars() {
        match one {
            // Escaped for the quotes, and the backslash itself once more for the file.
            '\\' => text.push_str("\\\\\\\\"),
            '"' | '`' | '$' => { text.push_str("\\\\"); text.push(one) }
            '%' => text.push_str("%%"),
            _ => text.push(one),
        }
    }
    text + "\""
}

fn parts(version: &str) -> Vec<u32> {
    version.split('.').map(|part| part.parse().unwrap_or(0)).collect()
}

fn remove(file: &Path) -> io::Result<()> {
    match fs::remove_file(file) {
        Err(error) if error.kind() != io::ErrorKind::NotFound => Err(error),
        _ => Ok(()),
    }
}

fn same(one: &Path, other: &Path) -> io::Result<bool> {
    let (one, other) = (File::open(one)?, File::open(other)?);
    let size = one.metadata()?.len();
    if size != other.metadata()?.len() {
        return Ok(false);
    }
    let (mut one, mut other, mut left) = (BufReader::new(one), BufReader::new(other), size);
    let (mut a, mut b) = (vec![0; 1 << 20], vec![0; 1 << 20]);
    while left > 0 {
        let now = left.min(a.len() as u64) as usize;
        one.read_exact(&mut a[..now])?;
        other.read_exact(&mut b[..now])?;
        if a[..now] != b[..now] {
            return Ok(false);
        }
        left -= now as u64;
    }
    Ok(true)
}

/// The AppImage this program runs from.
pub fn running() -> Option<PathBuf> {
    fs::canonicalize(std::env::var_os("APPIMAGE")?).ok()
}

/// Whether this was opened to install Hop or to take it out, instead of to use it. The installed one is a copy of the installer,
/// so where it is decides.
pub fn asked() -> Option<Task> {
    if std::env::args().any(|arg| arg == "--uninstall") {
        return Some(Task::Remove);
    }
    let marked = std::env::var_os("APPDIR").is_some_and(|folder| Path::new(&folder).join(MARK).is_file());
    let there = Place::of_user().and_then(|place| fs::canonicalize(place.app).ok());
    (marked && there != running()).then_some(Task::Install)
}

/// Asks the Hop that is open, of any version and from anywhere, to end. False when it is still there.
pub fn close_open() -> bool {
    // Without a session's bus there is no way to know, and Hop itself does not look either.
    let Ok(bus) = zbus::blocking::Connection::session() else { return true };
    let Ok(bus) = zbus::blocking::fdo::DBusProxy::new(&bus) else { return true };
    let Ok(name) = zbus::names::BusName::try_from(OPEN) else { return true };
    let open = || bus.name_has_owner(name.clone()).unwrap_or(false);
    if !open() {
        return true;
    }
    let Ok(process) = bus.get_connection_unix_process_id(name.clone()) else { return !open() };
    if fs::read_to_string(format!("/proc/{process}/comm")).is_ok_and(|program| program.trim() == NAME) {
        unsafe { libc::kill(process as i32, libc::SIGTERM) };
    }
    (0..50).any(|_| { thread::sleep(Duration::from_millis(100)); !open() })
}

/// Opens Hop as the menu would: without what this program was told by its own AppImage, which is about to go.
pub fn open(app: &Path) -> io::Result<()> {
    let mut command = Command::new(app);
    let folder = std::env::var_os("APPDIR");
    for (name, value) in std::env::vars_os() {
        match without(&name, &value, folder.as_deref()) {
            Some(kept) if kept == value => {}
            Some(kept) => { command.env(name, kept); }
            None => { command.env_remove(name); }
        }
    }
    if let Some(home) = std::env::var_os("HOME") {
        command.current_dir(home);
    }
    command.stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::null()).process_group(0).spawn().map(drop)
}

/// A variable without the folder of the AppImage; None when nothing is left.
fn without(name: &OsStr, value: &OsStr, folder: Option<&OsStr>) -> Option<OsString> {
    if ["APPIMAGE", "APPDIR", "OWD", "ARGV0"].iter().any(|one| name == *one) {
        return None;
    }
    let (Some(folder), Some(text)) = (folder.and_then(OsStr::to_str).filter(|folder| !folder.is_empty()), value.to_str()) else { return Some(value.into()) };
    if !text.contains(folder) {
        return Some(value.into());
    }
    let kept: Vec<_> = text.split(':').filter(|part| !part.starts_with(folder)).collect();
    (!kept.iter().all(|part| part.is_empty())).then(|| kept.join(":").into())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn place(name: &str) -> (PathBuf, Place) {
        let home = std::env::temp_dir().join(format!("hop install {name} {}", std::process::id()));
        let _ = fs::remove_dir_all(&home);
        fs::create_dir_all(&home).unwrap();
        (home.clone(), Place::new(&home, None))
    }

    fn files(folder: &Path) -> Vec<PathBuf> {
        fs::read_dir(folder).into_iter().flatten().flatten().flat_map(|one| if one.path().is_dir() { files(&one.path()) } else { vec![one.path()] }).collect()
    }

    #[test]
    fn installs_updates_and_takes_out() {
        let (home, place) = place("all");
        let (first, second) = (home.join("first"), home.join("second"));
        fs::write(&first, "one").unwrap();
        fs::write(&second, "two").unwrap();
        assert_eq!(place.offer(&first, "0.2.3"), Offer::New);
        place.install(&first, "0.2.3").unwrap();
        assert_eq!(place.installed().as_deref(), Some("0.2.3"));
        assert_eq!(fs::metadata(&place.app).unwrap().permissions().mode() & 0o777, 0o755);
        assert_eq!(place.offer(&first, "0.2.3"), Offer::Same);
        assert_eq!(place.offer(&second, "0.2.3"), Offer::Changes);
        assert_eq!(place.offer(&second, "0.10.0"), Offer::Update);
        assert_eq!(place.offer(&second, "0.2.2"), Offer::Older);
        place.install(&second, "0.10.0").unwrap();
        assert_eq!((fs::read_to_string(&place.app).unwrap().as_str(), place.installed().as_deref()), ("two", Some("0.10.0")));
        let text = fs::read_to_string(&place.entry).unwrap();
        assert!(text.contains(&format!("Exec=\"{}\"\n", place.app.display())) && text.contains(" --uninstall\n"), "{text}");
        place.uninstall().unwrap();
        assert_eq!(files(&home).len(), 2, "{:?}", files(&home));
        assert!(!place.folder.exists() && place.installed().is_none());
        fs::remove_dir_all(home).unwrap();
    }

    #[test]
    fn a_copy_that_fails_leaves_the_one_there() {
        let (home, place) = place("fails");
        fs::write(home.join("first"), "one").unwrap();
        place.install(&home.join("first"), "0.2.3").unwrap();
        assert!(place.install(&home.join("not there"), "0.2.4").is_err());
        assert_eq!((fs::read_to_string(&place.app).unwrap().as_str(), place.installed().as_deref()), ("one", Some("0.2.3")));
        assert_eq!(files(&place.folder).len(), 2);
        fs::remove_dir_all(home).unwrap();
    }

    #[test]
    fn starting_with_the_session_goes_on_from_the_new_place() {
        let (home, place) = place("session");
        fs::write(home.join("first"), "one").unwrap();
        place.install(&home.join("first"), "0.2.3").unwrap();
        assert!(!place.autostart.exists());
        fs::create_dir_all(place.autostart.parent().unwrap()).unwrap();
        fs::write(&place.autostart, "[Desktop Entry]\nName=Hop\nExec=/old/Hop.AppImage --hidden\nTerminal=false").unwrap();
        // Of an AppImage that somebody keeps elsewhere: not ours to take out.
        place.uninstall().unwrap();
        assert!(place.autostart.exists());
        place.install(&home.join("first"), "0.2.3").unwrap();
        assert_eq!(fs::read_to_string(&place.autostart).unwrap(), format!("[Desktop Entry]\nName=Hop\nExec=\"{}\" --hidden\nTerminal=false\n", place.app.display()));
        place.uninstall().unwrap();
        assert!(!place.autostart.exists());
        fs::remove_dir_all(home).unwrap();
    }

    #[test]
    fn paths_and_variables() {
        assert_eq!(quoted(Path::new("/a b/$x\\\"%")), r#""/a b/\\$x\\\\\\"%%""#);
        let without = |name: &str, value: &str| without(name.as_ref(), value.as_ref(), Some("/tmp/.mount_1".as_ref())).map(|kept| kept.into_string().unwrap());
        assert_eq!(without("APPIMAGE", "/x"), None);
        assert_eq!(without("GTK_PATH", "/tmp/.mount_1//usr/lib"), None);
        assert_eq!(without("XDG_DATA_DIRS", "/tmp/.mount_1/usr/share:/usr/share:").as_deref(), Some("/usr/share:"));
        assert_eq!(without("LANG", "es_MX.UTF-8").as_deref(), Some("es_MX.UTF-8"));
    }
}
