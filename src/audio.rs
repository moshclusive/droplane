use bytes::Bytes;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, OnceLock};
use tokio::sync::broadcast;

use crate::state::SharedState;

pub const AUDIO_OUT_PORT: u16 = 4752; // PC Audio -> Phone (WASAPI loopback TCP stream)
pub const AUDIO_SAMPLE_RATE: u32 = 32000; // Crisp 32kHz mono 16-bit PCM (64 KB/s)

pub static PC_AUDIO_ACTIVE: AtomicBool = AtomicBool::new(false);
pub static PC_AUDIO_STOP_REQ: AtomicBool = AtomicBool::new(false);
static AUDIO_SESSION_GEN: AtomicU64 = AtomicU64::new(0);
static ACTIVE_CLIENTS: AtomicUsize = AtomicUsize::new(0);
static AUDIO_HUB_TX: OnceLock<broadcast::Sender<Bytes>> = OnceLock::new();
static CAPTURE_RUNNING: AtomicBool = AtomicBool::new(false);
static SHARED_STATE: OnceLock<SharedState> = OnceLock::new();

fn hub_sender() -> &'static broadcast::Sender<Bytes> {
    AUDIO_HUB_TX.get_or_init(|| {
        let (tx, _) = broadcast::channel(256);
        tx
    })
}

pub fn subscribe_audio_stream() -> broadcast::Receiver<Bytes> {
    let rx = hub_sender().subscribe();
    let count = ACTIVE_CLIENTS.fetch_add(1, Ordering::SeqCst) + 1;
    if count == 1 {
        PC_AUDIO_STOP_REQ.store(false, Ordering::SeqCst);
        ensure_capture_thread();
    }
    rx
}

pub struct AudioStreamGuard;
impl Drop for AudioStreamGuard {
    fn drop(&mut self) {
        let prev = ACTIVE_CLIENTS.fetch_sub(1, Ordering::SeqCst);
        if prev <= 1 {
            // Brief grace wait handled inside capture thread so reconnects don't churn WASAPI
        }
    }
}

pub fn stop_all_audio() {
    AUDIO_SESSION_GEN.fetch_add(1, Ordering::SeqCst);
    PC_AUDIO_STOP_REQ.store(true, Ordering::SeqCst);
    if let Some(st) = SHARED_STATE.get() {
        let st = st.lock().unwrap();
        st.emit_sse("audio_stopped_by_pc", serde_json::json!({ "ok": true }));
    }
}

pub fn emit_audio_state(state: &SharedState) {
    let st = state.lock().unwrap();
    st.emit_sse(
        "audio_updated",
        serde_json::json!({
            "pc_audio_active": PC_AUDIO_ACTIVE.load(Ordering::Relaxed),
        }),
    );
}

pub fn spawn_audio_servers(state: SharedState) {
    let _ = SHARED_STATE.set(Arc::clone(&state));
    let _ = hub_sender();
    let st_out = Arc::clone(&state);
    std::thread::spawn(move || run_pc_speaker_server(st_out));
}

fn ensure_capture_thread() {
    if CAPTURE_RUNNING
        .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
        .is_err()
    {
        return;
    }
    let my_gen = AUDIO_SESSION_GEN.load(Ordering::SeqCst);
    std::thread::spawn(move || {
        PC_AUDIO_ACTIVE.store(true, Ordering::Relaxed);
        if let Some(st) = SHARED_STATE.get() {
            emit_audio_state(st);
        }
        run_capture_loop(my_gen);
        CAPTURE_RUNNING.store(false, Ordering::SeqCst);
        PC_AUDIO_ACTIVE.store(false, Ordering::Relaxed);
        PC_AUDIO_STOP_REQ.store(false, Ordering::SeqCst);
        if let Some(st) = SHARED_STATE.get() {
            emit_audio_state(st);
        }
    });
}

