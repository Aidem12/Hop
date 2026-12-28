//! Connects the window and the tray with the service. The window only exists while it is open.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use hop::receive::Status;
use hop::service::{start_log, Service, Settings};
use hop::{library, network, system};
use serde_json::{json, Value};
use std::path::PathBuf;
use std::sync::Arc;
use tauri::menu::{Menu, MenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{AppHandle, Manager, State, WebviewUrl, WebviewWindowBuilder};
use tauri_plugin_autostart::ManagerExt;
use tauri_plugin_notification::NotificationExt;
use tauri_plugin_opener::OpenerExt;

type Hop<'a> = State<'a, Arc<Service>>;
type Answer<T> = Result<T, String>;

fn code(error: hop::wire::Error) -> String {
    error.code().into()
}

#[tauri::command(async)]
fn state(hop: Hop) -> Value {
    hop.state()
}

/// Name and size of the files that the person chose; what is not a file is left out.
#[tauri::command(async)]
fn describe(paths: Vec<PathBuf>) -> Vec<Value> {
    paths.iter().filter_map(|path| {
        let info = std::fs::metadata(path).ok().filter(|info| info.is_file())?;
        Some(json!({ "path": path, "name": path.file_name()?.to_string_lossy(), "size": info.len() }))
    }).collect()
}

#[tauri::command(async)]
fn picture(path: PathBuf) -> Answer<tauri::ipc::Response> {
    library::picture(&path).map(tauri::ipc::Response::new).map_err(code)
}

#[tauri::command(async)]
fn received_picture(hop: Hop, id: &str, name: &str) -> Answer<tauri::ipc::Response> {
    hop.received_path(id, name).and_then(|(path, _)| library::picture(&path)).map(tauri::ipc::Response::new).map_err(code)
}

#[tauri::command(async)]
fn send(hop: Hop, peer: &str, paths: Vec<PathBuf>) -> Answer<()> {
    hop.send(peer, paths).map_err(code)
}

#[tauri::command(async)]
fn cancel(hop: Hop, id: &str) {
    hop.cancel(id)
}

#[tauri::command(async)]
fn clear(hop: Hop) {
    hop.clear()
}

#[tauri::command(async)]
fn open_received(app: AppHandle, hop: Hop, id: &str, name: &str, folder: bool) -> Answer<()> {
    let (path, _) = hop.received_path(id, name).map_err(code)?;
    if !path.exists() {
        return Err("not_found".into());
    }
    if folder || library::runs(&path) { app.opener().reveal_item_in_dir(path) } else { app.opener().open_path(path.to_string_lossy(), None::<&str>) }.map_err(|_| "io".into())
}

#[tauri::command(async)]
fn delete_received(hop: Hop, id: &str, name: &str) -> Answer<()> {
    hop.delete(id, name).map_err(code)
}

#[tauri::command(async)]
fn start_linking(hop: Hop) {
    hop.start_linking()
}

#[tauri::command(async)]
fn search(hop: Hop) {
    hop.search()
}

#[tauri::command(async)]
fn pick(hop: Hop, id: &str) -> Answer<()> {
    hop.pick(id).map_err(code)
}

#[tauri::command(async)]
fn pair_with(hop: Hop, address: String) -> Answer<()> {
    hop.pair_with(address, hop.port).map_err(code)
}

#[tauri::command(async)]
fn answer_linking(hop: Hop, accepted: bool) {
    hop.answer_linking(accepted)
}

#[tauri::command(async)]
fn stop_linking(hop: Hop) {
    hop.stop_linking()
}

#[tauri::command(async)]
fn prepare(hop: Hop, peer: &str) -> Answer<()> {
    hop.prepare(peer).map_err(code)
}

#[tauri::command(async)]
fn choose(hop: Hop, peer: &str, way: &str) -> Answer<()> {
    hop.choose(peer, way).map_err(code)
}

#[tauri::command(async)]
fn forget(hop: Hop, peer: &str) {
    hop.forget(peer)
}

/// Whether the end of the transfers is announced; `on` changes it.
#[tauri::command(async)]
fn notices(hop: Hop, on: Option<bool>) -> Answer<bool> {
    on.map_or(Ok(()), |on| hop.set_notices(on)).map_err(code)?;
    Ok(hop.notices())
}

/// Turns Hop on or off. The window only offers it on Linux.
#[tauri::command(async)]
fn turn(hop: Hop, on: bool) -> Answer<()> {
    hop.set_on(on).map_err(code)
}

/// Whether Hop starts with the computer; `on` changes it.
#[tauri::command(async)]
fn autostart(app: AppHandle, on: Option<bool>) -> bool {
    let auto = app.autolaunch();
    let _ = match on {
        Some(true) => auto.enable(),
        Some(false) => auto.disable(),
        None => Ok(()),
    };
    auto.is_enabled().unwrap_or(false)
}

/// The window of the installer or, with `Task::Remove`, the one that takes Hop out. It is the only thing it opens: no service nor tray.
#[cfg(target_os = "linux")]
mod installer {
    use hop::install::{close_open, open, running, Place, Task, VERSION};
    use serde_json::json;

    type Answer = Result<(), String>;

    fn place() -> Result<Place, String> {
        Place::of_user().ok_or_else(|| "HOME".into())
    }

    /// "open" when the Hop in use does not close; otherwise, what the system said.
    fn alone() -> Answer {
        if close_open() { Ok(()) } else { Err("open".into()) }
    }

    #[tauri::command(async)]
    fn install() -> Answer {
        let (place, source) = (place()?, running().ok_or("APPIMAGE")?);
        alone()?;
        place.install(&source, VERSION).map_err(|error| error.to_string())
    }

    #[tauri::command(async)]
    fn uninstall() -> Answer {
        let place = place()?;
        alone()?;
        place.uninstall().map_err(|error| error.to_string())
    }

    /// The end of the installer: it leaves the installed Hop open.
    #[tauri::command(async)]
    fn finish(app: tauri::AppHandle) -> Answer {
        open(&place()?.app).map_err(|error| error.to_string())?;
        app.exit(0);
        Ok(())
    }

    #[tauri::command]
    fn quit(app: tauri::AppHandle) {
        app.exit(0)
    }

    pub fn run(task: Task, context: tauri::Context) {
        let there = Place::of_user();
        let about = json!({
            "remove": task == Task::Remove, "version": VERSION, "installed": there.as_ref().and_then(Place::installed),
            "offer": there.as_ref().zip(running()).map(|(place, source)| place.offer(&source, VERSION)),
        });
        tauri::Builder::default()
            .invoke_handler(tauri::generate_handler![install, uninstall, finish, quit])
            .setup(move |app| Ok(super::window(app.handle(), &format!("window.hopInstaller = {about}"), (440.0, 360.0))?))
            .run(context)
            .expect("the installer could not start");
    }
}

fn window(app: &AppHandle, script: &str, size: (f64, f64)) -> tauri::Result<()> {
    WebviewWindowBuilder::new(app, "main", WebviewUrl::default()).title("Hop").initialization_script(format!("window.hopSpanish = {}; {script}", library::in_spanish())).inner_size(size.0, size.1)
        .min_inner_size(360.0, size.1.min(520.0)).theme(Some(tauri::Theme::Dark)).background_color(tauri::window::Color(11, 11, 13, 255)).center().build().map(drop)
}

fn show(app: &AppHandle) {
    if let Some(window) = app.get_webview_window("main") {
        let _ = window.unminimize();
        let _ = window.show();
        let _ = window.set_focus();
        return;
    }
    if let Err(error) = window(app, "", (440.0, 740.0)) {
        hop::service::log(format_args!("window: {error}"));
    }
}

/// The first names, and how many more there are.
fn list(names: &[String], es: bool) -> String {
    const SHOWN: usize = 3;
    let shown = names[..names.len().min(SHOWN)].join(", ");
    match (names.len().saturating_sub(SHOWN), es) {
        (0, _) => shown,
        (more, true) => format!("{shown} y {more} más"),
        (more, false) => format!("{shown} and {more} more"),
    }
}

/// What arrives is always announced; what was sent, only when the person is not looking at Hop.
fn notify(app: &AppHandle, way: &str, status: &Status, name: &str) {
    let arrived = way == "received" && status.state == "done";
    let seen = app.get_webview_window("main").is_some_and(|window| window.is_focused().unwrap_or(false));
    if status.state == "cancelled" || seen && !arrived {
        return;
    }
    let es = library::in_spanish();
    let title = match (way, status.state == "done", es) {
        ("received", true, true) if status.names.len() == 1 => format!("Recibiste un archivo de {name}"),
        ("received", true, true) => format!("Recibiste {} archivos de {name}", status.names.len()),
        ("received", true, false) if status.names.len() == 1 => format!("You received a file from {name}"),
        ("received", true, false) => format!("You received {} files from {name}", status.names.len()),
        ("received", false, true) => format!("No se recibió de {name}"),
        ("received", false, false) => format!("Not received from {name}"),
        (_, true, true) => format!("Enviado a {name}"),
        (_, true, false) => format!("Sent to {name}"),
        (_, false, true) => format!("No se envió a {name}"),
        (_, false, false) => format!("Not sent to {name}"),
    };
    let _ = app.notification().builder().title(title).body(list(&status.names, es)).show();
}

/// Where the certificate and the lists are. While testing, HOP_TEST says another folder and only this computer is used.
fn settings(app: &AppHandle) -> tauri::Result<Settings> {
    let name = system::computer_name().unwrap_or_else(|| "PC".into());
    #[cfg(debug_assertions)]
    if let Some(folder) = std::env::var_os("HOP_TEST").map(PathBuf::from) {
        return Ok(Settings { name, kind: "pc", downloads: folder.join("Downloads"), folder, port: 48500, host: Some("127.0.0.1"), bluetooth: std::env::var_os("HOP_TEST_BLUETOOTH").is_some() });
    }
    Ok(Settings { name, kind: "pc", folder: app.path().app_local_data_dir()?.join("hop"), downloads: app.path().download_dir().or_else(|_| app.path().home_dir().map(|home| home.join("Downloads")))?, port: network::PORT, host: None, bluetooth: true })
}

fn main() {
    // With some graphics cards the window stays blank without this.
    #[cfg(target_os = "linux")]
    if std::env::var_os("WEBKIT_DISABLE_DMABUF_RENDERER").is_none() {
        std::env::set_var("WEBKIT_DISABLE_DMABUF_RENDERER", "1");
    }
    let context = tauri::generate_context!();
    #[cfg(target_os = "linux")]
    if let Some(task) = hop::install::asked() {
        return installer::run(task, context);
    }
    tauri::Builder::default()
        .plugin(tauri_plugin_single_instance::init(|app, _, _| show(app)))
        .plugin(tauri_plugin_autostart::init(tauri_plugin_autostart::MacosLauncher::LaunchAgent, Some(vec!["--hidden"])))
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_notification::init())
        .plugin(tauri_plugin_opener::init())
        .invoke_handler(tauri::generate_handler![
            state, describe, picture, received_picture, send, cancel, clear, open_received, delete_received,
            start_linking, search, pick, pair_with, answer_linking, stop_linking, prepare, choose, forget, notices, turn, autostart
        ])
        .setup(|app| {
            let handle = app.handle().clone();
            let settings = settings(&handle)?;
            start_log(&settings.folder);
            let service = Service::new(settings, { let handle = handle.clone(); move |way, status, name| notify(&handle, way, status, name) })?;
            app.manage(service.clone());
            service.start();
            // A click on a notice opens the window.
            let clicked = handle.clone();
            app.notification().on_action(move |_| show(&clicked))?;

            let (open, quit) = if library::in_spanish() { ("Abrir Hop", "Salir") } else { ("Open Hop", "Quit") };
            let menu = Menu::with_items(app, &[&MenuItem::with_id(app, "open", open, true, None::<&str>)?, &MenuItem::with_id(app, "quit", quit, true, None::<&str>)?])?;
            TrayIconBuilder::new().icon(app.default_window_icon().ok_or("no icon")?.clone()).tooltip("Hop").menu(&menu).show_menu_on_left_click(false)
                .on_menu_event(|app, event| if event.id() == "quit" { app.exit(0) } else { show(app) })
                .on_tray_icon_event(|tray, event| if let TrayIconEvent::Click { button: MouseButton::Left, button_state: MouseButtonState::Up, .. } = event { show(tray.app_handle()) })
                .build(app)?;
            if !std::env::args().any(|arg| arg == "--hidden") {
                show(&handle);
            }
            Ok(())
        })
        .on_window_event(|window, event| match event {
            tauri::WindowEvent::Destroyed => window.state::<Arc<Service>>().stop_linking(),
            // Minimizing leaves only the icon in the tray, as closing does, but keeps what was chosen. Not every Linux has a tray.
            #[cfg(windows)]
            tauri::WindowEvent::Resized(_) if window.is_minimized().unwrap_or(false) => { let _ = window.hide(); }
            _ => {}
        })
        .build(context)
        .expect("Hop could not start")
        // Closing the window leaves Hop in the tray, to receive. Turned off, it has nothing to do there.
        .run(|app, event| match event {
            tauri::RunEvent::ExitRequested { code: None, api, .. } if app.state::<Arc<Service>>().on() => api.prevent_exit(),
            _ => {}
        });
}
