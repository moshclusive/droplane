#![windows_subsystem = "windows"]
#![recursion_limit = "256"]

use std::net::Ipv4Addr;
use std::path::Path;
use std::sync::{Arc, Mutex, OnceLock, RwLock};
use tao::{
    dpi::LogicalSize,
    event::{Event, WindowEvent},
    event_loop::{ControlFlow, EventLoopBuilder, EventLoopProxy},
    window::{Icon, WindowBuilder},
};
use tray_icon::menu::{Menu, MenuEvent, MenuItem, PredefinedMenuItem};
use tray_icon::{Icon as TrayIconImg, MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use wry::{MemoryUsageLevel, WebContext, WebViewBuilder, WebViewBuilderExtWindows, WebViewExtWindows};

mod audio;
mod mdns;
mod qr;
mod server;
mod state;
mod tunnel;
mod win;

const ICON_RGBA_64: &[u8] = include_bytes!("../assets/icon_64.rgba");
const ICON_RGBA_32: &[u8] = include_bytes!("../assets/icon_32.rgba");
const WEBVIEW2_LOADER_DLL: &[u8] = include_bytes!("../assets/WebView2Loader_x64.dll");

static LOADER_HANDLE: OnceLock<isize> = OnceLock::new();

#[cfg(windows)]
#[no_mangle]
pub extern "C" fn swiftshare_get_webview2_loader() -> isize {
    *LOADER_HANDLE.get_or_init(|| {
        use std::ffi::OsStr;
        use std::os::windows::ffi::OsStrExt;
        extern "system" {
            fn LoadLibraryW(path: *const u16) -> isize;
        }
        let mut dir = dirs::data_local_dir().unwrap_or_else(std::env::temp_dir);
        dir.push("DropLane");
        dir.push("loader");
        let _ = std::fs::create_dir_all(&dir);
        let dll_path = dir.join("WebView2Loader.dll");
        let needs_write = match std::fs::metadata(&dll_path) {
            Ok(m) => m.len() != WEBVIEW2_LOADER_DLL.len() as u64,
            Err(_) => true,
        };
        if needs_write {
            let _ = std::fs::write(&dll_path, WEBVIEW2_LOADER_DLL);
        }
        let wide: Vec<u16> = OsStr::new(&dll_path)
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();
        unsafe { LoadLibraryW(wide.as_ptr()) }
    })
}

#[derive(Debug)]
enum UserEvent {
    ExternalActivate(win::InstancePayload),
    ShowWindow,
    DroppedPaths(Vec<String>),
    TrayMenu(String),
    SetTrayVisible(bool),
    Quit,
}

struct ParsedArgs {
    paths: Vec<String>,
    start_in_tray: bool,
    target_device_id: Option<String>,
}

fn parse_args() -> ParsedArgs {
    let mut paths = Vec::new();
    let mut start_in_tray = false;
    let mut target_device_id = None;
    let mut iter = std::env::args().skip(1);
    while let Some(arg) = iter.next() {
        let low = arg.to_lowercase();
        if low == "--tray" || low == "--background" {
            start_in_tray = true;
        } else if low == "--to" {
            if let Some(id) = iter.next() {
                target_device_id = Some(id);
            }
        } else if !arg.starts_with('-') && !arg.starts_with('/') {
            paths.push(arg);
        }
    }
    ParsedArgs {
        paths,
        start_in_tray,
        target_device_id,
    }
}

fn create_tray_icon() -> Option<tray_icon::TrayIcon> {
    let tray_menu = Menu::new();
    let item_open = MenuItem::with_id("open", "Open DropLane", true, None);
    let item_copy = MenuItem::with_id("copy", "Copy Phone Link", true, None);
    let item_folder = MenuItem::with_id("folder", "Open Received Folder", true, None);
    let item_exit = MenuItem::with_id("exit", "Exit DropLane", true, None);
    let _ = tray_menu.append_items(&[
        &item_open,
        &item_copy,
        &item_folder,
        &PredefinedMenuItem::separator(),
        &item_exit,
    ]);

    let mut tray_builder = TrayIconBuilder::new()
        .with_menu(Box::new(tray_menu))
        .with_tooltip("DropLane — Ready");
    if let Some(ti) = load_tray_icon() {
        tray_builder = tray_builder.with_icon(ti);
    }
    tray_builder.build().ok()
}

fn load_window_icon() -> Option<Icon> {
    Icon::from_rgba(ICON_RGBA_64.to_vec(), 64, 64).ok()
}

fn load_tray_icon() -> Option<TrayIconImg> {
    TrayIconImg::from_rgba(ICON_RGBA_32.to_vec(), 32, 32).ok()
}

fn main() {
    let args = parse_args();
    let payload = win::InstancePayload {
        paths: args.paths.clone(),
        show_window: (!args.start_in_tray || !args.paths.is_empty()) && args.target_device_id.is_none(),
        target_device_id: args.target_device_id.clone(),
    };
    if win::try_forward_to_running_instance(&payload) {
        return;
    }

    let (cfg, cfg_path) = state::load_config();
    let port = cfg.port;
    let app_state: state::SharedState = Arc::new(Mutex::new(state::AppState::new(cfg, cfg_path)));

    {
        let st = app_state.lock().unwrap();
        win::sync_device_sendto_shortcuts(&st.config.saved_devices, &st.config.sendto_mode);
    }

    if !args.paths.is_empty() {
        let mut st = app_state.lock().unwrap();
        st.add_paths_to_selection(&args.paths);
        if let Some(tid) = args.target_device_id.as_deref() {
            let _ = st.queue_offer_for_device(Some(tid));
            st.selection.clear();
        } else {
            st.active_tab_hint = Some("send".to_string());
        }
    }

    // Start mDNS responder for permanent <hostname>.local resolution
    let host_arc = Arc::new(RwLock::new(win::pc_hostname()));
    let ip_arc = Arc::new(RwLock::new(win::detect_primary_lan_ip()));
    audio::spawn_audio_servers(Arc::clone(&app_state));
    let ip_refresh = Arc::clone(&ip_arc);
    std::thread::spawn(move || loop {
        std::thread::sleep(std::time::Duration::from_secs(20));
        let ip = win::detect_primary_lan_ip();
        if ip != Ipv4Addr::LOCALHOST {
            if let Ok(mut w) = ip_refresh.write() {
                *w = ip;
            }
        }
    });
    mdns::spawn_mdns_responder(host_arc, ip_arc);

    let event_loop = EventLoopBuilder::<UserEvent>::with_user_event().build();
    let proxy: EventLoopProxy<UserEvent> = event_loop.create_proxy();

    // Start single-instance IPC listener
    let proxy_inst = proxy.clone();
    win::start_instance_listener(move |p| {
        let _ = proxy_inst.send_event(UserEvent::ExternalActivate(p));
    });

    // Start local HTTP + SSE streaming server
    let proxy_srv = proxy.clone();
    let proxy_quit = proxy.clone();
    let proxy_tray_toggle = proxy.clone();
    server::spawn_server(
        Arc::clone(&app_state),
        port,
        Arc::new(move || {
            let _ = proxy_srv.send_event(UserEvent::ShowWindow);
        }),
        Arc::new(move |show| {
            let _ = proxy_tray_toggle.send_event(UserEvent::SetTrayVisible(show));
        }),
        Arc::new(move || {
            let _ = proxy_quit.send_event(UserEvent::Quit);
        }),
    );

    let mut tray_opt: Option<tray_icon::TrayIcon> = if app_state.lock().unwrap().config.show_tray_icon {
        create_tray_icon()
    } else {
        None
    };

    let proxy_menu = proxy.clone();
    MenuEvent::set_event_handler(Some(move |ev: MenuEvent| {
        let _ = proxy_menu.send_event(UserEvent::TrayMenu(ev.id.0.clone()));
    }));

    let proxy_tray = proxy.clone();
    TrayIconEvent::set_event_handler(Some(move |ev: TrayIconEvent| {
        if let TrayIconEvent::Click {
            button: MouseButton::Left,
            button_state: MouseButtonState::Up,
            ..
        }
        | TrayIconEvent::DoubleClick {
            button: MouseButton::Left,
            ..
        } = ev
        {
            let _ = proxy_tray.send_event(UserEvent::ShowWindow);
        }
    }));

    let initial_visible = !args.start_in_tray || !args.paths.is_empty();
    let mut wb = WindowBuilder::new()
        .with_title("DropLane")
        .with_inner_size(LogicalSize::new(880.0, 620.0))
        .with_min_inner_size(LogicalSize::new(660.0, 480.0))
        .with_visible(initial_visible);

    if let Some(icon) = load_window_icon() {
        wb = wb.with_window_icon(Some(icon));
    }

    let window = wb.build(&event_loop).unwrap();
    let mut window_visible = initial_visible;
    win::set_window_active(initial_visible);

    let mut wv_data_dir = win::app_data_dir();
    wv_data_dir.push("webview2");
    let _ = std::fs::create_dir_all(&wv_data_dir);
    let mut web_context = WebContext::new(Some(wv_data_dir));

    let host_url = format!("http://127.0.0.1:{port}/?host=1");
    fn build_webview(
        window: &tao::window::Window,
        web_context: &mut WebContext,
        host_url: &str,
        proxy: &EventLoopProxy<UserEvent>,
    ) -> wry::WebView {
        let proxy_drop = proxy.clone();
        WebViewBuilder::new_with_web_context(web_context)
            .with_url(host_url)
            .with_default_context_menus(false)
            .with_drag_drop_handler(move |event| {
                if let wry::DragDropEvent::Drop { paths, .. } = event {
                    let list: Vec<String> = paths
                        .into_iter()
                        .map(|p| p.to_string_lossy().to_string())
                        .collect();
                    if !list.is_empty() {
                        let _ = proxy_drop.send_event(UserEvent::DroppedPaths(list));
                    }
                }
                true
            })
            .with_additional_browser_args("--disable-background-networking --disable-default-apps --disable-sync --disable-extensions --renderer-process-limit=1 --js-flags=--max-old-space-size=48")
            .build(window)
            .expect("Failed building WebView2 window")
    }

    let mut webview_opt: Option<wry::WebView> = if initial_visible {
        Some(build_webview(&window, &mut web_context, &host_url, &proxy))
    } else {
        None
    };

    event_loop.run(move |event, _, control_flow| {
        *control_flow = ControlFlow::Wait;

        match event {
            Event::UserEvent(UserEvent::ShowWindow) => {
                window.set_visible(true);
                window.set_minimized(false);
                window.set_focus();
                window_visible = true;
                win::set_window_active(true);
                if let Some(wv) = webview_opt.as_ref() {
                    let _ = wv.set_memory_usage_level(MemoryUsageLevel::Normal);
                } else {
                    webview_opt = Some(build_webview(&window, &mut web_context, &host_url, &proxy));
                }
            }
            Event::UserEvent(UserEvent::DroppedPaths(paths)) => {
                let mut st = app_state.lock().unwrap();
                st.add_paths_to_selection(&paths);
                let sel = st.selection.clone();
                st.emit_sse("selection_updated", serde_json::json!({ "selection": sel }));
                if let Some(wv) = webview_opt.as_ref() {
                    let _ = wv.evaluate_script("window.__switchTab && window.__switchTab('send');");
                }
            }
            Event::UserEvent(UserEvent::ExternalActivate(p)) => {
                if !p.paths.is_empty() {
                    let mut st = app_state.lock().unwrap();
                    st.add_paths_to_selection(&p.paths);
                    if let Some(tid) = p.target_device_id.as_deref() {
                        let _ = st.queue_offer_for_device(Some(tid));
                        st.selection.clear();
                    }
                    let sel = st.selection.clone();
                    st.emit_sse("selection_updated", serde_json::json!({ "selection": sel }));
                    if let Some(wv) = webview_opt.as_ref() {
                        let _ = wv.evaluate_script("window.__switchTab && window.__switchTab('send');");
                    } else {
                        st.active_tab_hint = Some("send".to_string());
                    }
                }
                if p.show_window || (!p.paths.is_empty() && p.target_device_id.is_none()) {
                    window.set_visible(true);
                    window.set_minimized(false);
                    window.set_focus();
                    window_visible = true;
                    win::set_window_active(true);
                    if let Some(wv) = webview_opt.as_ref() {
                        let _ = wv.set_memory_usage_level(MemoryUsageLevel::Normal);
                    } else {
                        webview_opt = Some(build_webview(&window, &mut web_context, &host_url, &proxy));
                    }
                }
            }
            Event::UserEvent(UserEvent::TrayMenu(id)) => match id.as_str() {
                "open" => {
                    window.set_visible(true);
                    window.set_minimized(false);
                    window.set_focus();
                    window_visible = true;
                    win::set_window_active(true);
                    if let Some(wv) = webview_opt.as_ref() {
                        let _ = wv.set_memory_usage_level(MemoryUsageLevel::Normal);
                    } else {
                        webview_opt = Some(build_webview(&window, &mut web_context, &host_url, &proxy));
                    }
                }
                "copy" => {
                    let ip = win::detect_primary_lan_ip();
                    let link = format!("http://{ip}:{port}");
                    win::write_pc_clipboard_text(&link);
                }
                "folder" => {
                    let dir = app_state.lock().unwrap().config.save_dir.clone();
                    win::open_folder_in_explorer(Path::new(&dir));
                }
                "exit" => {
                    tunnel::stop_tunnel(None);
                    audio::stop_all_audio();
                    let _ = tray_opt.take();
                    win::cleanup_instance_file();
                    *control_flow = ControlFlow::Exit;
                }
                _ => {}
            },
            Event::UserEvent(UserEvent::SetTrayVisible(show)) => {
                if show && tray_opt.is_none() {
                    tray_opt = create_tray_icon();
                } else if !show {
                    let _ = tray_opt.take();
                }
            }
            Event::UserEvent(UserEvent::Quit) => {
                tunnel::stop_tunnel(None);
                audio::stop_all_audio();
                let _ = tray_opt.take();
                win::cleanup_instance_file();
                *control_flow = ControlFlow::Exit;
            }
            Event::WindowEvent {
                event: WindowEvent::CloseRequested,
                ..
            } => {
                window.set_visible(false);
                window_visible = false;
                win::set_window_active(false);
                webview_opt = None;
            }
            Event::WindowEvent {
                event: WindowEvent::Focused(focused),
                ..
            } => {
                win::set_window_active(focused && window_visible);
                if let Some(wv) = webview_opt.as_ref() {
                    let lvl = if focused {
                        MemoryUsageLevel::Normal
                    } else {
                        MemoryUsageLevel::Low
                    };
                    let _ = wv.set_memory_usage_level(lvl);
                }
            }
            Event::LoopDestroyed => {
                tunnel::stop_tunnel(None);
                let _ = tray_opt.take();
                win::cleanup_instance_file();
            }
            _ => {}
        }
    });
}