#[cfg(not(windows))]
fn run_pc_speaker_server(_state: SharedState) {}
#[cfg(not(windows))]
fn run_capture_loop(_my_gen: u64) {}
#[cfg(not(windows))]
pub fn get_master_volume() -> Result<(u8, bool), &'static str> {
    Err("Windows only")
}
#[cfg(not(windows))]
pub fn set_master_volume(_level: Option<u8>, _muted: Option<bool>) -> Result<(u8, bool), &'static str> {
    Err("Windows only")
}

#[cfg(windows)]
mod win_audio {
    use super::*;
    use std::ffi::c_void;
    use std::io::Write;
    use std::net::TcpListener;
    use std::time::{Duration, Instant};
    use windows_core::{GUID, HRESULT, IUnknown, IUnknown_Vtbl, Interface};

    const COINIT_MULTITHREADED: u32 = 0x0;
    const CLSCTX_ALL: u32 = 23;
    const AUDCLNT_SHAREMODE_SHARED: u32 = 0;
    const AUDCLNT_STREAMFLAGS_LOOPBACK: u32 = 0x0002_0000;
    const AUDCLNT_BUFFERFLAGS_SILENT: u32 = 0x2;
    const WAVE_FORMAT_IEEE_FLOAT: u16 = 3;
    const WAVE_FORMAT_EXTENSIBLE: u16 = 0xFFFE;

    const CLSID_MMDEVICE_ENUMERATOR: GUID = GUID::from_u128(0xbcde0395_e52f_467c_8e3d_c4579291692e);
    const IID_IMMDEVICE_ENUMERATOR: GUID = GUID::from_u128(0xa95664d2_9614_4f35_a746_de8db63617e6);
    const IID_IAUDIO_CLIENT: GUID = GUID::from_u128(0x1cb9ad4c_dbfa_4c32_b178_c2f568a703b2);
    const IID_IAUDIO_CAPTURE_CLIENT: GUID = GUID::from_u128(0xc8adbd64_e71e_48a0_a4de_185c395cd317);
    const IID_IAUDIO_ENDPOINT_VOLUME: GUID = GUID::from_u128(0x5cdf2c82_841e_4546_9722_0cf74078229a);

    #[repr(C, packed(1))]
    #[derive(Clone, Copy, Default)]
    struct WaveFormatEx {
        w_format_tag: u16,
        n_channels: u16,
        n_samples_per_sec: u32,
        n_avg_bytes_per_sec: u32,
        n_block_align: u16,
        w_bits_per_sample: u16,
        cb_size: u16,
    }

    #[repr(C, packed(1))]
    #[derive(Clone, Copy)]
    struct WaveFormatExtensible {
        format: WaveFormatEx,
        samples: u16,
        dw_channel_mask: u32,
        sub_format: GUID,
    }

    #[repr(C)]
    struct IMMDeviceEnumeratorVtbl {
        base: IUnknown_Vtbl,
        enum_audio_endpoints: unsafe extern "system" fn(*mut c_void, i32, u32, *mut *mut c_void) -> HRESULT,
        get_default_audio_endpoint: unsafe extern "system" fn(*mut c_void, i32, i32, *mut *mut c_void) -> HRESULT,
    }

    #[repr(C)]
    struct IMMDeviceVtbl {
        base: IUnknown_Vtbl,
        activate: unsafe extern "system" fn(*mut c_void, *const GUID, u32, *mut c_void, *mut *mut c_void) -> HRESULT,
    }

    #[repr(C)]
    struct IAudioClientVtbl {
        base: IUnknown_Vtbl,
        initialize: unsafe extern "system" fn(*mut c_void, u32, u32, i64, i64, *const WaveFormatEx, *const GUID) -> HRESULT,
        get_buffer_size: unsafe extern "system" fn(*mut c_void, *mut u32) -> HRESULT,
        get_stream_latency: unsafe extern "system" fn(*mut c_void, *mut i64) -> HRESULT,
        get_current_padding: unsafe extern "system" fn(*mut c_void, *mut u32) -> HRESULT,
        is_format_supported: unsafe extern "system" fn(*mut c_void, u32, *const WaveFormatEx, *mut *mut WaveFormatEx) -> HRESULT,
        get_mix_format: unsafe extern "system" fn(*mut c_void, *mut *mut WaveFormatEx) -> HRESULT,
        get_device_period: unsafe extern "system" fn(*mut c_void, *mut i64, *mut i64) -> HRESULT,
        start: unsafe extern "system" fn(*mut c_void) -> HRESULT,
        stop: unsafe extern "system" fn(*mut c_void) -> HRESULT,
        reset: unsafe extern "system" fn(*mut c_void) -> HRESULT,
        set_event_handle: unsafe extern "system" fn(*mut c_void, *mut c_void) -> HRESULT,
        get_service: unsafe extern "system" fn(*mut c_void, *const GUID, *mut *mut c_void) -> HRESULT,
    }

    #[repr(C)]
    struct IAudioCaptureClientVtbl {
        base: IUnknown_Vtbl,
        get_buffer: unsafe extern "system" fn(*mut c_void, *mut *mut u8, *mut u32, *mut u32, *mut u64, *mut u64) -> HRESULT,
        release_buffer: unsafe extern "system" fn(*mut c_void, u32) -> HRESULT,
        get_next_packet_size: unsafe extern "system" fn(*mut c_void, *mut u32) -> HRESULT,
    }

    #[repr(C)]
    struct IAudioEndpointVolumeVtbl {
        base: IUnknown_Vtbl,
        register_control_change_notify: *const c_void,
        unregister_control_change_notify: *const c_void,
        get_channel_count: *const c_void,
        set_master_volume_level: *const c_void,
        set_master_volume_level_scalar: unsafe extern "system" fn(*mut c_void, f32, *const GUID) -> HRESULT,
        get_master_volume_level: *const c_void,
        get_master_volume_level_scalar: unsafe extern "system" fn(*mut c_void, *mut f32) -> HRESULT,
        set_channel_volume_level: *const c_void,
        set_channel_volume_level_scalar: *const c_void,
        get_channel_volume_level: *const c_void,
        get_channel_volume_level_scalar: *const c_void,
        set_mute: unsafe extern "system" fn(*mut c_void, i32, *const GUID) -> HRESULT,
        get_mute: unsafe extern "system" fn(*mut c_void, *mut i32) -> HRESULT,
    }

    #[link(name = "ole32")]
    extern "system" {
        fn CoInitializeEx(pv_reserved: *mut c_void, dw_coinit: u32) -> HRESULT;
        fn CoUninitialize();
        fn CoCreateInstance(
            rclsid: *const GUID,
            p_unk_outer: *mut c_void,
            dw_cls_context: u32,
            riid: *const GUID,
            ppv: *mut *mut c_void,
        ) -> HRESULT;
        fn CoTaskMemFree(pv: *mut c_void);
    }

    #[link(name = "winmm")]
    extern "system" {
        fn timeBeginPeriod(u_period: u32) -> u32;
        fn timeEndPeriod(u_period: u32) -> u32;
    }

    unsafe fn release_com(ptr: *mut c_void) {
        if !ptr.is_null() {
            let unk = IUnknown::from_raw(ptr);
            drop(unk);
        }
    }

    pub fn get_master_volume() -> Result<(u8, bool), &'static str> {
        endpoint_volume_op(None, None)
    }

    pub fn set_master_volume(level: Option<u8>, muted: Option<bool>) -> Result<(u8, bool), &'static str> {
        endpoint_volume_op(level, muted)
    }

    fn endpoint_volume_op(set_level: Option<u8>, set_mute: Option<bool>) -> Result<(u8, bool), &'static str> {
        unsafe {
            let init_hr = CoInitializeEx(core::ptr::null_mut(), COINIT_MULTITHREADED);
            let mut p_enum: *mut c_void = core::ptr::null_mut();
            let mut p_dev: *mut c_void = core::ptr::null_mut();
            let mut p_vol: *mut c_void = core::ptr::null_mut();
            let res = (|| -> Result<(u8, bool), &'static str> {
                if CoCreateInstance(
                    &CLSID_MMDEVICE_ENUMERATOR,
                    core::ptr::null_mut(),
                    CLSCTX_ALL,
                    &IID_IMMDEVICE_ENUMERATOR,
                    &mut p_enum,
                )
                .is_err()
                    || p_enum.is_null()
                {
                    return Err("Audio enumerator unavailable");
                }
                let enum_vt = *(p_enum as *const *const IMMDeviceEnumeratorVtbl);
                if ((*enum_vt).get_default_audio_endpoint)(p_enum, 0, 0, &mut p_dev).is_err() || p_dev.is_null() {
                    return Err("Default audio device unavailable");
                }
                let dev_vt = *(p_dev as *const *const IMMDeviceVtbl);
                if ((*dev_vt).activate)(
                    p_dev,
                    &IID_IAUDIO_ENDPOINT_VOLUME,
                    CLSCTX_ALL,
                    core::ptr::null_mut(),
                    &mut p_vol,
                )
                .is_err()
                    || p_vol.is_null()
                {
                    return Err("Volume control unavailable");
                }
                let vol_vt = *(p_vol as *const *const IAudioEndpointVolumeVtbl);
                if let Some(lvl) = set_level {
                    let scalar = (lvl.min(100) as f32) / 100.0;
                    let _ = ((*vol_vt).set_master_volume_level_scalar)(p_vol, scalar, core::ptr::null());
                }
                if let Some(m) = set_mute {
                    let _ = ((*vol_vt).set_mute)(p_vol, if m { 1 } else { 0 }, core::ptr::null());
                }
                let mut cur_scalar: f32 = 0.0;
                let mut cur_mute: i32 = 0;
                let _ = ((*vol_vt).get_master_volume_level_scalar)(p_vol, &mut cur_scalar);
                let _ = ((*vol_vt).get_mute)(p_vol, &mut cur_mute);
                let pct = (cur_scalar.clamp(0.0, 1.0) * 100.0).round() as u8;
                Ok((pct, cur_mute != 0))
            })();
            release_com(p_vol);
            release_com(p_dev);
            release_com(p_enum);
            if init_hr.is_ok() {
                CoUninitialize();
            }
            res
        }
    }

    pub fn run_pc_speaker_server(_state: SharedState) {
        let Ok(listener) = TcpListener::bind(("0.0.0.0", AUDIO_OUT_PORT)) else {
            return;
        };
        for stream_res in listener.incoming() {
            let Ok(mut stream) = stream_res else { continue };
            let _ = stream.set_nodelay(true);
            let _ = stream.set_write_timeout(Some(Duration::from_secs(12)));
            std::thread::spawn(move || {
                let mut rx = subscribe_audio_stream();
                let _guard = AudioStreamGuard;
                let my_gen = AUDIO_SESSION_GEN.load(Ordering::SeqCst);
                loop {
                    if PC_AUDIO_STOP_REQ.load(Ordering::Relaxed)
                        || AUDIO_SESSION_GEN.load(Ordering::SeqCst) != my_gen
                    {
                        break;
                    }
                    match rx.blocking_recv() {
                        Ok(chunk) => {
                            if !chunk.is_empty() && stream.write_all(&chunk).is_err() {
                                break;
                            }
                        }
                        Err(broadcast::error::RecvError::Lagged(_)) => continue,
                        Err(broadcast::error::RecvError::Closed) => break,
                    }
                }
            });
        }
    }

    pub fn run_capture_loop(my_gen: u64) {
        unsafe {
            timeBeginPeriod(1);
        }
        let mut no_client_since: Option<Instant> = None;

        while !PC_AUDIO_STOP_REQ.load(Ordering::Relaxed)
            && AUDIO_SESSION_GEN.load(Ordering::SeqCst) == my_gen
        {
            if ACTIVE_CLIENTS.load(Ordering::SeqCst) == 0 {
                let start = *no_client_since.get_or_insert_with(Instant::now);
                // Keep WASAPI hot for 4s after last client disconnects so brief Wi-Fi reconnects are seamless
                if start.elapsed() >= Duration::from_secs(4) {
                    break;
                }
                std::thread::sleep(Duration::from_millis(50));
                continue;
            }
            no_client_since = None;

            // Run WASAPI session; if default audio device changes or glitches, auto-reinitialize cleanly
            let stop_now = stream_wasapi_once(my_gen);
            if stop_now {
                break;
            }
            std::thread::sleep(Duration::from_millis(120));
        }

        unsafe {
            timeEndPeriod(1);
        }
    }

    /// Returns true if capture should permanently exit (stop requested / idle), false if device reset should retry.
    fn stream_wasapi_once(my_gen: u64) -> bool {
        let tx = hub_sender();
        unsafe {
            let init_hr = CoInitializeEx(core::ptr::null_mut(), COINIT_MULTITHREADED);
            let mut p_enum: *mut c_void = core::ptr::null_mut();
            let mut p_dev: *mut c_void = core::ptr::null_mut();
            let mut p_client: *mut c_void = core::ptr::null_mut();
            let mut p_cap: *mut c_void = core::ptr::null_mut();
            let mut p_wfx: *mut WaveFormatEx = core::ptr::null_mut();

            let ok = (|| -> bool {
                if CoCreateInstance(
                    &CLSID_MMDEVICE_ENUMERATOR,
                    core::ptr::null_mut(),
                    CLSCTX_ALL,
                    &IID_IMMDEVICE_ENUMERATOR,
                    &mut p_enum,
                )
                .is_err()
                    || p_enum.is_null()
                {
                    return false;
                }
                let enum_vt = *(p_enum as *const *const IMMDeviceEnumeratorVtbl);
                if ((*enum_vt).get_default_audio_endpoint)(p_enum, 0, 0, &mut p_dev).is_err() || p_dev.is_null() {
                    return false;
                }
                let dev_vt = *(p_dev as *const *const IMMDeviceVtbl);
                if ((*dev_vt).activate)(p_dev, &IID_IAUDIO_CLIENT, CLSCTX_ALL, core::ptr::null_mut(), &mut p_client)
                    .is_err()
                    || p_client.is_null()
                {
                    return false;
                }
                let cl_vt = *(p_client as *const *const IAudioClientVtbl);
                if ((*cl_vt).get_mix_format)(p_client, &mut p_wfx).is_err() || p_wfx.is_null() {
                    return false;
                }
                // 300ms shared loopback buffer absorbs any CPU burst without stuttering
                if ((*cl_vt).initialize)(
                    p_client,
                    AUDCLNT_SHAREMODE_SHARED,
                    AUDCLNT_STREAMFLAGS_LOOPBACK,
                    3_000_000,
                    0,
                    p_wfx,
                    core::ptr::null(),
                )
                .is_err()
                {
                    return false;
                }
                if ((*cl_vt).get_service)(p_client, &IID_IAUDIO_CAPTURE_CLIENT, &mut p_cap).is_err() || p_cap.is_null() {
                    return false;
                }
                if ((*cl_vt).start)(p_client).is_err() {
                    return false;
                }
                true
            })();

            let mut should_exit = false;
            if ok {
                let wfx = *p_wfx;
                let in_rate = wfx.n_samples_per_sec.max(8000);
                let in_ch = wfx.n_channels.max(1) as usize;
                let bits = wfx.w_bits_per_sample;
                let is_float = if wfx.w_format_tag == WAVE_FORMAT_IEEE_FLOAT {
                    true
                } else if wfx.w_format_tag == WAVE_FORMAT_EXTENSIBLE && wfx.cb_size >= 22 {
                    let ext = *(p_wfx as *const WaveFormatExtensible);
                    ext.sub_format.data1 == 3
                } else {
                    false
                };

                let cap_vt = *(p_cap as *const *const IAudioCaptureClientVtbl);
                let cl_vt = *(p_client as *const *const IAudioClientVtbl);

                let out_rate = AUDIO_SAMPLE_RATE as f64;
                let step = (in_rate as f64) / out_rate;
                let mut frac_pos: f64 = 0.0;
                let mut prev_sample: f32 = 0.0;
                // Fixed 20ms frame = 640 samples = 1280 bytes at 32kHz mono 16-bit PCM
                const CHUNK_BYTES: usize = (AUDIO_SAMPLE_RATE as usize / 50) * 2;
                let mut pending: Vec<u8> = Vec::with_capacity(CHUNK_BYTES * 4);
                let mut last_send_at = Instant::now();
                let mut no_client_since: Option<Instant> = None;

                while !PC_AUDIO_STOP_REQ.load(Ordering::Relaxed)
                    && AUDIO_SESSION_GEN.load(Ordering::SeqCst) == my_gen
                {
                    if ACTIVE_CLIENTS.load(Ordering::SeqCst) == 0 {
                        let st = *no_client_since.get_or_insert_with(Instant::now);
                        if st.elapsed() >= Duration::from_secs(4) {
                            should_exit = true;
                            break;
                        }
                    } else {
                        no_client_since = None;
                    }

                    std::thread::sleep(Duration::from_millis(5));
                    let mut pkt_frames: u32 = 0;
                    if ((*cap_vt).get_next_packet_size)(p_cap, &mut pkt_frames).is_err() {
                        break; // Re-initialize on device switch/reset
                    }

                    let mut got_audio = false;
                    while pkt_frames > 0
                        && !PC_AUDIO_STOP_REQ.load(Ordering::Relaxed)
                        && AUDIO_SESSION_GEN.load(Ordering::SeqCst) == my_gen
                    {
                        got_audio = true;
                        let mut data_ptr: *mut u8 = core::ptr::null_mut();
                        let mut num_frames: u32 = 0;
                        let mut flags: u32 = 0;
                        if ((*cap_vt).get_buffer)(
                            p_cap,
                            &mut data_ptr,
                            &mut num_frames,
                            &mut flags,
                            core::ptr::null_mut(),
                            core::ptr::null_mut(),
                        )
                        .is_err()
                        {
                            break;
                        }

                        let n_frames = num_frames as usize;
                        if n_frames > 0 {
                            if (flags & AUDCLNT_BUFFERFLAGS_SILENT) != 0 || data_ptr.is_null() {
                                let out_count = ((n_frames as f64 - frac_pos) / step).ceil().max(0.0) as usize;
                                frac_pos += (out_count as f64) * step - (n_frames as f64);
                                if frac_pos < 0.0 {
                                    frac_pos = 0.0;
                                }
                                prev_sample = 0.0;
                                pending.resize(pending.len() + out_count * 2, 0);
                            } else {
                                let frame_bytes = (wfx.n_block_align as usize).max(in_ch * (bits as usize / 8).max(1));
                                let total_bytes = n_frames * frame_bytes;
                                let slice = core::slice::from_raw_parts(data_ptr, total_bytes);
                                let read_mono = |idx: usize| -> f32 {
                                    let base = idx * frame_bytes;
                                    let mut acc: f32 = 0.0;
                                    if is_float && bits == 32 {
                                        for c in 0..in_ch {
                                            let off = base + c * 4;
                                            acc += f32::from_le_bytes([
                                                slice[off],
                                                slice[off + 1],
                                                slice[off + 2],
                                                slice[off + 3],
                                            ]);
                                        }
                                        acc / (in_ch as f32)
                                    } else if bits == 32 {
                                        for c in 0..in_ch {
                                            let off = base + c * 4;
                                            let s = i32::from_le_bytes([
                                                slice[off],
                                                slice[off + 1],
                                                slice[off + 2],
                                                slice[off + 3],
                                            ]);
                                            acc += (s as f32) / 2_147_483_648.0;
                                        }
                                        acc / (in_ch as f32)
                                    } else if bits == 24 {
                                        for c in 0..in_ch {
                                            let off = base + c * 3;
                                            let raw = ((slice[off] as i32)
                                                | ((slice[off + 1] as i32) << 8)
                                                | ((slice[off + 2] as i32) << 16))
                                                << 8;
                                            acc += ((raw >> 8) as f32) / 8_388_608.0;
                                        }
                                        acc / (in_ch as f32)
                                    } else if bits == 16 {
                                        for c in 0..in_ch {
                                            let off = base + c * 2;
                                            let s = i16::from_le_bytes([slice[off], slice[off + 1]]);
                                            acc += (s as f32) / 32768.0;
                                        }
                                        acc / (in_ch as f32)
                                    } else {
                                        0.0
                                    }
                                };
                                while (frac_pos as usize) < n_frames {
                                    let idx = frac_pos as usize;
                                    let frac = (frac_pos - idx as f64) as f32;
                                    let s0 = if idx == 0 && frac_pos < 1.0 {
                                        prev_sample
                                    } else {
                                        read_mono(idx)
                                    };
                                    let s1 = read_mono((idx + 1).min(n_frames - 1));
                                    let interp = (s0 + (s1 - s0) * frac).clamp(-1.0, 1.0);
                                    let pcm16 = (interp * 32767.0) as i16;
                                    pending.extend_from_slice(&pcm16.to_le_bytes());
                                    frac_pos += step;
                                }
                                prev_sample = read_mono(n_frames - 1);
                                frac_pos -= n_frames as f64;
                                if frac_pos < 0.0 {
                                    frac_pos = 0.0;
                                }
                            }
                        }

                        let _ = ((*cap_vt).release_buffer)(p_cap, num_frames);
                        if ((*cap_vt).get_next_packet_size)(p_cap, &mut pkt_frames).is_err() {
                            break;
                        }
                    }

                    // Flush steady 20ms framed chunks (always even bytes!)
                    while pending.len() >= CHUNK_BYTES {
                        let chunk = pending.drain(..CHUNK_BYTES).collect::<Vec<u8>>();
                        let _ = tx.send(Bytes::from(chunk));
                        last_send_at = Instant::now();
                    }

                    // Exact wall-clock silence pacing when WASAPI loopback goes completely idle
                    if !got_audio && pending.len() < CHUNK_BYTES {
                        let elapsed = last_send_at.elapsed();
                        if elapsed >= Duration::from_millis(20) {
                            let frames = (elapsed.as_millis() / 20).clamp(1, 5) as usize;
                            let need = frames * CHUNK_BYTES;
                            if pending.len() < need {
                                pending.resize(need, 0);
                            }
                            for _ in 0..frames {
                                let chunk = pending.drain(..CHUNK_BYTES).collect::<Vec<u8>>();
                                let _ = tx.send(Bytes::from(chunk));
                            }
                            last_send_at = Instant::now();
                        }
                    }
                }
                let _ = ((*cl_vt).stop)(p_client);
            }

            if !p_wfx.is_null() {
                CoTaskMemFree(p_wfx as *mut c_void);
            }
            release_com(p_cap);
            release_com(p_client);
            release_com(p_dev);
            release_com(p_enum);
            if init_hr.is_ok() {
                CoUninitialize();
            }
            should_exit
        }
    }
}

#[cfg(windows)]
fn run_pc_speaker_server(state: SharedState) {
    win_audio::run_pc_speaker_server(state);
}

#[cfg(windows)]
fn run_capture_loop(my_gen: u64) {
    win_audio::run_capture_loop(my_gen);
}

#[cfg(windows)]
pub fn get_master_volume() -> Result<(u8, bool), &'static str> {
    win_audio::get_master_volume()
}

#[cfg(windows)]
pub fn set_master_volume(level: Option<u8>, muted: Option<bool>) -> Result<(u8, bool), &'static str> {
    win_audio::set_master_volume(level, muted)
}
