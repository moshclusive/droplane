(function () {
  const qs = new URLSearchParams(window.location.search);
  const isHostMode = qs.get("host") === "1" || window.location.hostname === "127.0.0.1" || window.location.hostname === "localhost";

  if (!isHostMode) {
    document.body.classList.add("is-phone");
  }

  let info = null;
  let activeTab = isHostMode ? "send" : "phone-send";
  let selectedLanIdx = 0;
  let tunnelStatus = { installed: false, status: "stopped", url: "", invite_url: "", remote_key: "", error: "" };
  let activeThreadContact = null;
  let authToken = localStorage.getItem("swiftshare_token") || "";
  const urlKeyParam = qs.get("key");
  if (urlKeyParam) {
    authToken = urlKeyParam;
    localStorage.setItem("swiftshare_token", urlKeyParam);
  }
  let deferredInstallPrompt = null;
  let sse = null;
  let lastReceivedPath = "";
  let lastReceivedName = "";
  let qrApkMode = false;
  let pfDev = null;
  let pfDir = "";
  let pfSortMode = "name";
  let pfViewMode = "list";
  const phoneQueue = [];
  let transferSession = null;
  let uploadWorkerBusy = false;
  let sessionTimer = null;
  let lastProgressPaint = 0;
  const IMAGE_EXTS = new Set(["png", "jpg", "jpeg", "webp", "gif", "bmp", "svg"]);
  const VIDEO_EXTS = new Set(["mp4", "webm", "mov", "mkv"]);
  const AUDIO_EXTS = new Set(["mp3", "wav", "ogg", "m4a", "flac"]);
  const TEXT_EXTS = new Set(["txt", "md", "log", "json", "csv", "ini", "yaml", "yml", "toml", "rs", "js", "css", "html"]);

  function getPhoneIdentity() {
    let id = localStorage.getItem("swiftshare_dev_id");
    if (!id) {
      id = "mob-" + Math.random().toString(36).slice(2, 10);
      localStorage.setItem("swiftshare_dev_id", id);
    }
    let name = localStorage.getItem("swiftshare_dev_name");
    if (!name) {
      const ua = navigator.userAgent || "";
      if (/iPhone/i.test(ua)) name = "iPhone";
      else if (/iPad/i.test(ua)) name = "iPad";
      else if (/Android/i.test(ua)) name = "Android Phone";
      else name = "Phone";
      localStorage.setItem("swiftshare_dev_name", name);
    }
    return { id, name, type: "mobile" };
  }

  function playChime() {
    // Receive sound disabled per user preference
    return;
  }

  async function copyTextSafe(text) {
    try {
      if (navigator.clipboard && window.isSecureContext) {
        await navigator.clipboard.writeText(text);
        return true;
      }
    } catch {}
    const ta = document.createElement("textarea");
    ta.value = text;
    ta.style.position = "fixed";
    ta.style.opacity = "0";
    document.body.appendChild(ta);
    ta.select();
    const ok = document.execCommand("copy");
    ta.remove();
    return ok;
  }

  function showToast(msg) {
    const el = document.getElementById("toast");
    el.textContent = msg;
    el.hidden = false;
    clearTimeout(showToast._t);
    showToast._t = setTimeout(() => { el.hidden = true; }, 2000);
  }

  function fmtBytes(b) {
    if (!b || b <= 0) return "0 B";
    const u = ["B", "KB", "MB", "GB", "TB"];
    const i = Math.min(u.length - 1, Math.floor(Math.log(b) / Math.log(1024)));
    return (b / Math.pow(1024, i)).toFixed(i === 0 ? 0 : 1) + " " + u[i];
  }

  function fmtSpeed(bps) {
    if (!bps || bps <= 0) return "";
    return fmtBytes(bps) + "/s";
  }

  function fmtEta(sec) {
    if (!sec || !isFinite(sec) || sec <= 0) return "";
    if (sec < 60) return `${Math.ceil(sec)}s`;
    return `${Math.floor(sec / 60)}m ${Math.ceil(sec % 60)}s`;
  }

  function extOf(name, isDir) {
    if (isDir) return "folder";
    const idx = (name || "").lastIndexOf(".");
    return idx > -1 ? name.slice(idx + 1).toLowerCase() : "";
  }

  function fileTypeSvg(ext, isDir) {
    if (isDir) {
      return `<svg viewBox="0 0 24 24" width="28" height="28" fill="#f59e0b" fill-opacity="0.2" stroke="#d97706" stroke-width="1.8"><path d="M22 19a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h5l2 3h9a2 2 0 0 1 2 2z"/></svg>`;
    }
    if (VIDEO_EXTS.has(ext)) {
      return `<svg viewBox="0 0 24 24" width="26" height="26" fill="none" stroke="#6366f1" stroke-width="1.8"><rect x="2" y="4" width="20" height="16" rx="3"/><path d="m10 9 5 3-5 3V9z" fill="#6366f1"/></svg>`;
    }
    if (AUDIO_EXTS.has(ext)) {
      return `<svg viewBox="0 0 24 24" width="26" height="26" fill="none" stroke="#10b981" stroke-width="1.8"><path d="M9 18V5l12-2v13"/><circle cx="6" cy="18" r="3"/><circle cx="18" cy="16" r="3"/></svg>`;
    }
    if (["zip", "rar", "7z", "tar", "gz"].includes(ext)) {
      return `<svg viewBox="0 0 24 24" width="26" height="26" fill="none" stroke="#ea580c" stroke-width="1.8"><path d="M21 8v13H3V8"/><path d="M1 3h22v5H1z"/><path d="M10 12h4"/></svg>`;
    }
    if (ext === "pdf") {
      return `<svg viewBox="0 0 24 24" width="26" height="26" fill="none" stroke="#dc2626" stroke-width="1.8"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><path d="M14 2v6h6M9 15h6"/></svg>`;
    }
    if (TEXT_EXTS.has(ext) || ["doc", "docx"].includes(ext)) {
      return `<svg viewBox="0 0 24 24" width="26" height="26" fill="none" stroke="#0284c7" stroke-width="1.8"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><path d="M14 2v6h6M8 13h8M8 17h5"/></svg>`;
    }
    return `<svg viewBox="0 0 24 24" width="26" height="26" fill="none" stroke="#64748b" stroke-width="1.8"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><path d="M14 2v6h6"/></svg>`;
  }

  function renderPreviewBox(thumbUrl, ext, isDir) {
    const box = document.createElement("div");
    box.className = "tile-preview";
    if (!isDir && IMAGE_EXTS.has(ext) && thumbUrl) {
      const img = document.createElement("img");
      img.className = "tile-thumb";
      img.src = thumbUrl;
      img.alt = "";
      img.onerror = () => {
        box.innerHTML = fileTypeSvg(ext, isDir);
      };
      box.appendChild(img);
    } else {
      box.innerHTML = fileTypeSvg(ext, isDir);
    }
    const badge = document.createElement("span");
    badge.className = "tile-ext-pill";
    badge.textContent = isDir ? "DIR" : (ext || "FILE").slice(0, 5);
    box.appendChild(badge);
    return box;
  }

  async function api(url, opts = {}) {
    const headers = Object.assign({}, opts.headers || {});
    if (authToken) {
      headers["x-droplane-token"] = authToken;
      headers["x-droplane-key"] = authToken;
    }
    const res = await fetch(url, Object.assign({}, opts, { headers }));
    if (res.status === 401) {
      showToast("Remote invite key required — open the full invite link");
      throw new Error("Unauthorized");
    }
    if (!res.ok) {
      let msg = "Request failed";
      try { const j = await res.json(); if (j.error) msg = j.error; } catch {}
      throw new Error(msg);
    }
    const ct = res.headers.get("content-type") || "";
    return ct.includes("application/json") ? res.json() : res.text();
  }

  function withToken(url) {
    if (!authToken) return url;
    const sep = url.includes("?") ? "&" : "?";
    return `${url}${sep}token=${encodeURIComponent(authToken)}`;
  }

  function applyTheme(theme) {
    const dark = theme === "dark";
    document.documentElement.classList.toggle("dark", dark);
    localStorage.setItem("swiftshare_theme", theme);
    const btn = document.getElementById("btn-toggle-theme");
    if (btn) {
      const label = dark ? "Switch to light theme" : "Switch to dark theme";
      btn.title = label;
      btn.setAttribute("aria-label", label);
      btn.innerHTML = dark
        ? `<svg viewBox="0 0 24 24" width="17" height="17" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="4"/><path d="M12 2v2M12 20v2M4.93 4.93l1.41 1.41M17.66 17.66l1.41 1.41M2 12h2M20 12h2M4.93 19.07l1.41-1.41M17.66 6.34l1.41-1.41"/></svg>`
        : `<svg viewBox="0 0 24 24" width="17" height="17" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z"/></svg>`;
    }
    const quickBtn = document.getElementById("btn-quick-theme");
    if (quickBtn) {
      quickBtn.textContent = dark ? "Light Mode" : "Dark Mode";
      quickBtn.title = dark ? "Switch to light theme" : "Switch to dark theme";
    }
  }

  const NAV_ICONS = {
    receive: `<svg viewBox="0 0 24 24" width="17" height="17" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 3v12"/><path d="m7 10 5 5 5-5"/><path d="M5 20h14"/></svg>`,
    send: `<svg viewBox="0 0 24 24" width="17" height="17" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="m22 2-7 20-4-9-9-4Z"/><path d="M22 2 11 13"/></svg>`,
    chat: `<svg viewBox="0 0 24 24" width="17" height="17" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z"/></svg>`,
    alerts: `<svg viewBox="0 0 24 24" width="17" height="17" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M18 8a6 6 0 0 0-12 0c0 7-3 9-3 9h18s-3-2-3-9"/><path d="M13.73 21a2 2 0 0 1-3.46 0"/></svg>`,
    settings: `<svg viewBox="0 0 24 24" width="17" height="17" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="3"/><path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 0 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 0 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 0 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9c.26.6.77 1 1.51 1H21a2 2 0 0 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z"/></svg>`,
  };

  let lastSeenChatTs = Number(localStorage.getItem("droplane_last_chat_ts") || 0);
  let lastSeenAlertTs = Number(localStorage.getItem("droplane_last_alert_ts") || 0);
  let mediaRecorder = null;
  let audioChunks = [];

  function hasUnreadChat() {
    const myType = isHostMode ? "pc" : "mobile";
    return (info?.clipboard || []).some((c) => c.sender_type !== myType && (c.ts || 0) > lastSeenChatTs);
  }

  function hasUnreadAlerts() {
    return (info?.phone_notifications || []).some((n) => (n.ts || 0) > lastSeenAlertTs);
  }

  function markChatRead() {
    const items = info?.clipboard || [];
    const maxTs = items.reduce((m, c) => Math.max(m, c.ts || 0), lastSeenChatTs);
    if (maxTs > lastSeenChatTs) {
      lastSeenChatTs = maxTs;
      localStorage.setItem("droplane_last_chat_ts", String(lastSeenChatTs));
      renderNav();
      renderClipboard();
    }
    const myType = isHostMode ? "pc" : "mobile";
    if (items.some((c) => !c.read && c.sender_type !== myType)) {
      api("/api/clipboard/read", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ reader_type: myType }),
      }).catch(() => {});
    }
  }

  function markAlertsRead() {
    const items = info?.phone_notifications || [];
    const maxTs = items.reduce((m, n) => Math.max(m, n.ts || 0), lastSeenAlertTs);
    if (maxTs > lastSeenAlertTs) {
      lastSeenAlertTs = maxTs;
      localStorage.setItem("droplane_last_alert_ts", String(lastSeenAlertTs));
      renderNav();
    }
  }

  function openLinkSafely(url) {
    if (isHostMode) {
      api("/api/open-url", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ url }),
      }).catch(() => window.open(url, "_blank", "noopener"));
    } else {
      window.open(url, "_blank", "noopener");
    }
  }

  function appendLinkifiedText(container, text) {
    const re = /(https?:\/\/[^\s<>"']+)/gi;
    let lastIdx = 0;
    let m;
    while ((m = re.exec(text)) !== null) {
      if (m.index > lastIdx) {
        container.appendChild(document.createTextNode(text.slice(lastIdx, m.index)));
      }
      const url = m[1];
      const a = document.createElement("a");
      a.className = "chat-link";
      a.href = url;
      a.textContent = url;
      a.addEventListener("click", (e) => {
        e.preventDefault();
        e.stopPropagation();
        openLinkSafely(url);
      });
      container.appendChild(a);
      lastIdx = re.lastIndex;
    }
    if (lastIdx < text.length) {
      container.appendChild(document.createTextNode(text.slice(lastIdx)));
    }
  }

  function renderNav() {
    const nav = document.getElementById("nav-list");
    const chatUnread = hasUnreadChat();
    const alertsUnread = hasUnreadAlerts();
    const items = isHostMode
      ? [
          { id: "receive", label: "Receive", svg: NAV_ICONS.receive },
          { id: "send", label: "Send", svg: NAV_ICONS.send },
          { id: "chat", label: "Chat", svg: NAV_ICONS.chat, unreadDot: chatUnread },
          { id: "alerts", label: "Messages", svg: NAV_ICONS.alerts, unreadDot: alertsUnread },
          { id: "settings", label: "Settings", svg: NAV_ICONS.settings },
        ]
      : [
          { id: "phone-send", label: "Send", svg: NAV_ICONS.send },
          { id: "phone-receive", label: "Receive", svg: NAV_ICONS.receive, badge: (info?.offers?.length || 0) || null },
          { id: "gallery", label: "Gallery", svg: NAV_ICONS.receive },
          { id: "chat", label: "Chat", svg: NAV_ICONS.chat, unreadDot: chatUnread },
          { id: "phone-settings", label: "Rules", svg: NAV_ICONS.settings },
        ];

    nav.innerHTML = "";
    for (const it of items) {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "nav-btn" + (activeTab === it.id ? " active" : "");
      btn.innerHTML = `${it.svg}<span>${it.label}</span>`
        + (it.badge ? `<span class="nav-badge">${it.badge}</span>` : "")
        + (it.unreadDot ? `<span class="nav-unread-dot" title="Unread message"></span>` : "");
      btn.addEventListener("click", () => switchTab(it.id));
      nav.appendChild(btn);
    }
  }

  function switchTab(tab) {
    activeTab = tab;
    const sessView = document.getElementById("view-transfer-session");
    if (sessView) sessView.hidden = !transferSession;
    for (const v of document.querySelectorAll(".view")) {
      if (v.id === "view-transfer-session") {
        v.hidden = !transferSession;
      } else {
        v.hidden = !!transferSession || v.id !== `view-${tab}`;
      }
    }
    if (!transferSession && tab === "chat") {
      const feed = document.getElementById("clip-list");
      if (feed) feed.scrollTop = feed.scrollHeight;
      setTimeout(() => { if (activeTab === "chat") markChatRead(); }, 1800);
    }
    if (!transferSession && tab === "alerts") {
      setTimeout(() => { if (activeTab === "alerts") markAlertsRead(); }, 1200);
    }
    if (!transferSession && tab === "gallery") {
      loadGallery();
    }
    if (!transferSession && tab === "phone-settings") {
      renderPhoneRules();
      if (typeof refreshInfo === "function") refreshInfo().catch(() => {});
    }
    renderNav();
  }
  window.__switchTab = switchTab;

  async function openPreviewModal(name, ext, previewUrl) {
    const modal = document.getElementById("preview-modal");
    const body = document.getElementById("prev-body");
    document.getElementById("prev-title").textContent = name;
    body.innerHTML = "";

    if (IMAGE_EXTS.has(ext)) {
      const img = document.createElement("img");
      img.src = previewUrl;
      body.appendChild(img);
    } else if (VIDEO_EXTS.has(ext)) {
      const v = document.createElement("video");
      v.src = previewUrl;
      v.controls = true;
      v.autoplay = true;
      body.appendChild(v);
    } else if (AUDIO_EXTS.has(ext)) {
      const a = document.createElement("audio");
      a.src = previewUrl;
      a.controls = true;
      a.autoplay = true;
      a.style.width = "100%";
      body.appendChild(a);
    } else if (ext === "pdf") {
      const fr = document.createElement("iframe");
      fr.src = previewUrl;
      fr.style.width = "100%";
      fr.style.height = "64vh";
      fr.style.border = "none";
      body.appendChild(fr);
    } else if (TEXT_EXTS.has(ext)) {
      const pre = document.createElement("pre");
      pre.textContent = "Loading…";
      body.appendChild(pre);
      fetch(previewUrl).then((r) => r.text()).then((t) => { pre.textContent = t.slice(0, 120000); }).catch(() => { pre.textContent = "Failed"; });
    } else {
      body.innerHTML = `<p class="card-meta">No preview for .${ext || "file"}</p>`;
    }
    modal.hidden = false;
  }

  function renderSelection() {
    const sel = info?.selection || [];
    const total = sel.reduce((a, x) => a + (x.size || 0), 0);
    const totalFiles = sel.reduce((a, x) => a + (x.file_count || 1), 0);
    const summaryText = sel.length > 0
      ? `${totalFiles} file${totalFiles === 1 ? "" : "s"} • ${fmtBytes(total)}`
      : "Drag & drop files or folders here, or pick below";
    const metaEl = document.getElementById("sel-meta");
    if (metaEl) metaEl.textContent = summaryText;
    const metaFilled = document.getElementById("sel-meta-filled");
    if (metaFilled) metaFilled.textContent = summaryText;
    document.getElementById("btn-clear-sel").hidden = sel.length === 0;

    const emptyEl = document.getElementById("pc-picker-empty");
    const filledEl = document.getElementById("pc-picker-filled");
    if (emptyEl) emptyEl.hidden = sel.length > 0;
    if (filledEl) filledEl.hidden = sel.length === 0;

    const box = document.getElementById("sel-tiles");
    if (!box || sel.length === 0) {
      if (box) box.innerHTML = "";
      return;
    }

    box.innerHTML = "";
    for (const item of sel) {
      const tile = document.createElement("div");
      tile.className = "sel-tile";
      tile.title = `${item.name} (${fmtBytes(item.size)})`;

      const prev = renderPreviewBox(`/api/selection/thumb/${encodeURIComponent(item.id)}`, item.ext, item.is_dir);
      const nameEl = document.createElement("span");
      nameEl.className = "sel-tile-name";
      nameEl.textContent = item.name;
      const sizeEl = document.createElement("span");
      sizeEl.className = "sel-tile-size";
      sizeEl.textContent = fmtBytes(item.size);

      const rmBtn = document.createElement("button");
      rmBtn.type = "button";
      rmBtn.className = "sel-tile-rm";
      rmBtn.title = "Remove";
      rmBtn.textContent = "✕";
      rmBtn.addEventListener("click", async (e) => {
        e.stopPropagation();
        const res = await api(`/api/selection/${encodeURIComponent(item.id)}`, { method: "DELETE" });
        info.selection = res.selection;
        renderSelection();
        renderDevices();
        renderNav();
      });

      tile.appendChild(prev);
      tile.appendChild(nameEl);
      tile.appendChild(sizeEl);
      tile.appendChild(rmBtn);

      if (!item.is_dir) {
        tile.addEventListener("click", () => {
          openPreviewModal(item.name, item.ext, `/api/selection/preview/${encodeURIComponent(item.id)}`);
        });
      }
      box.appendChild(tile);
    }
  }

  function renderDevices() {
    const list = document.getElementById("device-list");
    const devs = info?.devices || [];
    const peers = Array.isArray(info?.peer_devices) ? info.peer_devices : [];
    const countChip = document.getElementById("send-dev-count");
    if (countChip) countChip.textContent = String(devs.length + peers.length);
    if (devs.length === 0) {
      list.innerHTML = `
        <div class="device-card">
          <div class="device-left">
            <div class="device-ico">
              <svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" stroke-width="1.9"><rect x="5" y="2" width="14" height="20" rx="2"/><path d="M12 18h.01"/></svg>
            </div>
            <div>
              <div class="device-name">No phone saved</div>
              <div class="device-sub">Connect &amp; approve once to pair</div>
            </div>
          </div>
          <button type="button" class="btn-pill btn-primary" id="btn-empty-qr">Connect</button>
        </div>`;
      list.querySelector("#btn-empty-qr")?.addEventListener("click", openQrModal);
      renderPeers();
      return;
    }

    list.innerHTML = "";
    for (const dev of devs) {
      const card = document.createElement("div");
      card.className = "device-card";
      const iconSvg = dev.device_type === "laptop" || dev.device_type === "pc"
        ? `<svg viewBox="0 0 24 24" width="21" height="21" fill="none" stroke="currentColor" stroke-width="1.9"><rect x="2" y="3" width="20" height="14" rx="2"/><path d="M8 21h8M12 17v4"/></svg>`
        : `<svg viewBox="0 0 24 24" width="21" height="21" fill="none" stroke="currentColor" stroke-width="1.9"><rect x="5" y="2" width="14" height="20" rx="2"/><path d="M12 18h.01"/></svg>`;
      const hasSel = (info?.selection?.length || 0) > 0;
      card.innerHTML = `
        <div class="device-left">
          <div class="device-ico">${iconSvg}</div>
          <div>
            <div class="device-name"></div>
            <div class="device-sub">
              <span class="status-dot ${dev.online ? "online" : ""}"></span>
              <span>${dev.online ? "Online" : "Standby"}</span>
              ${dev.ip ? `<span>• ${dev.ip}</span>` : ""}
              ${dev.paused ? `<span class="paused-tag">Paused</span>` : ""}
            </div>
          </div>
        </div>
        <div class="device-actions">
          <button type="button" class="btn-pill ${dev.camera_sync ? "btn-cam-on" : "btn-cam-off"} btn-xs btn-cam-dev" title="Automatically transfer new camera photos from this phone to PC">${dev.camera_sync ? "● Cam Sync" : "○ Cam Sync"}</button>
          ${dev.online && dev.phone_port > 0 ? `<button type="button" class="btn-pill btn-soft btn-xs btn-browse-dev" title="Browse phone files"><svg viewBox="0 0 24 24" width="13" height="13" fill="none" stroke="currentColor" stroke-width="2"><path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/></svg>Browse Files</button>` : ""}
          <button type="button" class="btn-pill btn-primary btn-send-dev" ${!hasSel ? "disabled" : ""}>${dev.online ? "Send" : "Queue"}</button>
          <button type="button" class="chat-more-btn btn-dev-more" title="More device options" aria-label="More device options">
            <svg viewBox="0 0 24 24" width="16" height="16" fill="currentColor"><circle cx="12" cy="5" r="1.8"/><circle cx="12" cy="12" r="1.8"/><circle cx="12" cy="19" r="1.8"/></svg>
          </button>
        </div>`;
      card.querySelector(".device-name").textContent = dev.name;
      card.querySelector(".btn-cam-dev")?.addEventListener("click", async () => {
        const res = await api("/api/devices/camera-sync", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ id: dev.id, enabled: !dev.camera_sync }),
        }).catch(() => null);
        if (res?.devices) info.devices = res.devices;
        renderDevices();
        showToast(!dev.camera_sync ? `${dev.name}: Cam Sync ON` : `${dev.name}: Cam Sync OFF`);
      });
      card.querySelector(".btn-browse-dev")?.addEventListener("click", () => openPhoneExplorer(dev, ""));
      card.querySelector(".btn-dev-more")?.addEventListener("click", (e) => {
        e.stopPropagation();
        openDevCtxMenu(e.currentTarget, dev);
      });
      card.querySelector(".btn-send-dev").addEventListener("click", async () => {
        try {
          const selSnapshot = (info?.selection || []).slice();
          const res = await api("/api/send", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ target_device_id: dev.id }),
          });
          playChime();
          if (res.offer) {
            info.transfers = info.transfers || [];
            renderTransferLists();
            transferSession = {
              mode: "offer",
              title: "Sending files",
              sub: dev.online ? `Sent to ${dev.name}` : `Queued for ${dev.name} (open phone page to save)`,
              startedAt: performance.now(),
              finishedAt: performance.now(),
              showDetails: false,
              items: selSnapshot.map((s) => ({
                id: s.id,
                name: s.name,
                size: s.size || 0,
                loaded: s.size || 0,
                status: "done",
                statusText: dev.online ? "Sent" : "Queued",
                speed: 0,
                ext: s.ext,
                isDir: !!s.is_dir,
                thumbUrl: IMAGE_EXTS.has(s.ext) ? `/api/selection/thumb/${encodeURIComponent(s.id)}` : null,
              })),
            };
            renderTransferSession();
          }
          showToast(dev.online ? `Sent to ${dev.name}` : `Queued for ${dev.name}`);
        } catch (err) {
          showToast(err.message);
        }
      });
      list.appendChild(card);
    }
    renderPeers();
  }

  function renderPeers() {
    const peerBox = document.getElementById("peer-list");
    if (!peerBox) return;
    const peers = Array.isArray(info?.peer_devices) ? info.peer_devices : [];
    const devs = Array.isArray(info?.devices) ? info.devices : [];
    const countChip = document.getElementById("send-dev-count");
    if (countChip) countChip.textContent = String(devs.length + peers.length);
    if (!isHostMode || peers.length === 0) {
      peerBox.hidden = true;
      peerBox.innerHTML = "";
      return;
    }
    peerBox.hidden = false;
    peerBox.innerHTML = "";
    const hasSel = (info?.selection?.length || 0) > 0;
    for (const peer of peers) {
      const card = document.createElement("div");
      card.className = "device-card";
      const isInternet = (peer.url || "").startsWith("https://");
      card.innerHTML = `
        <div class="device-left">
          <div class="device-ico">
            <svg viewBox="0 0 24 24" width="21" height="21" fill="none" stroke="currentColor" stroke-width="1.9"><rect x="2" y="3" width="20" height="14" rx="2"/><path d="M8 21h8M12 17v4"/></svg>
          </div>
          <div>
            <div class="device-name"></div>
            <div class="device-sub">
              <span class="status-dot online"></span>
              <span>${isInternet ? "Internet Peer PC" : "LAN / VPN PC"}</span>
              <span>• ${peer.url.replace(/^https?:\/\//, "").slice(0, 28)}</span>
            </div>
          </div>
        </div>
        <div class="device-actions">
          <button type="button" class="btn-pill btn-primary btn-send-peer" ${!hasSel ? "disabled" : ""}>Send</button>
          <button type="button" class="icon-btn btn-forget btn-rm-peer" title="Remove PC" aria-label="Remove PC">
            <svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" stroke-width="2"><polyline points="3 6 5 6 21 6"/><path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6"/></svg>
          </button>
        </div>`;
      card.querySelector(".device-name").textContent = peer.name || "Remote PC";
      card.querySelector(".btn-send-peer")?.addEventListener("click", async (ev) => {
        const b = ev.currentTarget;
        b.disabled = true;
        b.textContent = "Sending…";
        try {
          const r = await api("/api/peer/send", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ peer_id: peer.id }),
          });
          showToast(`Sent ${r.sent || 1} file(s) to ${peer.name}`);
        } catch (err) {
          showToast(err.message || "Peer send failed");
        } finally {
          b.disabled = !(info?.selection?.length);
          b.textContent = "Send";
        }
      });
      card.querySelector(".btn-rm-peer")?.addEventListener("click", () => {
        showConfirmModal("Remove PC?", `Remove "${peer.name}" from linked PCs?`, "Remove", async () => {
          const r = await api("/api/peer/remove", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ id: peer.id }),
          });
          if (info) info.peer_devices = r.peers || [];
          renderPeers();
        });
      });
      peerBox.appendChild(card);
    }
  }

  function renderPendingApprovals() {
    const box = document.getElementById("pending-approvals");
    if (!box) return;
    const pend = info?.pending_devices || [];
    if (!isHostMode || pend.length === 0) {
      box.hidden = true;
      box.innerHTML = "";
      return;
    }
    box.hidden = false;
    box.innerHTML = "";
    for (const p of pend) {
      const row = document.createElement("div");
      row.className = "pending-card";
      const txt = document.createElement("div");
      txt.innerHTML = `<strong>Connection Request:</strong> <span></span> <span class="card-meta">(${p.ip || "LAN"})</span>`;
      txt.querySelector("span").textContent = p.name || "Phone";
      const acts = document.createElement("div");
      acts.style.display = "flex";
      acts.style.gap = "8px";
      const okBtn = document.createElement("button");
      okBtn.type = "button";
      okBtn.className = "btn-pill btn-primary btn-xs";
      okBtn.textContent = "Approve & Save";
      okBtn.addEventListener("click", async () => {
        await api("/api/devices/approve", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ id: p.id }),
        });
        showToast(`${p.name} approved & saved`);
        refreshInfo();
      });
      const noBtn = document.createElement("button");
      noBtn.type = "button";
      noBtn.className = "btn-pill btn-soft btn-xs";
      noBtn.textContent = "Reject";
      noBtn.addEventListener("click", async () => {
        await api("/api/devices/reject", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ id: p.id }),
        });
        refreshInfo();
      });
      acts.appendChild(okBtn);
      acts.appendChild(noBtn);
      row.appendChild(txt);
      row.appendChild(acts);
      box.appendChild(row);
    }
  }

  function renderPhoneLocation() {
    const card = document.getElementById("phone-loc-card");
    if (!card) return;
    const loc = info?.last_phone_location;
    if (!isHostMode || !loc || (!loc.lat && !loc.lon)) {
      card.hidden = true;
      return;
    }
    card.hidden = false;
    const lat = Number(loc.lat);
    const lon = Number(loc.lon);
    const mapsUrl = `https://www.google.com/maps?q=${lat},${lon}`;
    const d = 0.008;
    const osmEmbed = `https://www.openstreetmap.org/export/embed.html?bbox=${lon - d}%2C${lat - d}%2C${lon + d}%2C${lat + d}&layer=mapnik&marker=${lat}%2C${lon}`;
    card.innerHTML = `
      <div class="card-head" style="margin-bottom:4px;">
        <div>
          <h3 class="card-title" id="loc-card-title" style="font-size:14px;"></h3>
          <p class="card-meta mono-inline">${lat.toFixed(6)}, ${lon.toFixed(6)} (±${Math.round(loc.accuracy || 0)} m) ${loc.gps_enabled ? "• GPS" : "• Network"}</p>
        </div>
        <div style="display:flex;gap:6px;">
          <button type="button" class="btn-pill btn-soft btn-xs" id="btn-copy-loc">Copy</button>
          <button type="button" class="btn-pill btn-primary btn-xs" id="btn-open-loc-map">Google Maps</button>
        </div>
      </div>
      <iframe class="loc-map-frame" loading="lazy" referrerpolicy="no-referrer" src="${osmEmbed}" title="Phone location map"></iframe>`;
    const locTitle = card.querySelector("#loc-card-title");
    if (locTitle) locTitle.textContent = `Last Phone Location (${loc.device_name || "Phone"})`;
    card.querySelector("#btn-open-loc-map")?.addEventListener("click", () => openLinkSafely(mapsUrl));
    card.querySelector("#btn-copy-loc")?.addEventListener("click", async () => {
      await copyTextSafe(`${lat.toFixed(6)}, ${lon.toFixed(6)}`);
      showToast("Coordinates copied");
    });
  }

  function renderTransferLists() {}

  // Inline Phone Download Progress Bar helper
  async function downloadWithProgress(url, filename, barFill, statusLbl) {
    try {
      const res = await fetch(url);
      if (!res.ok || !res.body) throw new Error("Download failed");
      const total = Number(res.headers.get("content-length")) || 0;
      if (total > 150 * 1024 * 1024) {
        // Huge files fall back directly to native browser download manager
        const a = document.createElement("a");
        a.href = url;
        a.download = filename;
        document.body.appendChild(a);
        a.click();
        a.remove();
        statusLbl.textContent = "Downloading…";
        return;
      }
      const reader = res.body.getReader();
      const chunks = [];
      let loaded = 0;
      const t0 = performance.now();
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        chunks.push(value);
        loaded += value.length;
        const pct = total > 0 ? Math.min(100, Math.round((loaded / total) * 100)) : 50;
        const spd = loaded / Math.max(0.05, (performance.now() - t0) / 1000);
        barFill.style.width = `${pct}%`;
        statusLbl.textContent = `${pct}% • ${fmtSpeed(spd)}`;
      }
      const blob = new Blob(chunks);
      const blobUrl = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = blobUrl;
      a.download = filename;
      document.body.appendChild(a);
      a.click();
      a.remove();
      setTimeout(() => URL.revokeObjectURL(blobUrl), 5000);
      barFill.style.width = "100%";
      barFill.classList.add("done");
      statusLbl.textContent = "Saved → Downloads";
      playChime();
    } catch {
      const a = document.createElement("a");
      a.href = url;
      a.download = filename;
      document.body.appendChild(a);
      a.click();
      a.remove();
    }
  }

  function renderPhoneOffers() {
    const list = document.getElementById("phone-offer-list");
    const clearBtn = document.getElementById("btn-clear-offers");
    const offers = info?.offers || [];
    if (clearBtn) clearBtn.hidden = offers.length === 0;
    if (offers.length === 0) {
      list.innerHTML = `<div class="card card-meta" style="text-align:center;">Waiting for files</div>`;
      return;
    }
    list.innerHTML = "";
    for (const off of offers) {
      const card = document.createElement("div");
      card.className = "card";
      card.innerHTML = `
        <div class="card-head" style="margin-bottom:8px;">
          <div>
            <div class="card-title" style="font-size:15px;">From ${off.sender_name}</div>
            <div class="card-meta">${off.items.length} item(s) • ${fmtBytes(off.total_size)}</div>
          </div>
          <div style="display:flex;gap:6px;align-items:center;">
            ${off.items.length > 1 ? `<a class="btn-pill btn-primary btn-xs" style="text-decoration:none;" href="${withToken(`/api/offer/${off.id}/zip`)}">ZIP All</a>` : ""}
            <button type="button" class="btn-pill btn-soft btn-xs btn-offer-done">✓ Done</button>
          </div>
        </div>`;
      card.querySelector(".btn-offer-done")?.addEventListener("click", async () => {
        await api(`/api/offers/${encodeURIComponent(off.id)}`, { method: "DELETE" }).catch(() => {});
      });
      for (const it of off.items) {
        const row = document.createElement("div");
        row.className = "offer-item-row";
        row.style.flexDirection = "column";
        row.style.alignItems = "stretch";
        row.style.gap = "8px";

        const top = document.createElement("div");
        top.className = "row-between";

        const left = document.createElement("div");
        left.className = "transfer-left";
        const thumbUrl = IMAGE_EXTS.has(it.ext) ? withToken(`/api/offer/${off.id}/thumb/${it.id}`) : null;
        left.appendChild(renderPreviewBox(thumbUrl, it.ext, it.is_dir));
        const infoDiv = document.createElement("div");
        infoDiv.style.minWidth = "0";
        infoDiv.innerHTML = `<div class="transfer-name"></div><div class="card-meta">${fmtBytes(it.size)}${it.is_dir ? ` • ${it.file_count} files` : ""}</div>`;
        infoDiv.querySelector(".transfer-name").textContent = it.name;
        left.appendChild(infoDiv);

        const acts = document.createElement("div");
        acts.style.display = "flex";
        acts.style.gap = "6px";
        acts.style.flexShrink = "0";
        if (!it.is_dir) {
          const pv = document.createElement("button");
          pv.type = "button";
          pv.className = "btn-text";
          pv.textContent = "View";
          pv.addEventListener("click", () => openPreviewModal(it.name, it.ext, withToken(`/api/offer/${off.id}/item/${it.id}?preview=1`)));
          acts.appendChild(pv);
        }

        const progTrack = document.createElement("div");
        progTrack.className = "progress-track";
        progTrack.hidden = true;
        const progFill = document.createElement("div");
        progFill.className = "progress-fill";
        progFill.style.width = "0%";
        progTrack.appendChild(progFill);

        const statusLbl = document.createElement("span");
        statusLbl.className = "card-meta";
        statusLbl.hidden = true;

        const dl = document.createElement("button");
        dl.type = "button";
        dl.className = "btn-pill btn-soft";
        dl.style.padding = "6px 12px";
        dl.style.fontSize = "12px";
        dl.textContent = "Save";
        dl.addEventListener("click", () => {
          progTrack.hidden = false;
          statusLbl.hidden = false;
          downloadWithProgress(
            withToken(`/api/offer/${off.id}/item/${it.id}`),
            it.is_dir ? `${it.name}.zip` : it.name,
            progFill,
            statusLbl
          );
        });
        acts.appendChild(dl);

        top.appendChild(left);
        top.appendChild(acts);
        row.appendChild(top);
        row.appendChild(progTrack);
        row.appendChild(statusLbl);
        card.appendChild(row);
      }
      list.appendChild(card);
    }
    renderPeers();
  }

  function renderPeers() {
    const peerBox = document.getElementById("peer-list");
    if (!peerBox) return;
    const peers = Array.isArray(info?.peer_devices) ? info.peer_devices : [];
    const devs = Array.isArray(info?.devices) ? info.devices : [];
    const countChip = document.getElementById("send-dev-count");
    if (countChip) countChip.textContent = String(devs.length + peers.length);
    if (!isHostMode || peers.length === 0) {
      peerBox.hidden = true;
      peerBox.innerHTML = "";
      return;
    }
    peerBox.hidden = false;
    peerBox.innerHTML = "";
    const hasSel = (info?.selection?.length || 0) > 0;
    for (const peer of peers) {
      const card = document.createElement("div");
      card.className = "device-card";
      const isInternet = (peer.url || "").startsWith("https://");
      card.innerHTML = `
        <div class="device-left">
          <div class="device-ico">
            <svg viewBox="0 0 24 24" width="21" height="21" fill="none" stroke="currentColor" stroke-width="1.9"><rect x="2" y="3" width="20" height="14" rx="2"/><path d="M8 21h8M12 17v4"/></svg>
          </div>
          <div>
            <div class="device-name"></div>
            <div class="device-sub">
              <span class="status-dot online"></span>
              <span>${isInternet ? "Internet Peer PC" : "LAN / VPN PC"}</span>
              <span>• ${peer.url.replace(/^https?:\/\//, "").slice(0, 28)}</span>
            </div>
          </div>
        </div>
        <div class="device-actions">
          <button type="button" class="btn-pill btn-primary btn-send-peer" ${!hasSel ? "disabled" : ""}>Send</button>
          <button type="button" class="icon-btn btn-forget btn-rm-peer" title="Remove PC" aria-label="Remove PC">
            <svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" stroke-width="2"><polyline points="3 6 5 6 21 6"/><path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6"/></svg>
          </button>
        </div>`;
      card.querySelector(".device-name").textContent = peer.name || "Remote PC";
      card.querySelector(".btn-send-peer")?.addEventListener("click", async (ev) => {
        const b = ev.currentTarget;
        b.disabled = true;
        b.textContent = "Sending…";
        try {
          const r = await api("/api/peer/send", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ peer_id: peer.id }),
          });
          showToast(`Sent ${r.sent || 1} file(s) to ${peer.name}`);
        } catch (err) {
          showToast(err.message || "Peer send failed");
        } finally {
          b.disabled = !(info?.selection?.length);
          b.textContent = "Send";
        }
      });
      card.querySelector(".btn-rm-peer")?.addEventListener("click", () => {
        showConfirmModal("Remove PC?", `Remove "${peer.name}" from linked PCs?`, "Remove", async () => {
          const r = await api("/api/peer/remove", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ id: peer.id }),
          });
          if (info) info.peer_devices = r.peers || [];
          renderPeers();
        });
      });
      peerBox.appendChild(card);
    }
  }

  let chatTypeFilter = "all";
  let chatLinkPlatform = "all";

  function extractUrls(text) {
    return (text || "").match(/https?:\/\/[^\s<>"']+/gi) || [];
  }

  function detectLinkPlatform(url) {
    const u = (url || "").toLowerCase();
    if (u.includes("facebook.com") || u.includes("fb.watch") || u.includes("fb.com")) return "facebook";
    if (u.includes("youtube.com") || u.includes("youtu.be")) return "youtube";
    if (u.includes("instagram.com") || u.includes("instagr.am")) return "instagram";
    return "other";
  }

  function itemCategory(c) {
    if (c.kind === "image" || c.kind === "video" || c.kind === "audio" || c.kind === "file") return c.kind;
    if (extractUrls(c.text).length > 0) return "link";
    return "text";
  }

  function renderChatFilters() {
    const bar = document.getElementById("chat-filter-bar");
    const lbar = document.getElementById("chat-link-bar");
    if (!bar) return;
    const types = [
      { id: "all", label: "All" },
      { id: "text", label: "Text" },
      { id: "link", label: "Link" },
      { id: "image", label: "Image" },
      { id: "video", label: "Video" },
      { id: "file", label: "File" },
    ];
    bar.innerHTML = "";
    for (const t of types) {
      const b = document.createElement("button");
      b.type = "button";
      b.className = "filter-chip" + (chatTypeFilter === t.id ? " active" : "");
      b.textContent = t.label;
      b.addEventListener("click", () => {
        chatTypeFilter = t.id;
        renderClipboard();
      });
      bar.appendChild(b);
    }
    if (lbar) {
      lbar.hidden = chatTypeFilter !== "link";
      if (!lbar.hidden) {
        const plats = [
          { id: "all", label: "All Links" },
          { id: "facebook", label: "Facebook" },
          { id: "youtube", label: "YouTube" },
          { id: "instagram", label: "Instagram" },
          { id: "other", label: "Other" },
        ];
        lbar.innerHTML = "";
        for (const p of plats) {
          const b = document.createElement("button");
          b.type = "button";
          b.className = "filter-chip" + (chatLinkPlatform === p.id ? " active" : "");
          b.textContent = p.label;
          b.addEventListener("click", () => {
            chatLinkPlatform = p.id;
            renderClipboard();
          });
          lbar.appendChild(b);
        }
      }
    }
  }

  function renderClipboard() {
    const list = document.getElementById("clip-list");
    if (!list) return;
    renderChatFilters();
    const allItems = (info?.clipboard || []).slice().reverse();
    const pinnedBar = document.getElementById("chat-pinned-bar");
    if (pinnedBar) {
      const pinned = allItems.filter((c) => c.pinned);
      pinnedBar.hidden = pinned.length === 0;
      pinnedBar.innerHTML = "";
      for (const p of pinned) {
        const chip = document.createElement("button");
        chip.type = "button";
        chip.className = "chat-pin-chip";
        chip.textContent = `📌 ${p.text || p.media_name || "Media"}`;
        chip.title = "Copy pinned message";
        chip.addEventListener("click", async () => {
          await copyTextSafe(p.text || "");
          showToast("Copied pinned item");
        });
        pinnedBar.appendChild(chip);
      }
    }

    const q = (document.getElementById("chat-search")?.value || "").trim().toLowerCase();
    const items = allItems.filter((c) => {
      if (
        q &&
        !(c.text || "").toLowerCase().includes(q) &&
        !(c.media_name || "").toLowerCase().includes(q) &&
        !(c.sender_name || "").toLowerCase().includes(q)
      ) {
        return false;
      }
      if (chatTypeFilter !== "all") {
        const cat = itemCategory(c);
        if (cat !== chatTypeFilter) return false;
        if (chatTypeFilter === "link" && chatLinkPlatform !== "all") {
          const urls = extractUrls(c.text);
          if (!urls.some((u) => detectLinkPlatform(u) === chatLinkPlatform)) return false;
        }
      }
      return true;
    });

    if (!items.length) {
      list.innerHTML = `<div class="chat-empty">${q ? "No matching messages" : "No messages yet. Send text, links, photos or voice!"}</div>`;
      return;
    }
    list.innerHTML = "";
    const myType = isHostMode ? "pc" : "mobile";
    let lastDateKey = "";
    for (const c of items) {
      const dtObj = new Date(c.ts || Date.now());
      const dateKey = dtObj.toDateString();
      if (dateKey !== lastDateKey) {
        lastDateKey = dateKey;
        const sep = document.createElement("div");
        sep.className = "chat-date-sep";
        const today = new Date();
        const yest = new Date(Date.now() - 86400000);
        if (dateKey === today.toDateString()) sep.textContent = "Today";
        else if (dateKey === yest.toDateString()) sep.textContent = "Yesterday";
        else sep.textContent = dtObj.toLocaleDateString([], { month: "short", day: "numeric", year: dtObj.getFullYear() !== today.getFullYear() ? "numeric" : undefined });
        list.appendChild(sep);
      }
      const isMe = c.sender_type === myType;
      const isUnread = !isMe && (c.ts || 0) > lastSeenChatTs;
      const msg = document.createElement("div");
      msg.className = "chat-msg " + (isMe ? "me" : "peer") + (isUnread ? " unread" : "");

      const sender = document.createElement("div");
      sender.className = "chat-sender";
      sender.textContent = c.sender_name || (isMe ? "You" : "Peer");
      if (isUnread) {
        const ub = document.createElement("span");
        ub.className = "chat-unread-pill";
        ub.textContent = "NEW";
        sender.appendChild(ub);
      }

      const wrap = document.createElement("div");
      wrap.className = "chat-bubble-wrap";

      const bubble = document.createElement("div");
      bubble.className = "chat-bubble";
      bubble.title = "Select text to copy, or use ⋮ menu";
      if (c.kind === "image" && c.media_url) {
        const img = document.createElement("img");
        img.className = "chat-media-img";
        img.src = withToken(c.media_url);
        img.alt = c.media_name || "Photo";
        img.addEventListener("click", (e) => {
          e.stopPropagation();
          openPreviewModal(c.media_name || "Photo", "png", withToken(c.media_url));
        });
        bubble.appendChild(img);
      } else if (c.kind === "audio" && c.media_url) {
        const aud = document.createElement("audio");
        aud.className = "chat-audio";
        aud.controls = true;
        aud.src = withToken(c.media_url);
        aud.addEventListener("click", (e) => e.stopPropagation());
        bubble.appendChild(aud);
      } else if (c.kind === "video" && c.media_url) {
        const vWrap = document.createElement("div");
        vWrap.className = "chat-vid-poster";
        const vid = document.createElement("video");
        vid.className = "chat-video";
        vid.controls = true;
        vid.playsInline = true;
        vid.preload = "metadata";
        vid.src = withToken(c.media_url);
        vid.addEventListener("click", (e) => e.stopPropagation());
        vid.addEventListener("loadeddata", () => {
          try {
            if (!vid.videoWidth || !vid.videoHeight) return;
            const cv = document.createElement("canvas");
            cv.width = Math.min(320, vid.videoWidth);
            cv.height = Math.round((vid.videoHeight / vid.videoWidth) * cv.width);
            cv.getContext("2d").drawImage(vid, 0, 0, cv.width, cv.height);
            vid.poster = cv.toDataURL("image/jpeg", 0.72);
          } catch {}
        }, { once: true });
        const badge = document.createElement("span");
        badge.className = "chat-vid-badge";
        badge.textContent = "VIDEO";
        vWrap.appendChild(vid);
        vWrap.appendChild(badge);
        bubble.appendChild(vWrap);
      } else if (c.kind === "file" && c.media_url) {
        const card = document.createElement("div");
        card.className = "chat-file-card clickable-file";
        card.title = "Click to open file";
        const ext = extOf(c.media_name || c.text || "", false);
        const iconBox = document.createElement("div");
        iconBox.className = "mini-thumb";
        iconBox.innerHTML = fileTypeSvg(ext, false);
        const meta = document.createElement("div");
        meta.className = "chat-file-meta";
        const nm = document.createElement("div");
        nm.className = "chat-file-name";
        nm.textContent = c.media_name || c.text || "File";
        const hint = document.createElement("div");
        hint.className = "chat-file-sub";
        hint.textContent = isHostMode ? "Click to open" : "Tap to open";
        meta.appendChild(nm);
        meta.appendChild(hint);
        card.appendChild(iconBox);
        card.appendChild(meta);
        card.addEventListener("click", async (e) => {
          e.stopPropagation();
          if (isHostMode) {
            try {
              await api("/api/chat/open", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({ media_url: c.media_url }),
              });
            } catch {
              window.open(withToken(c.media_url), "_blank");
            }
          } else {
            const a = document.createElement("a");
            a.href = withToken(c.media_url);
            a.target = "_blank";
            a.download = c.media_name || "file";
            document.body.appendChild(a);
            a.click();
            a.remove();
          }
        });
        bubble.appendChild(card);
      } else {
        appendRichMarkdownText(bubble, c.text || "");
      }

      const itemUrls = (!c.media_url && c.text) ? extractUrls(c.text) : [];
      if (itemUrls.length > 0) {
        const primaryUrl = itemUrls[0].replace(/[.,;!?]+$/, "");
        const actionsRow = document.createElement("div");
        actionsRow.className = "chat-link-actions";
        actionsRow.style.cssText = "display:flex;gap:6px;margin-top:6px;flex-wrap:wrap;";

        const openBtn = document.createElement("button");
        openBtn.type = "button";
        openBtn.className = "btn-pill btn-soft btn-xs";
        openBtn.textContent = "Open";
        openBtn.title = primaryUrl;
        openBtn.addEventListener("click", (e) => {
          e.stopPropagation();
          openLinkSafely(primaryUrl);
        });

        const copyBtn = document.createElement("button");
        copyBtn.type = "button";
        copyBtn.className = "btn-pill btn-soft btn-xs";
        copyBtn.textContent = "Copy";
        copyBtn.title = "Copy link";
        copyBtn.addEventListener("click", async (e) => {
          e.stopPropagation();
          await copyTextSafe(primaryUrl);
          copyBtn.textContent = "Copied";
          setTimeout(() => { copyBtn.textContent = "Copy"; }, 1400);
        });

        actionsRow.appendChild(openBtn);
        actionsRow.appendChild(copyBtn);
        bubble.appendChild(actionsRow);
      }

      if (c.pinned) {
        const pinTag = document.createElement("span");
        pinTag.className = "chat-pin-indicator";
        pinTag.textContent = "📌 Pinned";
        sender.appendChild(pinTag);
      }

      const moreBtn = document.createElement("button");
      moreBtn.type = "button";
      moreBtn.className = "chat-more-btn";
      moreBtn.title = "More options";
      moreBtn.setAttribute("aria-label", "Message options");
      moreBtn.innerHTML = `<svg viewBox="0 0 24 24" width="16" height="16" fill="currentColor"><circle cx="12" cy="5" r="1.8"/><circle cx="12" cy="12" r="1.8"/><circle cx="12" cy="19" r="1.8"/></svg>`;
      moreBtn.addEventListener("click", (e) => {
        e.stopPropagation();
        openChatCtxMenu(e.currentTarget, c);
      });

      // Long-press on mobile/touch opens the same 3-dot menu
      let lpTimer = null;
      bubble.addEventListener("touchstart", (ev) => {
        const touch = ev.touches?.[0];
        if (!touch) return;
        lpTimer = setTimeout(() => {
          openChatCtxMenuAt(touch.clientX, touch.clientY, c);
        }, 480);
      }, { passive: true });
      bubble.addEventListener("touchend", () => { if (lpTimer) clearTimeout(lpTimer); lpTimer = null; }, { passive: true });
      bubble.addEventListener("touchmove", () => { if (lpTimer) clearTimeout(lpTimer); lpTimer = null; }, { passive: true });

      wrap.appendChild(bubble);
      wrap.appendChild(moreBtn);

      const tm = document.createElement("div");
      tm.className = "chat-time";
      const timeStr = new Date(c.ts).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });
      if (isMe) {
        tm.innerHTML = `${timeStr}<span class="chat-ticks${c.read ? " read" : ""}" title="${c.read ? "Read" : "Sent"}">${c.read ? "✓✓" : "✓"}</span>`;
      } else {
        tm.textContent = timeStr;
      }

      if (!isMe) msg.appendChild(sender);
      msg.appendChild(wrap);
      msg.appendChild(tm);
      list.appendChild(msg);
    }
    list.scrollTop = list.scrollHeight;
  }

  let alertViewTab = "sms";
  function renderAlerts() {
    const list = document.getElementById("alerts-list");
    if (!list) return;
    const subEl = document.getElementById("alerts-subtitle");
    const q = (document.getElementById("alerts-search")?.value || "").trim().toLowerCase();
    const allSms = Array.isArray(info?.sms_messages) ? info.sms_messages : [];
    const allNotifs = Array.isArray(info?.phone_notifications) ? info.phone_notifications : [];
    if (subEl) {
      subEl.textContent = `${allSms.length} SMS • ${allNotifs.length} live notification${allNotifs.length === 1 ? "" : "s"}`;
    }
    if (alertViewTab === "sms") {
      const sms = allSms.filter((m) => {
        if (!q) return true;
        return `${m.contact_name || ""} ${m.address || ""} ${m.body || ""}`.toLowerCase().includes(q);
      });
      if (!sms.length) {
        list.innerHTML = `<div class="chat-empty">${q ? "No matching SMS messages." : "No synced SMS messages yet. Open DropLane on your phone, allow SMS access, and tap ↻ Sync."}</div>`;
        return;
      }
      list.innerHTML = "";
      for (const m of sms) {
        const card = document.createElement("div");
        card.className = "alert-card" + (m.msg_type === 2 ? " sms-sent" : "");
        const top = document.createElement("div");
        top.className = "alert-top";
        const pill = document.createElement("span");
        pill.className = "alert-app-pill";
        const who = m.contact_name || m.address || "Unknown";
        pill.textContent = m.msg_type === 2 ? `Sent → ${who}` : who;
        const tm = document.createElement("span");
        tm.className = "alert-time";
        tm.textContent = m.ts ? new Date(m.ts).toLocaleString([], { month: "short", day: "numeric", hour: "2-digit", minute: "2-digit" }) : "";
        top.appendChild(pill);
        top.appendChild(tm);
        const body = document.createElement("div");
        body.className = "alert-body";
        body.textContent = m.body || "";
        card.appendChild(top);
        card.appendChild(body);
        list.appendChild(card);
      }
      return;
    }
    if (alertViewTab === "threads") {
      if (!allSms.length) {
        list.innerHTML = `<div class="chat-empty">No SMS threads yet. Tap ↻ Sync with your phone connected.</div>`;
        return;
      }
      if (activeThreadContact) {
        const threadMsgs = allSms
          .filter((m) => (m.contact_name || m.address || "Unknown") === activeThreadContact)
          .slice()
          .reverse();
        list.innerHTML = "";
        const backBtn = document.createElement("button");
        backBtn.type = "button";
        backBtn.className = "btn-pill btn-soft btn-xs";
        backBtn.style.alignSelf = "flex-start";
        backBtn.textContent = `← Back to contacts (${activeThreadContact})`;
        backBtn.addEventListener("click", () => {
          activeThreadContact = null;
          renderAlerts();
        });
        list.appendChild(backBtn);
        for (const m of threadMsgs) {
          const card = document.createElement("div");
          card.className = "alert-card" + (m.msg_type === 2 ? " sms-sent" : "");
          const top = document.createElement("div");
          top.className = "alert-top";
          const pill = document.createElement("span");
          pill.className = "alert-app-pill";
          pill.textContent = m.msg_type === 2 ? "You" : activeThreadContact;
          const tm = document.createElement("span");
          tm.className = "alert-time";
          tm.textContent = m.ts ? new Date(m.ts).toLocaleString([], { month: "short", day: "numeric", hour: "2-digit", minute: "2-digit" }) : "";
          top.appendChild(pill);
          top.appendChild(tm);
          const body = document.createElement("div");
          body.className = "alert-body";
          body.textContent = m.body || "";
          card.appendChild(top);
          card.appendChild(body);
          list.appendChild(card);
        }
        list.scrollTop = list.scrollHeight;
        return;
      }
      const map = new Map();
      for (const m of allSms) {
        const key = m.contact_name || m.address || "Unknown";
        if (q && !`${key} ${m.body || ""}`.toLowerCase().includes(q)) continue;
        if (!map.has(key)) map.set(key, { who: key, latest: m, count: 0 });
        map.get(key).count += 1;
      }
      list.innerHTML = "";
      for (const entry of map.values()) {
        const card = document.createElement("div");
        card.className = "alert-card sms-thread-row";
        const top = document.createElement("div");
        top.className = "alert-top";
        const pill = document.createElement("span");
        pill.className = "alert-app-pill";
        pill.textContent = `${entry.who} (${entry.count})`;
        const tm = document.createElement("span");
        tm.className = "alert-time";
        tm.textContent = entry.latest.ts ? new Date(entry.latest.ts).toLocaleString([], { month: "short", day: "numeric", hour: "2-digit", minute: "2-digit" }) : "";
        top.appendChild(pill);
        top.appendChild(tm);
        const body = document.createElement("div");
        body.className = "alert-body";
        body.textContent = entry.latest.body || "";
        card.appendChild(top);
        card.appendChild(body);
        card.addEventListener("click", () => {
          activeThreadContact = entry.who;
          renderAlerts();
        });
        list.appendChild(card);
      }
      return;
    }
    const items = allNotifs.filter((n) => {
      if (!q) return true;
      return `${n.app || ""} ${n.title || ""} ${n.text || ""}`.toLowerCase().includes(q);
    });
    if (!items.length) {
      list.innerHTML = `<div class="chat-empty">No live notifications yet.</div>`;
      return;
    }
    list.innerHTML = "";
    for (const n of items) {
      const card = document.createElement("div");
      card.className = "alert-card"
        + (n.kind === "missed_call" ? " missed-call" : "")
        + (n.otp ? " otp-card" : "");

      const top = document.createElement("div");
      top.className = "alert-top";
      const pill = document.createElement("span");
      pill.className = "alert-app-pill" + (n.kind === "missed_call" ? " missed" : "");
      pill.textContent = n.kind === "missed_call" ? "Missed Call" : (n.otp ? `${n.app || "SMS"} • OTP` : (n.app || "Phone"));
      const tm = document.createElement("span");
      tm.className = "alert-time";
      tm.textContent = n.ts ? new Date(n.ts).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" }) : "";
      top.appendChild(pill);
      top.appendChild(tm);
      card.appendChild(top);

      if (n.title) {
        const ttl = document.createElement("div");
        ttl.className = "alert-title";
        ttl.textContent = n.title;
        card.appendChild(ttl);
      }
      if (n.text) {
        const txt = document.createElement("div");
        txt.className = "alert-text";
        txt.textContent = n.text;
        card.appendChild(txt);
      }
      if (n.otp) {
        const act = document.createElement("div");
        act.className = "alert-actions";
        const cBtn = document.createElement("button");
        cBtn.type = "button";
        cBtn.className = "btn-pill btn-primary btn-xs";
        cBtn.textContent = `Copy OTP (${n.otp})`;
        cBtn.addEventListener("click", async () => {
          await copyTextSafe(n.otp);
          showToast(`OTP ${n.otp} copied`);
        });
        act.appendChild(cBtn);
        card.appendChild(act);
      }
      list.appendChild(card);
    }
    renderPeers();
  }

  function renderPeers() {
    const peerBox = document.getElementById("peer-list");
    if (!peerBox) return;
    const peers = Array.isArray(info?.peer_devices) ? info.peer_devices : [];
    const devs = Array.isArray(info?.devices) ? info.devices : [];
    const countChip = document.getElementById("send-dev-count");
    if (countChip) countChip.textContent = String(devs.length + peers.length);
    if (!isHostMode || peers.length === 0) {
      peerBox.hidden = true;
      peerBox.innerHTML = "";
      return;
    }
    peerBox.hidden = false;
    peerBox.innerHTML = "";
    const hasSel = (info?.selection?.length || 0) > 0;
    for (const peer of peers) {
      const card = document.createElement("div");
      card.className = "device-card";
      const isInternet = (peer.url || "").startsWith("https://");
      card.innerHTML = `
        <div class="device-left">
          <div class="device-ico">
            <svg viewBox="0 0 24 24" width="21" height="21" fill="none" stroke="currentColor" stroke-width="1.9"><rect x="2" y="3" width="20" height="14" rx="2"/><path d="M8 21h8M12 17v4"/></svg>
          </div>
          <div>
            <div class="device-name"></div>
            <div class="device-sub">
              <span class="status-dot online"></span>
              <span>${isInternet ? "Internet Peer PC" : "LAN / VPN PC"}</span>
              <span>• ${peer.url.replace(/^https?:\/\//, "").slice(0, 28)}</span>
            </div>
          </div>
        </div>
        <div class="device-actions">
          <button type="button" class="btn-pill btn-primary btn-send-peer" ${!hasSel ? "disabled" : ""}>Send</button>
          <button type="button" class="icon-btn btn-forget btn-rm-peer" title="Remove PC" aria-label="Remove PC">
            <svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" stroke-width="2"><polyline points="3 6 5 6 21 6"/><path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6"/></svg>
          </button>
        </div>`;
      card.querySelector(".device-name").textContent = peer.name || "Remote PC";
      card.querySelector(".btn-send-peer")?.addEventListener("click", async (ev) => {
        const b = ev.currentTarget;
        b.disabled = true;
        b.textContent = "Sending…";
        try {
          const r = await api("/api/peer/send", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ peer_id: peer.id }),
          });
          showToast(`Sent ${r.sent || 1} file(s) to ${peer.name}`);
        } catch (err) {
          showToast(err.message || "Peer send failed");
        } finally {
          b.disabled = !(info?.selection?.length);
          b.textContent = "Send";
        }
      });
      card.querySelector(".btn-rm-peer")?.addEventListener("click", () => {
        showConfirmModal("Remove PC?", `Remove "${peer.name}" from linked PCs?`, "Remove", async () => {
          const r = await api("/api/peer/remove", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ id: peer.id }),
          });
          if (info) info.peer_devices = r.peers || [];
          renderPeers();
        });
      });
      peerBox.appendChild(card);
    }
  }

  function renderShutdownBanner() {
    const banner = document.getElementById("shutdown-banner");
    const txt = document.getElementById("shutdown-banner-txt");
    const shutAt = Number(info?.shutdown_at_ms || 0);
    const remMs = shutAt > Date.now() ? shutAt - Date.now() : 0;
    if (remMs > 0) {
      const totalSec = Math.ceil(remMs / 1000);
      const mm = String(Math.floor(totalSec / 60)).padStart(2, "0");
      const ss = String(totalSec % 60).padStart(2, "0");
      if (txt) txt.textContent = `Auto-Shutdown ON • ${mm}:${ss}`;
      if (banner) banner.hidden = false;
    } else {
      if (info && info.shutdown_at_ms) info.shutdown_at_ms = null;
      if (banner) banner.hidden = true;
    }
  }

  function renderAudioBanner() {
    const banner = document.getElementById("audio-banner");
    const txt = document.getElementById("audio-banner-txt");
    const spk = !!info?.pc_audio_active;
    if (banner && txt) {
      if (spk) {
        txt.textContent = "Wireless Audio ON (PC Audio → Phone)";
        banner.hidden = false;
      } else {
        banner.hidden = true;
      }
    }
  }

  function renderPhoneBattery() {
    const pill = document.getElementById("recv-battery-pill");
    if (!pill) return;
    const batt = info?.phone_battery;
    if (batt && batt.level !== null && batt.level !== undefined) {
      const lvl = Number(batt.level);
      const chg = !!batt.charging;
      const icoSvg = chg
        ? `<svg viewBox="0 0 24 24" width="12" height="12" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" style="vertical-align:-1px;margin-right:3px;"><polygon points="13 2 3 14 12 14 11 22 21 10 12 10 13 2"/></svg>`
        : `<svg viewBox="0 0 24 24" width="13" height="13" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" style="vertical-align:-2px;margin-right:3px;"><rect x="2" y="7" width="18" height="10" rx="2"/><line x1="22" y1="10" x2="22" y2="14"/></svg>`;
      pill.innerHTML = `${icoSvg}${lvl}%`;
      pill.classList.toggle("low-batt", lvl <= 30 && !chg);
      pill.hidden = false;
    } else {
      pill.hidden = true;
    }
  }

  function renderSettings() {
    if (!info) return;
    const rawDevName = (info.device_name || "").trim();
    const hasEmoji = /[\u{1F300}-\u{1FAFF}\u{2600}-\u{27BF}]/u.test(rawDevName);
    document.getElementById("set-device-name").value = (!rawDevName || hasEmoji) ? (info.hostname || "PC") : rawDevName;
    document.getElementById("set-save-dir").textContent = info.save_dir || "";
    const selRec = document.getElementById("set-recent-folders");
    const recs = info.recent_folders || [];
    if (recs.length > 1) {
      selRec.hidden = false;
      selRec.innerHTML = "";
      for (const f of recs) {
        const opt = document.createElement("option");
        opt.value = f;
        opt.textContent = f;
        opt.selected = f === info.save_dir;
        selRec.appendChild(opt);
      }
    } else {
      selRec.hidden = true;
    }
    document.getElementById("set-auto-accept").checked = !!info.auto_accept;
    document.getElementById("set-skip-dupes").checked = info.skip_duplicates !== false;
    const soundEl = document.getElementById("set-sound");
    if (soundEl) soundEl.checked = !!info.sound_enabled;
    const otpChatEl = document.getElementById("set-otp-auto-chat");
    if (otpChatEl) otpChatEl.checked = info.otp_auto_chat !== false;
    const retEl = document.getElementById("set-chat-retention");
    if (retEl) retEl.value = String(info.chat_media_retention_days ?? 7);
    const mirEl = document.getElementById("set-mirror-enabled");
    if (mirEl) mirEl.checked = !!info.mirror_sync_enabled;
    const mirDirEl = document.getElementById("set-mirror-dir");
    if (mirDirEl) mirDirEl.textContent = info.mirror_sync_dir || "No folder selected";
    const mirOpenBtn = document.getElementById("btn-open-mirror-dir");
    if (mirOpenBtn) mirOpenBtn.hidden = !info.mirror_sync_dir;
    const mirPill = document.getElementById("mirror-status-pill");
    if (mirPill) {
      const on = !!info.mirror_sync_enabled && !!info.mirror_sync_dir;
      mirPill.textContent = on ? "Active" : (info.mirror_sync_enabled ? "Pick Folder" : "Off");
      mirPill.className = "mirror-status-pill" + (on ? " on" : (info.mirror_sync_enabled ? " warn" : ""));
    }
    const remoteEl = document.getElementById("set-remote-url");
    if (remoteEl && document.activeElement !== remoteEl) remoteEl.value = info.remote_url || "";
    const qrRemoteEl = document.getElementById("qr-remote-url-input");
    if (qrRemoteEl && document.activeElement !== qrRemoteEl) qrRemoteEl.value = info.remote_invite_url || info.remote_url || "";
    const syncCntEl = document.getElementById("set-synced-count");
    if (syncCntEl) {
      const cnt = info.synced_photos_count || 0;
      syncCntEl.textContent = cnt > 0 ? `${cnt} photo${cnt === 1 ? "" : "s"} saved in Camera Photos` : "No camera photos synced yet";
    }
    renderTunnelUi();
    renderFolderRules();
    const subEl = document.getElementById("set-use-subfolder");
    if (subEl) subEl.checked = info.use_droplane_subfolder !== false;
    const autoStartEl = document.getElementById("set-autostart");
    if (autoStartEl) autoStartEl.checked = !!info.auto_start_enabled;
    const modeEl = document.getElementById("set-sendto-mode");
    if (modeEl) modeEl.value = info.sendto_mode || "device_only";
    const smartSort = document.getElementById("set-smart-sort");
    if (smartSort) smartSort.checked = !!info.auto_sort_files;
    const autoUnzip = document.getElementById("set-auto-unzip");
    if (autoUnzip) autoUnzip.checked = !!info.auto_unzip;
    const autoLinks = document.getElementById("set-auto-links");
    if (autoLinks) autoLinks.checked = !!info.auto_open_links;
    const remPower = document.getElementById("set-remote-power");
    if (remPower) remPower.checked = !!info.allow_remote_power;
    document.getElementById("recv-pc-name").textContent = info.device_name || "PC";
    document.getElementById("recv-save-path").textContent = info.save_dir || "";
    const lan = (info.lan_urls && info.lan_urls[0]) ? info.lan_urls[0].replace("http://", "") : "Ready";
    document.getElementById("conn-badge").textContent = lan;
    const ipPill = document.getElementById("recv-ip-pill");
    if (ipPill) ipPill.textContent = lan;

    const paused = !!info.receive_paused;
    document.getElementById("view-receive")?.classList.toggle("paused-ui", paused);
    const aura = document.getElementById("recv-aura");
    if (aura) aura.classList.toggle("paused", paused);
    const stPill = document.getElementById("recv-state-pill");
    if (stPill) {
      stPill.textContent = paused ? "Paused (Permission blocked)" : "Ready to receive";
      stPill.classList.toggle("warn", paused);
    }
    const pauseBtn = document.getElementById("btn-recv-pause");
    if (pauseBtn) pauseBtn.textContent = paused ? "▶ Resume Receiving" : "⏸ Pause Receiving";
  }

  function renderAll() {
    if (!info) return;
    applyTheme(info.theme || localStorage.getItem("swiftshare_theme") || "light");
    renderNav();
    renderClipboard();
    renderShutdownBanner();
    renderAudioBanner();
    renderPhoneBattery();
    renderPendingApprovals();
    renderPhoneLocation();
    if (isHostMode) {
      renderSelection();
      renderDevices();
      renderTransferLists();
      renderAlerts();
      renderSettings();
    } else {
      const me = getPhoneIdentity();
      document.getElementById("mobile-pc-name").textContent = info.device_name || "PC";
      document.getElementById("phone-target-pc").textContent = info.device_name || "PC";
      const ipHost = (info.lan_urls && info.lan_urls[0]) ? info.lan_urls[0].replace("http://", "") : "LAN";
      const ipBadge = document.getElementById("phone-target-ip");
      if (ipBadge) ipBadge.textContent = ipHost;
      const selfName = document.getElementById("phone-self-name");
      if (selfName) selfName.textContent = me.name;
      const selfBadge = document.getElementById("phone-self-ip-badge");
      if (selfBadge) selfBadge.textContent = `Connected • ${info.device_name || "PC"}`;
      const isStandalone = window.matchMedia?.("(display-mode: standalone)")?.matches || window.navigator.standalone === true;
      const btnSavePc = document.getElementById("btn-save-pc");
      if (btnSavePc) btnSavePc.hidden = !!isStandalone;
      if (info.pc_volume) {
        const vs = document.getElementById("web-pc-volume");
        const vp = document.getElementById("web-pc-volume-pct");
        if (vs && document.activeElement !== vs) vs.value = String(info.pc_volume.level ?? 50);
        if (vp) vp.textContent = info.pc_volume.muted ? "Muted" : `${info.pc_volume.level ?? 50}%`;
      }
      const kaBtn = document.getElementById("btn-keep-awake-toggle");
      if (kaBtn) {
        kaBtn.dataset.power = info.keep_awake ? "keep_awake_off" : "keep_awake_on";
        kaBtn.textContent = info.keep_awake ? "☕ Awake: ON" : "☕ Keep Awake";
        kaBtn.classList.toggle("btn-primary", !!info.keep_awake);
        kaBtn.classList.toggle("btn-soft", !info.keep_awake);
      }
      renderPhoneOffers();
      renderPhoneRules();
    }
    if (transferSession) renderTransferSession();
  }

  async function refreshInfo() {
    info = await api("/api/info");
    if (isHostMode && info.active_tab_hint && !refreshInfo._didHint) {
      refreshInfo._didHint = true;
      activeTab = info.active_tab_hint;
    }
    // If phone opens shortcut and unseen files are waiting from PC, jump straight to Receive!
    if (!isHostMode && info.offers && info.offers.length > 0) {
      const newestId = info.offers[0].id;
      const lastSeen = localStorage.getItem("swiftshare_last_offer");
      if (newestId && newestId !== lastSeen) {
        localStorage.setItem("swiftshare_last_offer", newestId);
        activeTab = "phone-receive";
      }
    }
    switchTab(activeTab);
    renderAll();
  }

  function connectSse() {
    if (sse) sse.close();
    const me = isHostMode
      ? { id: info?.pc_id || "pc-host", name: info?.device_name || "PC", type: "pc" }
      : getPhoneIdentity();
    const url = withToken(`/api/events?device_id=${encodeURIComponent(me.id)}&name=${encodeURIComponent(me.name)}&type=${me.type}`);
    sse = new EventSource(url);
    sse.onopen = () => {
      const dot = document.getElementById("mobile-status-dot");
      if (dot) dot.classList.add("online");
      const sub = document.getElementById("mobile-pc-sub");
      if (sub) sub.textContent = "Connected";
    };
    sse.onerror = () => {
      const dot = document.getElementById("mobile-status-dot");
      if (dot) dot.classList.remove("online");
      const sub = document.getElementById("mobile-pc-sub");
      if (sub) sub.textContent = "Reconnecting…";
    };
    sse.onmessage = (ev) => {
      try {
        const msg = JSON.parse(ev.data);
        if (msg.event === "devices_updated" && info) {
          info.devices = msg.data.devices || [];
          renderDevices();
        } else if (msg.event === "selection_updated" && info) {
          info.selection = msg.data.selection || [];
          renderSelection();
          renderDevices();
          renderNav();
        } else if (msg.event === "transfers_updated" && info) {
          info.transfers = msg.data.transfers || [];
          renderTransferLists();
          if (isHostMode) syncHostReceiveSession(info.transfers);
        } else if (msg.event === "clipboard_updated" && info) {
          info.clipboard = msg.data.items || [];
          renderClipboard();
          renderNav();
        } else if (msg.event === "phone_pull_progress" && isHostMode) {
          updatePhonePullProgressUi(msg.data);
        } else if (msg.event === "phone_notifs_updated" && info) {
          info.phone_notifications = msg.data.notifications || [];
          if (isHostMode) {
            renderAlerts();
            const latest = msg.data?.latest;
            if (latest && info.otp_auto_chat !== false && !latest.otp) {
              showPhoneMsgPopup(latest.app || "Phone Message", `${latest.title ? latest.title + ": " : ""}${latest.text || ""}`, "");
            }
          }
          renderNav();
        } else if (msg.event === "power_updated" && info) {
          info.shutdown_at_ms = msg.data?.shutdown_at_ms || null;
          renderShutdownBanner();
          if (msg.data?.message) showToast(msg.data.message);
        } else if (msg.event === "tunnel_updated") {
          tunnelStatus = msg.data || tunnelStatus;
          if (tunnelStatus.url && info) {
            info.remote_url = tunnelStatus.url;
            info.remote_invite_url = tunnelStatus.invite_url || tunnelStatus.url;
          }
          renderTunnelUi();
        } else if (msg.event === "peers_updated" && info) {
          info.peer_devices = msg.data?.peers || [];
          renderPeers();
        } else if (msg.event === "battery_updated" && info) {
          info.phone_battery = { level: msg.data?.level, charging: !!msg.data?.charging };
          renderPhoneBattery();
        } else if (msg.event === "battery_low" && isHostMode) {
          playChime();
          showToast(`⚠️ Phone battery low (${msg.data?.level ?? 30}%)! Plug in charger.`);
        } else if (msg.event === "battery_full" && isHostMode) {
          playChime();
          showToast(`🔋 Phone fully charged (100%)! Unplug charger.`);
        } else if (msg.event === "otp_detected" && isHostMode) {
          if (msg.data?.otp) showPhoneMsgPopup(`OTP from ${msg.data.app || "SMS"}`, msg.data.otp, msg.data.otp);
        } else if (msg.event === "sms_updated" && info) {
          info.sms_messages = msg.data?.messages || [];
          renderAlerts();
        } else if (msg.event === "audio_updated" && info) {
          info.pc_audio_active = !!msg.data?.pc_audio_active;
          renderAudioBanner();
        } else if (msg.event === "pending_devices_updated" && info) {
          info.pending_devices = msg.data?.pending || [];
          renderPendingApprovals();
        } else if (msg.event === "phone_location" && info) {
          info.last_phone_location = msg.data?.location || null;
          renderPhoneLocation();
        } else if (msg.event === "settings_updated" && info) {
          let dirty = false;
          if (msg.data?.save_dir) {
            info.save_dir = msg.data.save_dir;
            dirty = true;
          }
          if (msg.data?.remote_url !== undefined) {
            info.remote_url = msg.data.remote_url;
            dirty = true;
          }
          if (msg.data?.synced_photos_count !== undefined) {
            info.synced_photos_count = msg.data.synced_photos_count;
            dirty = true;
          }
          if (msg.data?.mirror_sync_dir !== undefined) {
            info.mirror_sync_dir = msg.data.mirror_sync_dir;
            dirty = true;
          }
          if (Array.isArray(msg.data?.folder_rules)) {
            info.folder_rules = msg.data.folder_rules;
            renderFolderRules();
            renderPhoneRules();
            dirty = true;
          }
          if (msg.data?.theme === "light" || msg.data?.theme === "dark") {
            info.theme = msg.data.theme;
            applyTheme(msg.data.theme);
          }
          if (dirty) {
            renderSettings();
            if (!isHostMode) renderPhoneRules();
          }
        } else if (msg.event === "offers_updated" && info) {
          info.offers = msg.data.offers || [];
          renderPhoneOffers();
          renderNav();
        } else if (msg.event === "receive_done" && isHostMode) {
          playChime();
          lastReceivedPath = msg.data?.saved_path || lastReceivedPath;
          lastReceivedName = msg.data?.name || lastReceivedName;
          const setRecvThumb = () => {
            const img = document.getElementById("recv-modal-thumb");
            if (!img) return;
            const ext = extOf(lastReceivedName || "", false);
            if (lastReceivedPath && IMAGE_EXTS.has(ext)) {
              img.src = `/api/received/thumb?path=${encodeURIComponent(lastReceivedPath)}`;
              img.hidden = false;
            } else {
              img.hidden = true;
              img.removeAttribute("src");
            }
          };
          if (transferSession && transferSession.mode === "receive") {
            const matched = transferSession.items.find((it) => it.status === "receiving" && (!msg.data?.name || it.name.endsWith(msg.data.name) || it.name === msg.data.name));
            if (matched) {
              matched.status = "done";
              matched.loaded = matched.size;
              matched.savedPath = msg.data?.saved_path || "";
              if (msg.data?.saved_path && IMAGE_EXTS.has(matched.ext)) {
                matched.thumbUrl = `/api/received/thumb?path=${encodeURIComponent(msg.data.saved_path)}`;
              }
            }
            if (transferSession.items.every((it) => it.status !== "receiving")) {
              transferSession.finishedAt = transferSession.finishedAt || performance.now();
              if (lastReceivedPath) {
                setRecvThumb();
                document.getElementById("recv-modal-desc").textContent = lastReceivedName || "Do you want to open the received file?";
                document.getElementById("recv-done-modal").hidden = false;
              }
            }
            renderTransferSession();
          } else {
            showToast(`Saved: ${msg.data?.name || "file"}`);
            if (lastReceivedPath) {
              setRecvThumb();
              document.getElementById("recv-modal-desc").textContent = lastReceivedName || "Do you want to open the received file?";
              document.getElementById("recv-done-modal").hidden = false;
            }
          }
        } else if (msg.event === "offer_created" && info) {
          const offer = msg.data.offer;
          if (offer) {
            info.offers = [offer, ...(info.offers || [])].slice(0, 20);
            localStorage.setItem("swiftshare_last_offer", offer.id);
            renderPhoneOffers();
            renderNav();
            if (!isHostMode) {
              playChime();
              switchTab("phone-receive");
              const autoDl = document.getElementById("phone-auto-dl")?.checked;
              if (autoDl && offer.items?.length) {
                const a = document.createElement("a");
                a.href = offer.items.length === 1
                  ? withToken(`/api/offer/${offer.id}/item/${offer.items[0].id}`)
                  : withToken(`/api/offer/${offer.id}/zip`);
                a.download = "";
                document.body.appendChild(a);
                a.click();
                a.remove();
              }
            }
          }
        } else if (msg.event === "settings_updated") {
          refreshInfo();
        } else if (msg.event === "ping") {
          playChime();
          showToast(`Ping from ${msg.data?.from || "device"}!`);
        } else if (msg.event === "offer_rejected") {
          showToast(`${msg.data?.reason || "Permission not granted"} — ${msg.data?.device_name || "Phone"}`);
        }
      } catch {}
    };
  }

  // ---- QR Connect Modal (Classic 184px card) ----
  function drawQrToImg(matrix) {
    const n = matrix.length;
    const quiet = 2;
    const scale = 8;
    const total = (n + quiet * 2) * scale;
    const canvas = document.createElement("canvas");
    canvas.width = total;
    canvas.height = total;
    const ctx = canvas.getContext("2d");
    ctx.fillStyle = "#ffffff";
    ctx.fillRect(0, 0, total, total);
    ctx.fillStyle = "#0f172a";
    for (let r = 0; r < n; r++) {
      for (let c = 0; c < n; c++) {
        if (matrix[r][c] === 1) {
          ctx.fillRect((c + quiet) * scale, (r + quiet) * scale, scale, scale);
        }
      }
    }
    const img = document.createElement("img");
    img.alt = "QR Code";
    img.src = canvas.toDataURL("image/png");
    return img;
  }

  async function updateQrView() {
    if (!info) return;
    const entries = [];
    for (const u of (info.lan_urls || [])) {
      entries.push({ label: u.replace(/^https?:\/\//, ""), url: u });
    }
    for (const u of (info.tailscale_urls || [])) {
      entries.push({ label: `Tailscale (${u.replace(/^https?:\/\//, "")})`, url: u });
    }
    const remoteInv = tunnelStatus?.status === "running"
      ? (tunnelStatus.invite_url || tunnelStatus.url)
      : (info.remote_invite_url || info.remote_url || "");
    if (remoteInv) {
      entries.push({ label: "Internet Link", url: remoteInv });
    }
    if (selectedLanIdx >= entries.length) selectedLanIdx = 0;

    const ipListEl = document.getElementById("qr-ip-list");
    if (entries.length > 1) {
      ipListEl.hidden = false;
      ipListEl.innerHTML = "";
      entries.forEach((ent, idx) => {
        const b = document.createElement("button");
        b.type = "button";
        b.className = "qr-tab" + (idx === selectedLanIdx ? " active" : "");
        b.textContent = ent.label;
        b.addEventListener("click", () => {
          selectedLanIdx = idx;
          updateQrView();
        });
        ipListEl.appendChild(b);
      });
    } else {
      ipListEl.hidden = true;
    }

    const url = entries[selectedLanIdx]?.url || "";
    document.getElementById("qr-url-input").value = url;
    if (!url) return;

    const data = await fetch(`/api/qr?format=json&text=${encodeURIComponent(url)}`).then((r) => r.json());
    const box = document.getElementById("qr-svg-box");
    box.innerHTML = "";
    if (data && Array.isArray(data.matrix)) {
      box.appendChild(drawQrToImg(data.matrix));
    }
  }

  function openQrModal() {
    qrApkMode = false;
    const apkBtn = document.getElementById("btn-qr-apk");
    if (apkBtn) apkBtn.textContent = "Switch QR to Android APK Download";
    document.getElementById("qr-modal").hidden = false;
    fetchTunnelStatus();
    updateQrView();
  }

  // ---- LocalSend-style Transfer Session View + High-Speed Sequential XHR Streamer ----
  function syncHostReceiveSession(transfers) {
    const active = (transfers || []).filter((t) => t.status === "receiving");
    if (!transferSession && active.length === 0) return;

    if (!transferSession || transferSession.mode !== "receive") {
      transferSession = {
        mode: "receive",
        title: "Receiving files",
        sub: `Save to folder: ${info?.save_dir || ""}`,
        startedAt: performance.now(),
        finishedAt: null,
        showDetails: false,
        items: [],
      };
    }

    for (const t of transfers || []) {
      const existing = transferSession.items.find((it) => it.id === t.id);
      if (existing) {
        existing.loaded = t.status === "done" || t.status === "skipped" ? t.total : (t.progress || existing.loaded);
        existing.size = t.total || existing.size;
        existing.speed = t.speed_bps || 0;
        existing.status = t.status === "receiving" ? "receiving" : (t.status || "done");
        if (t.saved_path && IMAGE_EXTS.has(existing.ext)) {
          existing.thumbUrl = `/api/received/thumb?path=${encodeURIComponent(t.saved_path)}`;
        }
      } else if (t.status === "receiving") {
        const ext = extOf(t.filename, false);
        transferSession.items.push({
          id: t.id,
          name: t.filename,
          size: t.total || 0,
          loaded: t.progress || 0,
          status: "receiving",
          speed: t.speed_bps || 0,
          ext,
          isDir: false,
          thumbUrl: null,
        });
        transferSession.finishedAt = null;
      }
    }

    const anyRunning = transferSession.items.some((it) => it.status === "receiving" || it.status === "queued");
    if (!anyRunning && transferSession.items.length > 0) {
      transferSession.finishedAt = transferSession.finishedAt || performance.now();
    }
    renderTransferSession();
  }

  async function closeTransferSession() {
    const wasOfferSend = transferSession && transferSession.mode === "offer";
    if (transferSession) {
      for (const it of transferSession.items) {
        if (it.xhr && (it.status === "uploading" || it.status === "queued")) {
          it.cancelled = true;
          try { it.xhr.abort(); } catch {}
        }
        if (it.objectUrl) {
          try { URL.revokeObjectURL(it.objectUrl); } catch {}
        }
      }
    }
    transferSession = null;
    phoneQueue.length = 0;
    uploadWorkerBusy = false;
    if (sessionTimer) {
      clearInterval(sessionTimer);
      sessionTimer = null;
    }
    if (wasOfferSend && isHostMode) {
      await api("/api/selection", { method: "DELETE" }).catch(() => {});
      if (info) info.selection = [];
    }
    switchTab(activeTab);
    renderAll();
  }

  function renderTransferSession() {
    if (!transferSession) {
      switchTab(activeTab);
      return;
    }

    for (const v of document.querySelectorAll(".view")) {
      v.hidden = v.id !== "view-transfer-session";
    }

    document.getElementById("session-title").textContent = transferSession.title;
    document.getElementById("session-sub").textContent = transferSession.sub || "";

    const list = document.getElementById("session-list");
    list.innerHTML = "";
    let totalBytes = 0;
    let totalLoaded = 0;
    let doneCount = 0;
    let activeSpeed = 0;
    let anyActive = false;

    for (const item of transferSession.items) {
      const sz = Math.max(0, item.size || 0);
      totalBytes += sz;
      const isDone = item.status === "done" || item.status === "skipped";
      const isErr = item.status === "error" || item.status === "cancelled";
      if (isDone) {
        doneCount++;
        totalLoaded += sz;
      } else if (!isErr) {
        anyActive = true;
        totalLoaded += Math.min(sz, item.loaded || 0);
        if (item.speed > 0) activeSpeed = item.speed;
      }

      const pct = sz > 0 ? Math.min(100, Math.round(((isDone ? sz : item.loaded || 0) / sz) * 100)) : (isDone ? 100 : 0);
      const row = document.createElement("div");
      row.className = "session-row";

      const prev = document.createElement("div");
      prev.className = "mini-thumb";
      if (item.thumbUrl) {
        const img = document.createElement("img");
        img.src = item.thumbUrl;
        img.alt = "";
        prev.appendChild(img);
      } else {
        prev.innerHTML = fileTypeSvg(item.ext || "", !!item.isDir);
      }

      const infoBox = document.createElement("div");
      infoBox.className = "session-row-info";

      let statusLabel = item.statusText || "";
      let statusCls = "session-row-status";
      if (!statusLabel) {
        if (item.status === "done") statusLabel = "Done";
        else if (item.status === "skipped") statusLabel = "Skipped (already exists)";
        else if (item.status === "queued") { statusLabel = "Queued"; statusCls += " muted"; }
        else if (item.status === "cancelled") { statusLabel = "Cancelled"; statusCls += " muted"; }
        else if (item.status === "error") { statusLabel = item.error || "Failed"; statusCls += " err"; }
        else statusLabel = `${pct}%${item.speed ? ` • ${fmtSpeed(item.speed)}` : ""}${item.eta > 0 ? ` • ${fmtEta(item.eta)}` : ""}`;
      }

      infoBox.innerHTML = `
        <div class="session-row-top">
          <span class="session-row-name"></span>
          <span class="session-row-size">${fmtBytes(sz)}</span>
        </div>
        ${isDone || isErr ? `<div class="${statusCls}"></div>` : `
          <div class="progress-track"><div class="progress-fill" style="width:${pct}%"></div></div>
          <div class="${statusCls}"></div>
        `}
      `;
      infoBox.querySelector(".session-row-name").textContent = item.relPath || item.name;
      infoBox.querySelector(`.${statusCls.split(" ")[0]}`).textContent = statusLabel;

      row.appendChild(prev);
      row.appendChild(infoBox);
      list.appendChild(row);
    }

    const totalPct = totalBytes > 0 ? Math.min(100, Math.round((totalLoaded / totalBytes) * 100)) : (anyActive ? 0 : 100);
    const elapsedSec = Math.max(0, Math.floor(((transferSession.finishedAt || performance.now()) - transferSession.startedAt) / 1000));
    const mm = Math.floor(elapsedSec / 60);
    const ss = String(elapsedSec % 60).padStart(2, "0");

    const statusEl = document.getElementById("session-status-label");
    statusEl.textContent = anyActive ? `Total progress (${mm}:${ss})` : "Finished";

    document.getElementById("session-summary-meta").textContent =
      `${doneCount} / ${transferSession.items.length}` + (anyActive && activeSpeed > 0 ? ` • ${fmtSpeed(activeSpeed)}` : "");

    const barEl = document.getElementById("session-bar");
    barEl.style.width = `${totalPct}%`;
    barEl.classList.toggle("done", !anyActive);

    const detailsEl = document.getElementById("session-details");
    detailsEl.hidden = !transferSession.showDetails;
    if (transferSession.showDetails) {
      const avgSpeed = elapsedSec > 0 ? totalLoaded / elapsedSec : activeSpeed;
      detailsEl.innerHTML = `
        <div>Files: <strong>${doneCount} / ${transferSession.items.length}</strong></div>
        <div>Size: <strong>${fmtBytes(totalLoaded)} / ${fmtBytes(totalBytes)}</strong></div>
        <div>Speed: <strong>${fmtSpeed(anyActive ? activeSpeed : avgSpeed)}</strong></div>
      `;
    }

    const showRecvActions = !anyActive && isHostMode && transferSession.mode === "receive";
    const btnOpen = document.getElementById("btn-session-open");
    const btnFolder = document.getElementById("btn-session-folder");
    if (btnOpen) btnOpen.hidden = !(showRecvActions && lastReceivedPath);
    if (btnFolder) btnFolder.hidden = !showRecvActions;

    document.getElementById("btn-session-cancel").hidden = !anyActive;
    document.getElementById("btn-session-done").hidden = anyActive;

    if (anyActive && !sessionTimer) {
      sessionTimer = setInterval(() => {
        if (transferSession) renderTransferSession();
        else { clearInterval(sessionTimer); sessionTimer = null; }
      }, 500);
    } else if (!anyActive && sessionTimer) {
      clearInterval(sessionTimer);
      sessionTimer = null;
    }
  }

  async function streamUploadSingleFile(entry) {
    const me = getPhoneIdentity();
    let resumeOffset = 0;
    try {
      const chkQ = new URLSearchParams({
        rel: entry.relPath || entry.file.name,
        size: String(entry.size),
        device_id: me.id,
        sender: me.name,
      });
      const chkResp = await fetch(withToken(`/api/upload/check?${chkQ.toString()}`), {
        headers: authToken ? { "x-droplane-token": authToken } : {},
      });
      const chk = await chkResp.json().catch(() => null);
      if (chkResp.status === 403 || (chk && chk.error === "Permission not granted")) {
        entry.status = "error";
        entry.error = chk?.error || "Permission not granted";
        showToast(entry.error);
        return;
      }
      if (chk && chk.skipped) {
        entry.status = "skipped";
        entry.loaded = entry.size;
        return;
      }
      const offResp = await api(`/api/upload/offset?rel=${encodeURIComponent(entry.relPath || entry.file.name)}&size=${entry.size}`).catch(() => null);
      if (offResp && offResp.offset > 0 && offResp.offset < entry.size) {
        resumeOffset = offResp.offset;
        entry.loaded = resumeOffset;
      }
    } catch {}

    return new Promise((resolve) => {
      entry.status = "uploading";
      const q = new URLSearchParams({
        name: entry.file.name,
        rel: entry.relPath || entry.file.name,
        size: String(entry.size),
        offset: String(resumeOffset),
        device_id: me.id,
        sender: me.name,
      });
      const url = withToken(`/api/upload/stream?${q.toString()}`);
      const xhr = new XMLHttpRequest();
      entry.xhr = xhr;
      const started = performance.now();

      xhr.open("POST", url, true);
      if (authToken) xhr.setRequestHeader("x-droplane-token", authToken);

      xhr.upload.onprogress = (ev) => {
        if (!ev.lengthComputable || entry.cancelled) return;
        entry.loaded = resumeOffset + ev.loaded;
        const dt = Math.max(0.05, (performance.now() - started) / 1000);
        entry.speed = Math.round(ev.loaded / dt);
        entry.eta = entry.speed > 0 ? Math.max(0, (entry.size - entry.loaded) / entry.speed) : 0;
        const now = performance.now();
        if (now - lastProgressPaint > 85) {
          lastProgressPaint = now;
          renderTransferSession();
        }
      };

      xhr.onload = () => {
        entry.xhr = null;
        if (entry.cancelled) {
          entry.status = "cancelled";
          resolve();
          return;
        }
        try {
          const res = JSON.parse(xhr.responseText || "{}");
          if (xhr.status >= 200 && xhr.status < 300 && res.ok) {
            entry.status = res.skipped ? "skipped" : "done";
            entry.loaded = entry.size;
            entry.speed = res.speed_bps || entry.speed;
          } else {
            entry.status = "error";
            entry.error = res.error || `HTTP ${xhr.status}`;
          }
        } catch {
          entry.status = xhr.status >= 200 && xhr.status < 300 ? "done" : "error";
          entry.loaded = entry.size;
        }
        resolve();
      };

      xhr.onerror = () => {
        entry.xhr = null;
        entry.status = entry.cancelled ? "cancelled" : "error";
        entry.error = "Network error";
        resolve();
      };

      xhr.onabort = () => {
        entry.xhr = null;
        entry.status = "cancelled";
        resolve();
      };

      xhr.send(resumeOffset > 0 ? entry.file.slice(resumeOffset) : entry.file);
    });
  }

  async function processPhoneUploadQueue() {
    if (uploadWorkerBusy) return;
    uploadWorkerBusy = true;
    while (true) {
      const next = phoneQueue.find((it) => it.status === "queued" && !it.cancelled);
      if (!next) break;
      await streamUploadSingleFile(next);
      renderTransferSession();
    }
    uploadWorkerBusy = false;
    if (transferSession && transferSession.items.every((it) => it.status !== "queued" && it.status !== "uploading")) {
      transferSession.finishedAt = performance.now();
      playChime();
      renderTransferSession();
    }
  }

  function enqueuePhoneFiles(fileList) {
    const arr = Array.from(fileList || []);
    if (!arr.length) return;
    if (!transferSession || transferSession.mode !== "send") {
      transferSession = {
        mode: "send",
        title: "Sending files",
        sub: `To: ${info?.device_name || "PC"}`,
        startedAt: performance.now(),
        finishedAt: null,
        showDetails: false,
        items: [],
      };
    } else {
      transferSession.finishedAt = null;
    }

    for (const f of arr) {
      const ext = extOf(f.name, false);
      const objectUrl = IMAGE_EXTS.has(ext) ? URL.createObjectURL(f) : null;
      const entry = {
        id: Math.random().toString(36).slice(2),
        file: f,
        name: f.name,
        relPath: f.webkitRelativePath || f.name,
        size: f.size,
        loaded: 0,
        speed: 0,
        eta: 0,
        ext,
        isDir: false,
        thumbUrl: objectUrl,
        objectUrl,
        cancelled: false,
        status: "queued",
      };
      phoneQueue.push(entry);
      transferSession.items.push(entry);
    }
    renderTransferSession();
    processPhoneUploadQueue();
  }

  // ---- Ctrl+V Screenshot Paste on PC ----
  if (isHostMode) {
    window.addEventListener("paste", async (e) => {
      const tag = (document.activeElement?.tagName || "").toLowerCase();
      if (tag === "input" || tag === "textarea") return;
      const items = e.clipboardData?.items;
      if (!items) return;
      for (const it of items) {
        if (it.kind === "file") {
          const f = it.getAsFile();
          if (f) {
            const stamp = new Date().toISOString().replace(/[:.]/g, "-").slice(0, 19);
            const name = f.name && f.name !== "image.png" ? f.name : `Screenshot_${stamp}.png`;
            const q = new URLSearchParams({ name, rel: name, size: String(f.size), sender: info?.device_name || "PC" });
            const comp = await fetch(withToken(`/api/upload/stream?${q.toString()}`), {
              method: "POST",
              body: f,
            }).then((r) => r.json()).catch(() => ({}));
            if (comp.saved_path) {
              const res = await api("/api/selection/add-paths", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({ paths: [comp.saved_path] }),
              });
              info.selection = res.selection;
              switchTab("send");
              renderSelection();
              renderDevices();
              showToast(`Pasted ${name}`);
            }
          }
        }
      }
    });
  }

  // ---- Wire Events ----
  async function pickPcFiles() {
    const res = await api("/api/selection/pick-files", { method: "POST" });
    info.selection = res.selection;
    renderSelection();
    renderDevices();
    renderNav();
  }
  async function pickPcFolder() {
    const res = await api("/api/selection/pick-folder", { method: "POST" });
    info.selection = res.selection;
    renderSelection();
    renderDevices();
    renderNav();
  }

  document.getElementById("btn-sel-files")?.addEventListener("click", pickPcFiles);
  document.getElementById("btn-hero-files")?.addEventListener("click", pickPcFiles);
  document.getElementById("btn-sel-folder")?.addEventListener("click", pickPcFolder);
  document.getElementById("btn-hero-folder")?.addEventListener("click", pickPcFolder);

  document.getElementById("btn-hero-paste")?.addEventListener("click", async () => {
    let added = false;
    try {
      const items = await navigator.clipboard.read();
      for (const item of items) {
        const imgType = item.types.find((t) => t.startsWith("image/"));
        if (imgType) {
          const blob = await item.getType(imgType);
          const ext = imgType.split("/")[1] || "png";
          const stamp = new Date().toISOString().replace(/[:.]/g, "-").slice(0, 19);
          const name = `Pasted_${stamp}.${ext}`;
          const q = new URLSearchParams({ name, rel: name, size: String(blob.size), sender: info?.device_name || "PC" });
          const comp = await fetch(withToken(`/api/upload/stream?${q.toString()}`), { method: "POST", body: blob }).then((r) => r.json()).catch(() => ({}));
          if (comp.saved_path) {
            const res = await api("/api/selection/add-paths", {
              method: "POST",
              headers: { "Content-Type": "application/json" },
              body: JSON.stringify({ paths: [comp.saved_path] }),
            });
            info.selection = res.selection;
            renderSelection();
            renderDevices();
            renderNav();
            showToast(`Pasted ${name}`);
            added = true;
          }
        }
      }
    } catch {}
    if (!added) {
      try {
        await api("/api/clipboard/push-pc", { method: "POST" });
        showToast("Clipboard text sent to Live Clipboard");
      } catch {
        showToast("Copy an image or press Ctrl+V to paste");
      }
    }
  });

  if (isHostMode) {
    const dropCard = document.getElementById("pc-selection-card");
    dropCard?.addEventListener("dragover", (e) => {
      e.preventDefault();
      dropCard.classList.add("drag-over");
    });
    dropCard?.addEventListener("dragleave", () => {
      dropCard.classList.remove("drag-over");
    });
    dropCard?.addEventListener("drop", async (e) => {
      e.preventDefault();
      dropCard.classList.remove("drag-over");
      const files = Array.from(e.dataTransfer?.files || []);
      if (!files.length) return;
      const saved = [];
      for (const f of files) {
        const q = new URLSearchParams({ name: f.name, rel: f.name, size: String(f.size), sender: info?.device_name || "PC" });
        const comp = await fetch(withToken(`/api/upload/stream?${q.toString()}`), { method: "POST", body: f }).then((r) => r.json()).catch(() => ({}));
        if (comp.saved_path) saved.push(comp.saved_path);
      }
      if (saved.length) {
        const res = await api("/api/selection/add-paths", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ paths: saved }),
        });
        info.selection = res.selection;
        renderSelection();
        renderDevices();
        renderNav();
        showToast(`Added ${saved.length} file(s)`);
      }
    });
  }

  document.getElementById("btn-clear-sel")?.addEventListener("click", async () => {
    await api("/api/selection", { method: "DELETE" });
    info.selection = [];
    renderSelection();
    renderDevices();
    renderNav();
  });

  document.getElementById("btn-open-qr")?.addEventListener("click", openQrModal);
  document.getElementById("btn-qr-inline")?.addEventListener("click", openQrModal);
  document.getElementById("btn-recv-qr")?.addEventListener("click", openQrModal);
  document.getElementById("btn-close-qr")?.addEventListener("click", () => {
    document.getElementById("qr-modal").hidden = true;
  });
  document.getElementById("btn-refresh-devs")?.addEventListener("click", async () => {
    const btn = document.getElementById("btn-refresh-devs");
    if (btn) btn.disabled = true;
    showToast("Scanning Wi-Fi for phones...");
    try {
      const res = await api("/api/discovery/scan", { method: "POST" });
      if (res?.devices) {
        info.devices = res.devices;
        renderDevices();
      }
      showToast(res?.found > 0 ? `Found ${res.found} phone(s)` : "Scan complete");
    } catch {
      await refreshInfo();
    } finally {
      if (btn) btn.disabled = false;
    }
  });

  document.getElementById("btn-copy-qr")?.addEventListener("click", async () => {
    await copyTextSafe(document.getElementById("qr-url-input").value);
    showToast("Copied");
  });

  document.getElementById("btn-open-save-dir")?.addEventListener("click", async () => {
    try {
      const r = await api("/api/open-save-dir", { method: "POST" });
      if (r && r.ok === false) showToast(r.error || "Could not open folder");
    } catch (err) {
      showToast(err?.message || "Could not open folder");
    }
  });

  document.getElementById("btn-recv-pause")?.addEventListener("click", async () => {
    if (!info) return;
    const next = !info.receive_paused;
    await api("/api/settings", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ receive_paused: next }),
    });
    info.receive_paused = next;
    renderSettings();
    showToast(next ? "Receiving paused" : "Receiving active");
  });

  document.getElementById("btn-close-prev")?.addEventListener("click", () => {
    document.getElementById("preview-modal").hidden = true;
    document.getElementById("prev-body").innerHTML = "";
  });

  function autoResizeChatInput(el) {
    if (!el) return;
    el.style.height = "auto";
    el.style.height = Math.min(150, Math.max(38, el.scrollHeight)) + "px";
    el.style.overflowY = el.scrollHeight > 150 ? "auto" : "hidden";
  }
  const clipInpEl = document.getElementById("clip-input");
  clipInpEl?.addEventListener("input", () => autoResizeChatInput(clipInpEl));

  document.getElementById("btn-send-clip")?.addEventListener("click", async () => {
    const inp = document.getElementById("clip-input");
    const text = inp.value.replace(/\r\n/g, "\n").replace(/\r/g, "\n");
    if (!text.trim()) return;
    const me = isHostMode ? { name: info?.device_name || "PC", type: "pc" } : getPhoneIdentity();
    const payload = { text, sender_name: me.name, sender_type: me.type };
    try {
      if (!navigator.onLine) throw new Error("offline");
      await api("/api/clipboard", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(payload),
      });
    } catch {
      queueOfflineMessage(payload);
      showToast("Offline: message queued to sync");
    }
    inp.value = "";
    autoResizeChatInput(inp);
  });
  document.getElementById("clip-input")?.addEventListener("keydown", (e) => {
    if (e.key === "Enter" && !e.shiftKey) {
      e.preventDefault();
      document.getElementById("btn-send-clip").click();
    }
  });
  document.getElementById("btn-clear-clip")?.addEventListener("click", () => {
    showConfirmModal(
      "Delete all chat?",
      "This will permanently delete every message and shared attachment in your chat history.",
      "Delete All",
      async () => {
        await api("/api/clipboard", { method: "DELETE" });
        showToast("Chat deleted");
      }
    );
  });

  document.getElementById("btn-clear-offers")?.addEventListener("click", async () => {
    await api("/api/offers", { method: "DELETE" }).catch(() => {});
  });

  document.getElementById("btn-session-open")?.addEventListener("click", async () => {
    if (!lastReceivedPath) {
      showToast("No received file path available");
      return;
    }
    try {
      const r = await api("/api/open-file", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ path: lastReceivedPath, reveal: false }),
      });
      if (r && r.ok === false) showToast(r.error || "Could not open file");
    } catch (err) {
      showToast(err?.message || "Could not open file");
    }
  });
  document.getElementById("btn-session-folder")?.addEventListener("click", async () => {
    try {
      const r = lastReceivedPath
        ? await api("/api/open-file", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ path: lastReceivedPath, reveal: true }),
          })
        : await api("/api/open-save-dir", { method: "POST" });
      if (r && r.ok === false) showToast(r.error || "Could not open folder");
    } catch (err) {
      showToast(err?.message || "Could not open folder");
    }
  });
  document.getElementById("btn-recv-modal-open")?.addEventListener("click", async () => {
    document.getElementById("recv-done-modal").hidden = true;
    if (!lastReceivedPath) {
      showToast("No received file path available");
      return;
    }
    try {
      const r = await api("/api/open-file", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ path: lastReceivedPath, reveal: false }),
      });
      if (r && r.ok === false) showToast(r.error || "Could not open file");
    } catch (err) {
      showToast(err?.message || "Could not open file");
    }
  });
  document.getElementById("btn-recv-modal-folder")?.addEventListener("click", async () => {
    document.getElementById("recv-done-modal").hidden = true;
    try {
      const r = lastReceivedPath
        ? await api("/api/open-file", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ path: lastReceivedPath, reveal: true }),
          })
        : await api("/api/open-save-dir", { method: "POST" });
      if (r && r.ok === false) showToast(r.error || "Could not open folder");
    } catch (err) {
      showToast(err?.message || "Could not open folder");
    }
  });
  document.getElementById("btn-recv-modal-close")?.addEventListener("click", () => {
    document.getElementById("recv-done-modal").hidden = true;
  });
  document.getElementById("btn-recv-modal-x")?.addEventListener("click", () => {
    document.getElementById("recv-done-modal").hidden = true;
  });

  document.getElementById("btn-save-name")?.addEventListener("click", async () => {
    const device_name = document.getElementById("set-device-name").value.trim();
    if (!device_name) return;
    await api("/api/settings", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ device_name }),
    });
    showToast("Saved");
  });

  document.getElementById("btn-pick-save-dir")?.addEventListener("click", async () => {
    await api("/api/settings/pick-save-dir", { method: "POST" });
    await refreshInfo();
  });
  document.getElementById("set-recent-folders")?.addEventListener("change", async (e) => {
    await api("/api/settings", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ save_dir: e.target.value }),
    });
    await refreshInfo();
  });

  document.getElementById("set-auto-accept")?.addEventListener("change", (e) => {
    api("/api/settings", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ auto_accept: e.target.checked }) });
  });
  document.getElementById("set-skip-dupes")?.addEventListener("change", (e) => {
    api("/api/settings", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ skip_duplicates: e.target.checked }) });
  });
  document.querySelectorAll("#settings-nav-pills .filter-chip").forEach((btn) => {
    btn.addEventListener("click", () => {
      document.querySelectorAll("#settings-nav-pills .filter-chip").forEach((b) => b.classList.remove("active"));
      btn.classList.add("active");
      const target = document.getElementById(btn.dataset.target);
      if (target) target.scrollIntoView({ behavior: "smooth", block: "start" });
    });
  });
  document.getElementById("set-use-subfolder")?.addEventListener("change", async (e) => {
    const r = await api("/api/settings", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ use_droplane_subfolder: e.target.checked }) });
    if (info && r.save_dir) { info.save_dir = r.save_dir; renderSettings(); }
    showToast(e.target.checked ? "Using DropLane subfolder" : "Saving directly to selected folder");
  });
  document.getElementById("set-autostart")?.addEventListener("change", async (e) => {
    await api("/api/settings", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ auto_start_enabled: e.target.checked }) });
    if (info) info.auto_start_enabled = e.target.checked;
    showToast(e.target.checked ? "Will run in background on startup" : "Startup launch disabled");
  });
  document.getElementById("set-sendto-mode")?.addEventListener("change", (e) => {
    api("/api/settings", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ sendto_mode: e.target.value }) });
    showToast("SendTo menu updated");
  });
  document.getElementById("set-smart-sort")?.addEventListener("change", (e) => {
    api("/api/settings", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ auto_sort_files: e.target.checked }) });
    showToast(e.target.checked ? "Smart Sort enabled" : "Smart Sort off");
  });
  document.getElementById("set-auto-unzip")?.addEventListener("change", (e) => {
    api("/api/settings", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ auto_unzip: e.target.checked }) });
    showToast(e.target.checked ? "Auto-Extract ZIPs enabled" : "Auto-Extract off");
  });
  document.getElementById("set-auto-links")?.addEventListener("change", (e) => {
    api("/api/settings", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ auto_open_links: e.target.checked }) });
    showToast(e.target.checked ? "Auto-Open Links enabled" : "Auto-Open Links off");
  });
  document.getElementById("set-remote-power")?.addEventListener("change", (e) => {
    api("/api/settings", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ allow_remote_power: e.target.checked }) });
    showToast(e.target.checked ? "Remote PC Power enabled" : "Remote PC Power locked");
  });
  document.getElementById("btn-open-hotspot")?.addEventListener("click", () => api("/api/hotspot/open", { method: "POST" }));
  document.getElementById("btn-qr-hotspot")?.addEventListener("click", () => api("/api/hotspot/open", { method: "POST" }));
  document.getElementById("chat-search")?.addEventListener("input", renderClipboard);
  document.getElementById("alerts-search")?.addEventListener("input", renderAlerts);
  document.querySelectorAll("#alerts-tabs .filter-chip").forEach((btn) => {
    btn.addEventListener("click", () => {
      document.querySelectorAll("#alerts-tabs .filter-chip").forEach((b) => b.classList.remove("active"));
      btn.classList.add("active");
      alertViewTab = btn.dataset.alertTab || "sms";
      activeThreadContact = null;
      renderAlerts();
    });
  });
  document.getElementById("btn-sync-sms")?.addEventListener("click", async () => {
    try {
      await api("/api/phone/sync-sms-request", { method: "POST" });
      showToast("Requested latest SMS from phone...");
    } catch {
      showToast("Could not reach phone");
    }
  });
  document.getElementById("btn-clear-alerts")?.addEventListener("click", () => {
    if (alertViewTab === "sms" || alertViewTab === "threads") api("/api/phone/sms", { method: "DELETE" });
    else api("/api/phone/notifications", { method: "DELETE" });
  });
  document.getElementById("btn-save-remote-url")?.addEventListener("click", async () => {
    const val = (document.getElementById("set-remote-url")?.value || "").trim().replace(/\/+$/, "");
    await api("/api/settings", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ remote_url: val }),
    });
    if (info) info.remote_url = val;
    showToast(val ? "Remote URL saved" : "Remote URL cleared");
  });
  document.getElementById("btn-stop-audio")?.addEventListener("click", () => api("/api/audio/stop", { method: "POST" }));
  document.getElementById("btn-cancel-shutdown")?.addEventListener("click", async () => {
    try {
      const r = await api("/api/power", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ action: "cancel_shutdown" }),
      });
      if (info) info.shutdown_at_ms = r.shutdown_at_ms || null;
      renderShutdownBanner();
      if (r.message) showToast(r.message);
    } catch (err) {
      showToast(err.message || "Cancel failed");
    }
  });
  document.getElementById("chat-file-input")?.addEventListener("change", async (e) => {
    const f = e.target.files?.[0];
    e.target.value = "";
    if (!f) return;
    showToast(`Sending ${f.name}...`);
    const me = isHostMode ? { name: info?.device_name || "PC", type: "pc" } : getPhoneIdentity();
    const q = new URLSearchParams({ name: f.name, sender_name: me.name, sender_type: me.type });
    const res = await fetch(withToken(`/api/chat/media?${q.toString()}`), {
      method: "POST",
      headers: authToken ? { "x-droplane-token": authToken } : {},
      body: f,
    }).catch(() => null);
    if (!res || !res.ok) showToast("Attachment upload failed");
  });
  document.getElementById("btn-chat-mic")?.addEventListener("click", async () => {
    const btn = document.getElementById("btn-chat-mic");
    if (mediaRecorder && mediaRecorder.state === "recording") {
      mediaRecorder.stop();
      btn?.classList.remove("recording");
      return;
    }
    try {
      const stream = await navigator.mediaDevices.getUserMedia({ audio: true });
      audioChunks = [];
      const rec = new MediaRecorder(stream);
      mediaRecorder = rec;
      rec.ondataavailable = (ev) => { if (ev.data.size > 0) audioChunks.push(ev.data); };
      rec.onstop = async () => {
        stream.getTracks().forEach((t) => t.stop());
        const type = rec.mimeType || "audio/webm";
        const ext = type.includes("ogg") ? "ogg" : type.includes("mp4") ? "m4a" : "webm";
        const blob = new Blob(audioChunks, { type });
        if (!blob.size) return;
        const fname = `Voice_${Date.now()}.${ext}`;
        const me = isHostMode ? { name: info?.device_name || "PC", type: "pc" } : getPhoneIdentity();
        const q = new URLSearchParams({ name: fname, kind: "audio", sender_name: me.name, sender_type: me.type });
        const res = await fetch(withToken(`/api/chat/media?${q.toString()}`), {
          method: "POST",
          headers: authToken ? { "x-droplane-token": authToken } : {},
          body: blob,
        }).catch(() => null);
        if (!res || !res.ok) {
          showToast("Voice note upload failed");
          return;
        }
        showToast(isHostMode ? "Voice note sent" : "Voice note sent to PC");
      };
      rec.start();
      btn?.classList.add("recording");
      showToast("Recording... tap mic again to stop & save");
    } catch {
      showToast("Microphone unavailable");
    }
  });
  document.getElementById("tab-conn-qr")?.addEventListener("click", () => {
    document.getElementById("tab-conn-qr")?.classList.add("active");
    document.getElementById("tab-conn-search")?.classList.remove("active");
    document.getElementById("tab-conn-remote")?.classList.remove("active");
    document.getElementById("conn-qr-pane").hidden = false;
    document.getElementById("conn-search-pane").hidden = true;
    document.getElementById("conn-remote-pane").hidden = true;
  });
  document.getElementById("tab-conn-search")?.addEventListener("click", () => {
    document.getElementById("tab-conn-search")?.classList.add("active");
    document.getElementById("tab-conn-qr")?.classList.remove("active");
    document.getElementById("tab-conn-remote")?.classList.remove("active");
    document.getElementById("conn-qr-pane").hidden = true;
    document.getElementById("conn-search-pane").hidden = false;
    document.getElementById("conn-remote-pane").hidden = true;
  });
  document.getElementById("tab-conn-remote")?.addEventListener("click", () => {
    document.getElementById("tab-conn-remote")?.classList.add("active");
    document.getElementById("tab-conn-qr")?.classList.remove("active");
    document.getElementById("tab-conn-search")?.classList.remove("active");
    document.getElementById("conn-qr-pane").hidden = true;
    document.getElementById("conn-search-pane").hidden = true;
    document.getElementById("conn-remote-pane").hidden = false;
  });
  document.getElementById("btn-save-qr-remote")?.addEventListener("click", async () => {
    const val = (document.getElementById("qr-remote-url-input")?.value || "").trim().replace(/\/+$/, "");
    await api("/api/settings", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ remote_url: val }),
    });
    if (info) info.remote_url = val;
    const setIn = document.getElementById("set-remote-url");
    if (setIn) setIn.value = val;
    if (val) {
      try {
        const res = await fetch(withToken(`/api/qr?text=${encodeURIComponent(val)}`));
        if (res.ok) {
          const svg = await res.text();
          if (svg.includes("<svg")) document.getElementById("qr-svg-box").innerHTML = svg;
        }
        document.getElementById("qr-url-input").value = val;
      } catch {}
      document.getElementById("tab-conn-qr")?.click();
      showToast("Remote QR ready");
    } else {
      showToast("Remote URL cleared");
    }
  });
  document.getElementById("btn-conn-scan")?.addEventListener("click", async () => {
    const out = document.getElementById("conn-found-list");
    out.innerHTML = `<div class="card-meta" style="text-align:center;">Searching Wi-Fi...</div>`;
    try {
      const r = await api("/api/discovery/scan");
      const list = r.devices || [];
      if (!list.length) {
        out.innerHTML = `<div class="card-meta" style="text-align:center;">No nearby DropLane app found yet. Open DropLane APK on phone on the same Wi-Fi.</div>`;
        return;
      }
      out.innerHTML = "";
      for (const d of list) {
        const row = document.createElement("div");
        row.className = "device-card";
        row.innerHTML = `<div><div class="device-name"></div><div class="device-sub">${d.ip || ""}</div></div><span class="badge-chip">Found</span>`;
        row.querySelector(".device-name").textContent = d.name || "Phone";
        out.appendChild(row);
      }
    } catch {
      out.innerHTML = `<div class="card-meta err-text" style="text-align:center;">Scan failed</div>`;
    }
  });
  document.getElementById("btn-allow-fw")?.addEventListener("click", async () => {
    const r = await api("/api/firewall/allow", { method: "POST" });
    showToast(r.ok ? "Firewall allowed" : "Cancelled");
  });
  function toggleTheme() {
    const next = document.documentElement.classList.contains("dark") ? "light" : "dark";
    applyTheme(next);
    if (info) info.theme = next;
    api("/api/settings", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ theme: next }) });
  }
  document.getElementById("btn-toggle-theme")?.addEventListener("click", toggleTheme);
  document.getElementById("btn-quick-theme")?.addEventListener("click", toggleTheme);

  // Native <label for> triggers phone file/photo/camera/folder inputs reliably across mobile browsers
  document.getElementById("phone-file-input")?.addEventListener("change", (e) => { enqueuePhoneFiles(e.target.files); e.target.value = ""; });
  document.getElementById("phone-photo-input")?.addEventListener("change", (e) => { enqueuePhoneFiles(e.target.files); e.target.value = ""; });
  document.getElementById("phone-camera-input")?.addEventListener("change", (e) => { enqueuePhoneFiles(e.target.files); e.target.value = ""; });
  document.getElementById("phone-folder-input")?.addEventListener("change", (e) => { enqueuePhoneFiles(e.target.files); e.target.value = ""; });

  document.getElementById("btn-phone-text")?.addEventListener("click", () => {
    const box = document.getElementById("phone-text-box");
    if (!box) return;
    box.hidden = !box.hidden;
    if (!box.hidden) document.getElementById("phone-text-input")?.focus();
  });
  document.getElementById("btn-phone-text-cancel")?.addEventListener("click", () => {
    const box = document.getElementById("phone-text-box");
    if (box) box.hidden = true;
  });
  document.getElementById("btn-phone-text-send")?.addEventListener("click", async () => {
    const inp = document.getElementById("phone-text-input");
    const text = (inp?.value || "").replace(/\r\n/g, "\n").replace(/\r/g, "\n");
    if (!text.trim()) return;
    const me = getPhoneIdentity();
    const payload = { text, sender_name: me.name, sender_type: me.type };
    try {
      if (!navigator.onLine) throw new Error("offline");
      await api("/api/clipboard", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(payload),
      });
      showToast("Sent text to PC");
    } catch {
      queueOfflineMessage(payload);
      showToast("Offline: text queued to sync");
    }
    inp.value = "";
    document.getElementById("phone-text-box").hidden = true;
  });
  document.getElementById("btn-phone-paste")?.addEventListener("click", async () => {
    try {
      const text = (await navigator.clipboard.readText()).replace(/\r\n/g, "\n").replace(/\r/g, "\n");
      if (text && text.trim()) {
        const me = getPhoneIdentity();
        await api("/api/clipboard", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ text, sender_name: me.name, sender_type: me.type }),
        });
        showToast("Pasted to PC");
        return;
      }
    } catch {}
    const box = document.getElementById("phone-text-box");
    if (box) {
      box.hidden = false;
      document.getElementById("phone-text-input")?.focus();
      showToast("Paste here & tap Send Text");
    }
  });

  document.getElementById("btn-session-advanced")?.addEventListener("click", () => {
    if (!transferSession) return;
    transferSession.showDetails = !transferSession.showDetails;
    renderTransferSession();
  });
  document.getElementById("btn-session-cancel")?.addEventListener("click", closeTransferSession);
  document.getElementById("btn-session-done")?.addEventListener("click", closeTransferSession);

  document.getElementById("btn-rename-phone")?.addEventListener("click", async () => {
    const cur = getPhoneIdentity();
    const next = prompt("Phone name:", cur.name);
    if (!next || !next.trim()) return;
    localStorage.setItem("swiftshare_dev_name", next.trim().slice(0, 36));
    await api("/api/device/rename", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ id: cur.id, name: next.trim(), device_type: "mobile" }),
    }).catch(() => {});
    renderAll();
    connectSse();
  });

  const phoneAuto = document.getElementById("phone-auto-dl");
  if (phoneAuto) {
    phoneAuto.checked = localStorage.getItem("swiftshare_auto_dl") !== "0";
    phoneAuto.addEventListener("change", (e) => {
      localStorage.setItem("swiftshare_auto_dl", e.target.checked ? "1" : "0");
    });
  }

  window.addEventListener("beforeinstallprompt", (e) => {
    e.preventDefault();
    deferredInstallPrompt = e;
    const btn = document.getElementById("btn-pwa-install");
    if (btn) btn.hidden = false;
  });

  document.getElementById("btn-save-pc")?.addEventListener("click", () => {
    if (deferredInstallPrompt) {
      deferredInstallPrompt.prompt();
      return;
    }
    document.getElementById("save-pc-modal").hidden = false;
  });
  document.getElementById("btn-close-save-pc")?.addEventListener("click", () => {
    document.getElementById("save-pc-modal").hidden = true;
  });
  document.getElementById("btn-pwa-install")?.addEventListener("click", () => {
    deferredInstallPrompt?.prompt();
  });
  document.getElementById("btn-copy-pc-url")?.addEventListener("click", async () => {
    const url = window.location.origin;
    await copyTextSafe(url);
    showToast("Copied");
  });

  // PIN gate removed per user preference (remote internet links use automatic private invite keys).

  document.getElementById("btn-close-pf")?.addEventListener("click", () => {
    document.getElementById("phone-files-modal").hidden = true;
  });
  document.getElementById("btn-pf-up")?.addEventListener("click", () => {
    if (!pfDev) return;
    const parts = (pfDir || "").split("/").filter(Boolean);
    parts.pop();
    openPhoneExplorer(pfDev, parts.join("/"));
  });
  document.getElementById("btn-pf-refresh")?.addEventListener("click", () => {
    if (pfDev) openPhoneExplorer(pfDev, pfDir);
  });
  document.getElementById("btn-qr-apk")?.addEventListener("click", async () => {
    qrApkMode = !qrApkMode;
    const btn = document.getElementById("btn-qr-apk");
    const base = (info?.lan_urls?.[selectedLanIdx] || window.location.origin).replace(/\/$/, "");
    const url = qrApkMode ? `${base}/DropLane.apk` : base;
    if (btn) btn.textContent = qrApkMode ? "Switch QR back to Web Link" : "Switch QR to Android APK Download";
    document.getElementById("qr-url-input").value = url;
    try {
      const data = await fetch(`/api/qr?format=json&text=${encodeURIComponent(url)}`).then((r) => r.json());
      const box = document.getElementById("qr-svg-box");
      box.innerHTML = "";
      if (data && Array.isArray(data.matrix)) box.appendChild(drawQrToImg(data.matrix));
    } catch {}
  });

  const activePhonePullButtons = new Map();
  let currentGlobalXfer = null;
  let pfAllItems = [];
  let pfSelectMode = false;
  const pfSelectedPaths = new Set();
  let pfBatchCancelled = false;

  async function cancelActiveTransfer(jobId, transferId) {
    pfBatchCancelled = true;
    try {
      await api("/api/phone/pull/cancel", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          job_id: jobId || "",
          transfer_id: transferId || "",
        }),
      });
    } catch {}
  }

  function updatePfSelectBar() {
    const bar = document.getElementById("pf-select-bar");
    const countEl = document.getElementById("pf-sel-count");
    const copyBtn = document.getElementById("pf-btn-copy-sel");
    const selAllBtn = document.getElementById("pf-btn-sel-all");
    if (!bar) return;
    const n = pfSelectedPaths.size;
    pfSelectMode = n > 0;
    bar.hidden = n === 0;
    if (countEl) countEl.textContent = `${n} selected`;
    if (copyBtn) {
      copyBtn.disabled = n === 0;
      copyBtn.textContent = n > 1 ? `Copy to PC (${n})` : "Copy to PC";
    }
    const visibleFiles = getFilteredPfItems().filter((it) => !it.is_dir);
    if (selAllBtn) {
      const allSelected = visibleFiles.length > 0 && visibleFiles.every((it) => pfSelectedPaths.has(it.rel_path));
      selAllBtn.textContent = allSelected ? "Deselect All" : "Select All";
    }
  }

  function pfPlaceholderSvg(ext, isDir) {
    if (isDir) return fileTypeSvg(ext, true);
    if (VIDEO_EXTS.has(ext)) {
      return `<svg viewBox="0 0 24 24" width="26" height="26" fill="none" stroke="currentColor" stroke-width="1.65" stroke-linecap="round" stroke-linejoin="round" style="color:var(--text-muted);opacity:0.85;"><rect x="2" y="5" width="15" height="14" rx="2"/><polygon points="22 7 17 12 22 17 22 7"/></svg>`;
    }
    if (ext === "srt" || ext === "vtt" || TEXT_EXTS.has(ext) || ext === "pdf" || ext === "doc" || ext === "docx") {
      return `<svg viewBox="0 0 24 24" width="24" height="24" fill="none" stroke="currentColor" stroke-width="1.65" stroke-linecap="round" stroke-linejoin="round" style="color:var(--text-muted);opacity:0.85;"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><polyline points="14 2 14 8 20 8"/><line x1="8" y1="13" x2="16" y2="13"/><line x1="8" y1="17" x2="13" y2="17"/></svg>`;
    }
    if (ext === "apk") {
      return `<svg viewBox="0 0 24 24" width="24" height="24" fill="none" stroke="currentColor" stroke-width="1.65" stroke-linecap="round" stroke-linejoin="round" style="color:var(--text-muted);opacity:0.85;"><rect x="4" y="4" width="16" height="16" rx="3"/><path d="M9 12h6M12 9v6"/></svg>`;
    }
    return fileTypeSvg(ext, false);
  }

  function applyPfRowSelectedDom(row, selected) {
    row.classList.toggle("selected", selected);
    row.classList.toggle("is-selected", selected);
    const chk = row.querySelector(".pf-check");
    if (chk) chk.textContent = selected ? "✓" : "";
  }

  function togglePfRowSelection(row, relPath, forceVal) {
    const next = typeof forceVal === "boolean" ? forceVal : !pfSelectedPaths.has(relPath);
    if (next) pfSelectedPaths.add(relPath);
    else pfSelectedPaths.delete(relPath);
    applyPfRowSelectedDom(row, next);
    updatePfSelectBar();
  }

  function updatePfViewToggleIcon() {
    const btn = document.getElementById("pf-view-toggle");
    if (!btn) return;
    if (pfViewMode === "grid") {
      btn.title = "Switch to List view";
      btn.innerHTML = `<svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><line x1="8" y1="6" x2="21" y2="6"/><line x1="8" y1="12" x2="21" y2="12"/><line x1="8" y1="18" x2="21" y2="18"/><line x1="3" y1="6" x2="3.01" y2="6"/><line x1="3" y1="12" x2="3.01" y2="12"/><line x1="3" y1="18" x2="3.01" y2="18"/></svg>`;
    } else {
      btn.title = "Switch to Grid view";
      btn.innerHTML = `<svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="3" width="7" height="7" rx="1"/><rect x="14" y="3" width="7" height="7" rx="1"/><rect x="3" y="14" width="7" height="7" rx="1"/><rect x="14" y="14" width="7" height="7" rx="1"/></svg>`;
    }
  }

  function exitPfSelectMode() {
    pfSelectMode = false;
    pfSelectedPaths.clear();
    document.querySelectorAll("#pf-list .pf-row").forEach((r) => applyPfRowSelectedDom(r, false));
    updatePfSelectBar();
  }

  function getFilteredPfItems() {
    const searchEl = document.getElementById("pf-search");
    const q = (searchEl?.value || "").trim().toLowerCase();
    const arr = (q ? pfAllItems.filter((it) => (it.name || "").toLowerCase().includes(q)) : pfAllItems).slice();
    arr.sort((a, b) => {
      const dirDiff = (!!b.is_dir) - (!!a.is_dir);
      if (dirDiff !== 0) return dirDiff;
      const nameCmp = (a.name || "").localeCompare(b.name || "");
      if (pfSortMode === "newest") {
        const tmDiff = Number(b.mtime || b.modified || b.last_modified || 0) - Number(a.mtime || a.modified || a.last_modified || 0);
        return tmDiff || nameCmp;
      }
      if (pfSortMode === "largest") {
        const szDiff = Number(b.size || 0) - Number(a.size || 0);
        return szDiff || nameCmp;
      }
      return nameCmp;
    });
    return arr;
  }

  document.getElementById("pf-btn-sel-all")?.addEventListener("click", () => {
    const visibleFiles = getFilteredPfItems().filter((it) => !it.is_dir);
    const allSelected = visibleFiles.length > 0 && visibleFiles.every((it) => pfSelectedPaths.has(it.rel_path));
    if (allSelected) {
      visibleFiles.forEach((it) => pfSelectedPaths.delete(it.rel_path));
    } else {
      visibleFiles.forEach((it) => pfSelectedPaths.add(it.rel_path));
    }
    document.querySelectorAll("#pf-list .pf-row[data-rel-path]").forEach((r) => {
      applyPfRowSelectedDom(r, pfSelectedPaths.has(r.dataset.relPath));
    });
    updatePfSelectBar();
  });

  document.getElementById("pf-btn-cancel-sel")?.addEventListener("click", () => {
    exitPfSelectMode();
  });

  document.getElementById("pf-btn-copy-sel")?.addEventListener("click", async () => {
    if (!pfDev || pfSelectedPaths.size === 0) return;
    const toCopy = pfAllItems.filter((it) => !it.is_dir && pfSelectedPaths.has(it.rel_path));
    if (!toCopy.length) return;
    let destDir = "";
    try {
      const pick = await api("/api/phone/pick-dest", { method: "POST" });
      if (!pick || pick.cancelled || !pick.dir) {
        showToast("Copy cancelled");
        return;
      }
      destDir = pick.dir;
    } catch (err) {
      showToast(err?.message || "Could not open folder picker");
      return;
    }
    pfBatchCancelled = false;
    exitPfSelectMode();
    let copied = 0;
    for (let i = 0; i < toCopy.length; i++) {
      if (pfBatchCancelled) break;
      const it = toCopy[i];
      const jobId = `pf-${Date.now()}-${i}-${Math.random().toString(16).slice(2, 6)}`;
      const label = toCopy.length > 1 ? `(${i + 1}/${toCopy.length}) ${it.name}` : it.name;
      updatePhonePullProgressUi({
        job_id: jobId,
        name: label,
        received: 0,
        total: it.size || 0,
        speed_bps: 0,
        pct: 0,
        status: "active",
        direction: "receive",
      });
      try {
        const p = await api("/api/phone/pull", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            dev: pfDev.id,
            path: it.rel_path,
            name: it.name,
            dest_dir: destDir,
            expected_size: it.size || 0,
            job_id: jobId,
          }),
        });
        if (p && p.cancelled) {
          pfBatchCancelled = true;
          showToast("Copy cancelled");
          break;
        }
        if (p && p.ok) copied++;
      } catch (err) {
        showToast(`Failed: ${it.name} (${err.message})`);
      }
    }
    if (!pfBatchCancelled && copied > 0) {
      showToast(`Copied ${copied} file${copied === 1 ? "" : "s"} to PC`);
    }
  });

  function updateGlobalTransferBar(d) {
    const bar = document.getElementById("global-transfer-bar");
    if (!bar || !d) return;
    currentGlobalXfer = d;
    const icon = document.getElementById("gx-dir-icon");
    const nameEl = document.getElementById("gx-name");
    const metaEl = document.getElementById("gx-meta");
    const speedEl = document.getElementById("gx-speed");
    const pctEl = document.getElementById("gx-pct");
    const fillEl = document.getElementById("gx-fill");
    const cancelBtn = document.getElementById("gx-btn-cancel");
    const openBtn = document.getElementById("gx-btn-open-folder");
    const dismissBtn = document.getElementById("gx-btn-dismiss");

    const isSend = d.direction === "send";
    const isActive = d.status === "active";
    const isDone = d.status === "done";
    const isCancelled = d.status === "cancelled";
    const isErr = d.status === "error";
    const pct = d.total > 0 ? Math.min(100, Math.round(((d.received || 0) / d.total) * 100)) : (isDone ? 100 : (d.pct || 0));

    bar.hidden = false;
    if (icon) {
      icon.textContent = isDone ? "✓" : (isErr || isCancelled ? "!" : (isSend ? "↑" : "↓"));
      icon.classList.toggle("done", isDone);
      icon.classList.toggle("err", isErr || isCancelled);
    }
    if (nameEl) nameEl.textContent = d.name || (isSend ? "Sending..." : "Receiving...");
    if (metaEl) {
      metaEl.textContent = isCancelled
        ? "Cancelled"
        : isErr
          ? (d.error || "Failed")
          : `${fmtBytes(d.received || 0)} / ${fmtBytes(d.total || d.received || 0)}`;
    }
    if (speedEl) {
      speedEl.textContent = isActive && d.speed_bps > 0 ? fmtSpeed(d.speed_bps) : (isDone && d.speed_bps > 0 ? fmtSpeed(d.speed_bps) : "");
    }
    if (pctEl) {
      pctEl.textContent = isCancelled ? "Cancelled" : (isErr ? "Error" : `${pct}%`);
    }
    if (fillEl) {
      fillEl.style.width = `${isDone ? 100 : (isCancelled ? 0 : pct)}%`;
      fillEl.classList.toggle("done", isDone);
      fillEl.classList.toggle("err", isErr || isCancelled);
    }
    if (cancelBtn) {
      cancelBtn.hidden = !isActive;
      cancelBtn.disabled = false;
      cancelBtn.textContent = "Cancel";
    }
    if (openBtn) openBtn.hidden = !(isDone && (d.saved_path || !isSend));
    if (dismissBtn) dismissBtn.hidden = isActive;
  }

  document.getElementById("gx-btn-cancel")?.addEventListener("click", async (e) => {
    if (!currentGlobalXfer) return;
    e.currentTarget.disabled = true;
    e.currentTarget.textContent = "Stopping...";
    await cancelActiveTransfer(currentGlobalXfer.job_id, currentGlobalXfer.transfer_id);
  });
  document.getElementById("gx-btn-dismiss")?.addEventListener("click", () => {
    const bar = document.getElementById("global-transfer-bar");
    if (bar) bar.hidden = true;
    currentGlobalXfer = null;
  });
  document.getElementById("gx-btn-open-folder")?.addEventListener("click", async () => {
    const targetPath = currentGlobalXfer?.saved_path || lastReceivedPath;
    try {
      const r = targetPath
        ? await api("/api/open-file", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ path: targetPath, reveal: true }),
          })
        : await api("/api/open-save-dir", { method: "POST" });
      if (r && r.ok === false) showToast(r.error || "Could not open folder");
    } catch (err) {
      showToast(err?.message || "Could not open folder");
    }
  });

  function ensurePhonePullProgressBox() {
    let box = document.getElementById("pf-pull-progress");
    if (box) return box;
    const list = document.getElementById("pf-list");
    if (!list || !list.parentNode) return null;
    box = document.createElement("div");
    box.id = "pf-pull-progress";
    box.hidden = true;
    box.style.cssText = "margin-bottom:8px;padding:8px 10px;border-radius:10px;border:1px solid var(--border);background:var(--bg-soft, rgba(127,127,127,0.08));";
    box.innerHTML = `
      <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;margin-bottom:4px;">
        <span id="pf-prog-name" style="font-weight:600;font-size:12px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;flex:1;"></span>
        <span id="pf-prog-pct" style="font-weight:700;font-size:11.5px;color:var(--accent);white-space:nowrap;">0%</span>
        <button type="button" id="pf-prog-cancel" class="gx-btn gx-cancel" style="height:22px;padding:0 8px;font-size:11px;">Cancel</button>
      </div>
      <div class="progress-track" style="height:5px;margin-bottom:4px;">
        <div id="pf-prog-bar" class="progress-fill" style="width:0%"></div>
      </div>
      <div style="display:flex;justify-content:space-between;font-size:11px;color:var(--text-muted);">
        <span id="pf-prog-size">0 B / 0 B</span>
        <span id="pf-prog-speed">0 B/s</span>
      </div>
    `;
    list.parentNode.insertBefore(box, list);
    box.querySelector("#pf-prog-cancel")?.addEventListener("click", async (e) => {
      const jid = box.dataset.jobId || currentGlobalXfer?.job_id || "";
      const tid = box.dataset.transferId || currentGlobalXfer?.transfer_id || "";
      e.currentTarget.disabled = true;
      e.currentTarget.textContent = "Stopping...";
      await cancelActiveTransfer(jid, tid);
    });
    return box;
  }

  function updatePhonePullProgressUi(d) {
    if (!d) return;
    updateGlobalTransferBar(d);
    if (d.direction === "send") return;
    const box = ensurePhonePullProgressBox();
    const jobBtn = d.job_id ? activePhonePullButtons.get(d.job_id) : null;
    const pct = d.total > 0 ? Math.min(100, Math.round(((d.received || 0) / d.total) * 100)) : (d.pct || 0);
    const speedStr = d.speed_bps > 0 ? fmtSpeed(d.speed_bps) : "Starting...";
    if (box) {
      box.hidden = false;
      box.dataset.jobId = d.job_id || "";
      box.dataset.transferId = d.transfer_id || "";
      const nameEl = document.getElementById("pf-prog-name");
      const pctEl = document.getElementById("pf-prog-pct");
      const barEl = document.getElementById("pf-prog-bar");
      const sizeEl = document.getElementById("pf-prog-size");
      const speedEl = document.getElementById("pf-prog-speed");
      const cancelBtn = document.getElementById("pf-prog-cancel");
      if (nameEl) nameEl.textContent = d.name || "Copying file...";
      if (pctEl) pctEl.textContent = d.status === "cancelled" ? "Cancelled" : (d.status === "error" ? "Failed" : (d.status === "done" ? "100%" : `${pct}%`));
      if (barEl) {
        barEl.style.width = `${d.status === "done" ? 100 : (d.status === "cancelled" ? 0 : pct)}%`;
        barEl.classList.toggle("done", d.status === "done");
      }
      if (sizeEl) {
        sizeEl.textContent = d.status === "cancelled"
          ? "Stopped & partial file deleted"
          : d.status === "error"
            ? (d.error || "Transfer failed")
            : `${fmtBytes(d.received || 0)} / ${fmtBytes(d.total || d.received || 0)}`;
      }
      if (speedEl) {
        speedEl.textContent = d.status === "done" ? `Done • ${speedStr}` : (d.status === "active" ? speedStr : "");
      }
      if (cancelBtn) {
        cancelBtn.hidden = d.status !== "active";
        cancelBtn.disabled = false;
        cancelBtn.textContent = "Cancel";
      }
    }
    if (jobBtn) {
      if (d.status === "active") {
        jobBtn.textContent = d.total > 0 ? `${pct}% • ${speedStr}` : speedStr;
      } else if (d.status === "done") {
        jobBtn.textContent = "Copied";
      } else {
        jobBtn.textContent = "Copy";
      }
    }
    if (d.status === "done" || d.status === "error" || d.status === "cancelled") {
      setTimeout(() => {
        if (box && box.dataset.jobId === (d.job_id || "")) box.hidden = true;
      }, 2200);
    }
  }

  function renderPfBreadcrumbs(dev, dir) {
    const bc = document.getElementById("pf-breadcrumbs");
    if (!bc) return;
    bc.innerHTML = "";
    const addCrumb = (label, targetPath, isLast) => {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "pf-crumb" + (isLast ? " active" : "");
      btn.textContent = label;
      btn.addEventListener("click", () => {
        if (!isLast) openPhoneExplorer(dev, targetPath);
      });
      bc.appendChild(btn);
    };
    const parts = (dir || "").split("/").filter(Boolean);
    addCrumb("Internal Storage", "", parts.length === 0);
    let acc = "";
    parts.forEach((seg, idx) => {
      const sep = document.createElement("span");
      sep.className = "pf-crumb-sep";
      sep.textContent = "›";
      bc.appendChild(sep);
      acc = acc ? `${acc}/${seg}` : seg;
      addCrumb(seg, acc, idx === parts.length - 1);
    });
  }

  function renderPfListItems(dev) {
    const list = document.getElementById("pf-list");
    const countEl = document.getElementById("pf-count");
    if (!list) return;
    const prevScroll = list.scrollTop;
    list.classList.toggle("pf-grid", pfViewMode === "grid");
    const filtered = getFilteredPfItems();
    if (countEl) countEl.textContent = `${filtered.length} item${filtered.length === 1 ? "" : "s"}`;
    if (!filtered.length) {
      list.innerHTML = `<div class="card-meta" style="text-align:center;padding:24px;grid-column:1/-1;">${pfAllItems.length ? "No matching items" : "Empty folder"}</div>`;
      return;
    }
    list.innerHTML = "";
    for (const it of filtered) {
      const isSelected = !it.is_dir && pfSelectedPaths.has(it.rel_path);
      const row = document.createElement("div");
      row.className = "pf-row" + (isSelected ? " selected is-selected" : "");
      if (!it.is_dir) row.dataset.relPath = it.rel_path;
      const ext = extOf(it.name, !!it.is_dir);
      const main = document.createElement("div");
      main.className = "pf-row-main";

      if (!it.is_dir) {
        const chk = document.createElement("span");
        chk.className = "pf-check";
        chk.textContent = isSelected ? "✓" : "";
        chk.title = "Select file";
        chk.addEventListener("click", (ev) => {
          ev.stopPropagation();
          togglePfRowSelection(row, it.rel_path);
        });
        main.appendChild(chk);
      }

      const ico = document.createElement("div");
      ico.className = "pf-ico";
      if (!it.is_dir && (IMAGE_EXTS.has(ext) || (pfViewMode === "grid" && VIDEO_EXTS.has(ext)))) {
        const img = document.createElement("img");
        img.src = withToken(`/api/phone/thumb?dev=${encodeURIComponent(dev.id)}&path=${encodeURIComponent(it.rel_path)}`);
        img.loading = "lazy";
        img.alt = "";
        const showFallback = () => { ico.innerHTML = pfPlaceholderSvg(ext, false); };
        img.onerror = showFallback;
        img.onload = () => { if (!img.naturalWidth) showFallback(); };
        ico.appendChild(img);
      } else {
        ico.innerHTML = pfPlaceholderSvg(ext, !!it.is_dir);
      }
      const nameEl = document.createElement("span");
      nameEl.className = "pf-name";
      nameEl.textContent = it.name;
      nameEl.title = it.name;
      const sizeEl = document.createElement("span");
      sizeEl.className = "pf-size";
      sizeEl.textContent = it.is_dir ? "Folder" : fmtBytes(it.size || 0);

      main.appendChild(ico);
      main.appendChild(nameEl);
      main.appendChild(sizeEl);

      // Long-press (450ms) or right-click enters multi-select mode for files
      let lpTimer = null;
      let lpFired = false;
      const enterSelect = () => {
        if (it.is_dir) return;
        togglePfRowSelection(row, it.rel_path, true);
      };
      if (!it.is_dir) {
        row.addEventListener("pointerdown", (ev) => {
          if (ev.button !== 0 && ev.pointerType === "mouse") return;
          lpFired = false;
          lpTimer = setTimeout(() => {
            lpFired = true;
            enterSelect();
          }, 450);
        });
        const clearLp = () => { if (lpTimer) { clearTimeout(lpTimer); lpTimer = null; } };
        row.addEventListener("pointerup", clearLp);
        row.addEventListener("pointerleave", clearLp);
        row.addEventListener("pointercancel", clearLp);
        row.addEventListener("contextmenu", (ev) => {
          ev.preventDefault();
          clearLp();
          enterSelect();
        });
      }

      main.addEventListener("click", () => {
        if (lpFired) { lpFired = false; return; }
        if (pfSelectMode && !it.is_dir) {
          togglePfRowSelection(row, it.rel_path);
          return;
        }
        if (it.is_dir) {
          openPhoneExplorer(dev, it.rel_path);
          return;
        }
        const fileUrl = withToken(`/api/phone/file?dev=${encodeURIComponent(dev.id)}&path=${encodeURIComponent(it.rel_path)}&preview=1`);
        openPreviewModal(it.name, ext, fileUrl);
      });

      if (it.is_dir) {
        row.classList.add("pf-row-dir");
        row.addEventListener("click", (ev) => {
          if (ev.target === main || main.contains(ev.target)) return;
          openPhoneExplorer(dev, it.rel_path);
        });
        row.appendChild(main);
        const chev = document.createElement("span");
        chev.className = "pf-dir-chev";
        chev.setAttribute("aria-hidden", "true");
        chev.textContent = "›";
        row.appendChild(chev);
        list.appendChild(row);
        continue;
      }

      const act = document.createElement("button");
      act.type = "button";
      const isGrid = pfViewMode === "grid";
      act.className = (isGrid ? "pf-grid-copy-btn" : "btn-pill btn-primary") + " pf-act-btn";
      act.title = "Copy to PC";
      if (isGrid) {
        act.innerHTML = `<svg viewBox="0 0 24 24" width="13" height="13" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="7 10 12 15 17 10"/><line x1="12" y1="15" x2="12" y2="3"/></svg>`;
      } else {
        act.textContent = "Copy";
      }
      act.addEventListener("click", async (ev) => {
        ev.stopPropagation();
        act.disabled = true;
        if (!isGrid) act.textContent = "Folder...";
        let destDir = "";
        try {
          const pick = await api("/api/phone/pick-dest", { method: "POST" });
          if (!pick || pick.cancelled || !pick.dir) {
            act.disabled = false;
            act.textContent = "Copy";
            showToast("Copy cancelled");
            return;
          }
          destDir = pick.dir;
        } catch (err) {
          act.disabled = false;
          act.textContent = "Copy";
          showToast(err?.message || "Could not open folder picker");
          return;
        }
        pfBatchCancelled = false;
        const jobId = `pf-${Date.now()}-${Math.random().toString(16).slice(2, 8)}`;
        activePhonePullButtons.set(jobId, act);
        act.textContent = "Starting...";
        updatePhonePullProgressUi({
          job_id: jobId,
          name: it.name,
          received: 0,
          total: it.size || 0,
          speed_bps: 0,
          pct: 0,
          status: "active",
          direction: "receive",
        });
        try {
          const p = await api("/api/phone/pull", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({
              dev: dev.id,
              path: it.rel_path,
              name: it.name,
              dest_dir: destDir,
              expected_size: it.size || 0,
              job_id: jobId,
            }),
          });
          if (p && p.cancelled) {
            showToast("Copy cancelled");
          } else if (p && p.ok) {
            showToast(`Copied to PC (${fmtSpeed(p.speed_bps || 0)})`);
          }
        } catch (err) {
          showToast(err.message);
        } finally {
          activePhonePullButtons.delete(jobId);
          act.disabled = false;
          if (isGrid) {
            act.innerHTML = `<svg viewBox="0 0 24 24" width="13" height="13" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="7 10 12 15 17 10"/><line x1="12" y1="15" x2="12" y2="3"/></svg>`;
          } else {
            act.textContent = "Copy";
          }
        }
      });
      row.appendChild(main);
      row.appendChild(act);
      list.appendChild(row);
    }
    list.scrollTop = prevScroll;
  }

  document.getElementById("pf-search")?.addEventListener("input", () => {
    if (pfDev) renderPfListItems(pfDev);
  });
  document.getElementById("pf-sort")?.addEventListener("change", (e) => {
    pfSortMode = e.target.value || "name";
    if (pfDev) renderPfListItems(pfDev);
  });
  document.getElementById("pf-view-toggle")?.addEventListener("click", () => {
    pfViewMode = pfViewMode === "grid" ? "list" : "grid";
    updatePfViewToggleIcon();
    if (pfDev) renderPfListItems(pfDev);
  });
  document.querySelectorAll("#pf-quick-chips .pf-qchip").forEach((chip) => {
    chip.addEventListener("click", () => {
      if (!pfDev) return;
      const targetPath = chip.getAttribute("data-pf-path") || "";
      const fallbackPath = chip.getAttribute("data-pf-fallback") || "";
      openPhoneExplorer(pfDev, targetPath, fallbackPath);
    });
  });
  document.addEventListener("keydown", (e) => {
    const modal = document.getElementById("phone-files-modal");
    if (!modal || modal.hidden) return;
    if (e.key === "Escape") {
      e.preventDefault();
      modal.hidden = true;
      return;
    }
    if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "f") {
      e.preventDefault();
      const s = document.getElementById("pf-search");
      s?.focus();
      s?.select();
      return;
    }
    if (e.key === "Backspace") {
      const tag = (document.activeElement?.tagName || "").toLowerCase();
      if (tag === "input" || tag === "textarea" || tag === "select") return;
      if (pfDev && pfDir) {
        e.preventDefault();
        const parts = (pfDir || "").split("/").filter(Boolean);
        parts.pop();
        openPhoneExplorer(pfDev, parts.join("/"));
      }
    }
  });

  function updatePfQuickChips(dir) {
    document.querySelectorAll("#pf-quick-chips .pf-qchip").forEach((chip) => {
      const p = chip.getAttribute("data-pf-path") || "";
      const fb = chip.getAttribute("data-pf-fallback") || "";
      chip.classList.toggle("active", dir === p || (!!fb && dir === fb));
    });
  }

  async function openPhoneExplorer(dev, dir = "", fallbackDir = "") {
    pfDev = dev;
    pfDir = dir;
    pfSelectMode = false;
    pfSelectedPaths.clear();
    updatePfSelectBar();
    updatePfQuickChips(dir);
    const modal = document.getElementById("phone-files-modal");
    const list = document.getElementById("pf-list");
    const searchEl = document.getElementById("pf-search");
    if (searchEl) searchEl.value = "";
    ensurePhonePullProgressBox();
    document.getElementById("pf-title").textContent = `${dev.name} • Storage`;
    renderPfBreadcrumbs(dev, dir);
    document.getElementById("btn-pf-up").hidden = !dir;
    list.innerHTML = `<div class="card-meta" style="text-align:center;padding:24px;grid-column:1/-1;">Loading...</div>`;
    modal.hidden = false;
    try {
      const res = await api(`/api/phone/files?dev=${encodeURIComponent(dev.id)}&path=${encodeURIComponent(dir)}`);
      const items = res.items || [];
      if (!items.length && fallbackDir) {
        return openPhoneExplorer(dev, fallbackDir, "");
      }
      pfAllItems = items;
      renderPfListItems(dev);
    } catch (err) {
      if (fallbackDir) {
        return openPhoneExplorer(dev, fallbackDir, "");
      }
      list.innerHTML = `<div class="err-text" style="text-align:center;padding:24px;grid-column:1/-1;">${err.message}</div>`;
    }
  }

  if ("serviceWorker" in navigator) {
    navigator.serviceWorker.register("/sw.js?v=16").catch(() => {});
  }

  // ---- New Features Helpers & Event Wiring ----
  let lastOtpCode = "";
  let otpToastTimer = null;
  const speedSamples = [];
  let speedGraphVisible = false;
  let offlineQueue = [];
  try { offlineQueue = JSON.parse(localStorage.getItem("droplane_offline_queue") || "[]") || []; } catch {}

  function appendRichMarkdownText(container, text) {
    const src = String(text || "");
    const fenceRe = /```([a-zA-Z0-9_-]*)\n?([\s\S]*?)```/g;
    let last = 0;
    let m;
    while ((m = fenceRe.exec(src)) !== null) {
      if (m.index > last) {
        appendInlineMarkdown(container, src.slice(last, m.index));
      }
      const codeText = (m[2] || "").replace(/\n$/, "");
      const pre = document.createElement("pre");
      pre.className = "chat-code-block";
      const copyBtn = document.createElement("button");
      copyBtn.type = "button";
      copyBtn.className = "chat-code-copy";
      copyBtn.textContent = "Copy";
      copyBtn.addEventListener("click", async (e) => {
        e.stopPropagation();
        await copyTextSafe(codeText);
        showToast("Code copied");
      });
      const codeEl = document.createElement("code");
      codeEl.textContent = codeText;
      pre.appendChild(copyBtn);
      pre.appendChild(codeEl);
      container.appendChild(pre);
      last = fenceRe.lastIndex;
    }
    if (last < src.length) {
      appendInlineMarkdown(container, src.slice(last));
    }
  }

  function appendInlineMarkdown(container, text) {
    const re = /(`[^`]+`|\*\*[^*]+\*\*|https?:\/\/[^\s<>"']+)/gi;
    let last = 0;
    let m;
    while ((m = re.exec(text)) !== null) {
      if (m.index > last) {
        container.appendChild(document.createTextNode(text.slice(last, m.index)));
      }
      const tok = m[1];
      if (tok.startsWith("`") && tok.endsWith("`")) {
        const cd = document.createElement("code");
        cd.className = "chat-inline-code";
        cd.textContent = tok.slice(1, -1);
        container.appendChild(cd);
      } else if (tok.startsWith("**") && tok.endsWith("**")) {
        const st = document.createElement("strong");
        st.textContent = tok.slice(2, -2);
        container.appendChild(st);
      } else {
        const a = document.createElement("a");
        a.className = "chat-link";
        a.href = tok;
        a.textContent = tok;
        a.addEventListener("click", (e) => {
          e.preventDefault();
          e.stopPropagation();
          openLinkSafely(tok);
        });
        container.appendChild(a);
      }
      last = re.lastIndex;
    }
    if (last < text.length) {
      container.appendChild(document.createTextNode(text.slice(last)));
    }
  }

  function showPhoneMsgPopup(label, text, otpCode) {
    const el = document.getElementById("otp-toast");
    if (!el) return;
    lastOtpCode = String(otpCode || "");
    const lbl = document.getElementById("otp-toast-label");
    const cd = document.getElementById("otp-toast-code");
    const copyBtn = document.getElementById("btn-copy-otp");
    if (lbl) lbl.textContent = label || "Phone Message";
    if (cd) {
      cd.textContent = String(text || "");
      cd.classList.toggle("is-otp", !!lastOtpCode);
    }
    if (copyBtn) copyBtn.hidden = !lastOtpCode;
    el.hidden = false;
    clearTimeout(otpToastTimer);
    otpToastTimer = setTimeout(() => { el.hidden = true; }, 16000);
  }
  document.getElementById("btn-read-msg")?.addEventListener("click", () => {
    document.getElementById("otp-toast").hidden = true;
    alertViewTab = lastOtpCode ? "notifs" : "notifs";
    document.querySelectorAll("#alerts-tabs .filter-chip").forEach((b) => {
      b.classList.toggle("active", b.dataset.alertTab === "notifs");
    });
    switchTab("alerts");
    renderAlerts();
  });
  document.getElementById("btn-copy-otp")?.addEventListener("click", async () => {
    if (!lastOtpCode) return;
    await copyTextSafe(lastOtpCode);
    showToast(`Copied OTP: ${lastOtpCode}`);
    document.getElementById("otp-toast").hidden = true;
  });
  document.getElementById("btn-close-otp")?.addEventListener("click", () => {
    document.getElementById("otp-toast").hidden = true;
  });

  async function loadGallery() {
    const grid = document.getElementById("gallery-grid");
    const meta = document.getElementById("gallery-meta");
    if (!grid) return;
    grid.innerHTML = `<div class="chat-empty">Loading gallery...</div>`;
    try {
      const data = await api("/api/vault?recursive=1");
      const items = (data?.items || []).filter((it) => !it.is_dir);
      if (meta) meta.textContent = `${items.length} file${items.length === 1 ? "" : "s"} in PC Save Folder`;
      if (!items.length) {
        grid.innerHTML = `<div class="chat-empty">No files received yet.</div>`;
        return;
      }
      grid.innerHTML = "";
      for (const it of items) {
        const ext = extOf(it.name, false);
        const tile = document.createElement("div");
        tile.className = "gallery-tile";
        const th = document.createElement("div");
        th.className = "gallery-thumb";
        const dlUrl = withToken(`/api/vault/download?path=${encodeURIComponent(it.rel_path || it.name)}&preview=1`);
        if (IMAGE_EXTS.has(ext)) {
          const img = document.createElement("img");
          img.src = withToken(`/api/vault/thumb?path=${encodeURIComponent(it.rel_path || it.name)}`);
          img.loading = "lazy";
          img.onerror = () => { th.innerHTML = fileTypeSvg(ext, false); };
          th.appendChild(img);
        } else {
          th.innerHTML = fileTypeSvg(ext, false);
        }
        const cap = document.createElement("div");
        cap.className = "gallery-caption";
        cap.textContent = it.name;
        tile.appendChild(th);
        tile.appendChild(cap);
        tile.addEventListener("click", () => openPreviewModal(it.name, ext, dlUrl));
        grid.appendChild(tile);
      }
    } catch {
      grid.innerHTML = `<div class="chat-empty">Could not load gallery.</div>`;
    }
  }
  document.getElementById("btn-gallery-refresh")?.addEventListener("click", loadGallery);

  for (const btn of document.querySelectorAll("[data-media]")) {
    btn.addEventListener("click", async () => {
      const action = btn.getAttribute("data-media");
      try {
        await api("/api/media/control", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ action }),
        });
        showToast(`Media: ${action.replace("_", " ")}`);
      } catch (e) {
        showToast(e.message || "Media control failed");
      }
    });
  }

  let pendingPowerScheduleAction = "schedule_shutdown";
  for (const btn of document.querySelectorAll("[data-power]")) {
    btn.addEventListener("click", async () => {
      const action = btn.getAttribute("data-power");
      if (action === "schedule_shutdown" || action === "schedule_restart") {
        pendingPowerScheduleAction = action;
        const row = document.getElementById("power-schedule-row");
        if (row) row.hidden = false;
        return;
      }
      try {
        const r = await api("/api/power", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ action }),
        });
        if (info && r.shutdown_at_ms !== undefined) {
          info.shutdown_at_ms = r.shutdown_at_ms || null;
          renderShutdownBanner();
        }
        if (info && r.keep_awake !== undefined) {
          info.keep_awake = !!r.keep_awake;
          const kaBtn = document.getElementById("btn-keep-awake-toggle");
          if (kaBtn) {
            kaBtn.dataset.power = info.keep_awake ? "keep_awake_off" : "keep_awake_on";
            kaBtn.textContent = info.keep_awake ? "☕ Awake: ON" : "☕ Keep Awake";
            kaBtn.classList.toggle("btn-primary", !!info.keep_awake);
            kaBtn.classList.toggle("btn-soft", !info.keep_awake);
          }
        }
        showToast(r.message || `Done: ${action}`);
      } catch (e) {
        showToast(e.message || "Permission denied");
      }
    });
  }
  document.getElementById("btn-power-schedule-confirm")?.addEventListener("click", async () => {
    const mins = Math.max(1, Math.min(360, parseInt(document.getElementById("power-minutes")?.value || "15", 10) || 15));
    try {
      const r = await api("/api/power", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ action: pendingPowerScheduleAction, minutes: mins }),
      });
      if (info && r.shutdown_at_ms !== undefined) {
        info.shutdown_at_ms = r.shutdown_at_ms || null;
        renderShutdownBanner();
      }
      const row = document.getElementById("power-schedule-row");
      if (row) row.hidden = true;
      showToast(r.message || `Timer started (${mins} min)`);
    } catch (e) {
      showToast(e.message || "Failed");
    }
  });

  function queueOfflineMessage(payload) {
    if (!payload || !payload.text) return;
    offlineQueue.push(payload);
    if (offlineQueue.length > 50) offlineQueue.shift();
    try { localStorage.setItem("droplane_offline_queue", JSON.stringify(offlineQueue)); } catch {}
    renderOfflineQueue();
  }
  function renderOfflineQueue() {
    const card = document.getElementById("phone-offline-queue-card");
    const meta = document.getElementById("phone-queue-meta");
    if (!card || !meta) return;
    card.hidden = offlineQueue.length === 0;
    meta.textContent = `${offlineQueue.length} item${offlineQueue.length === 1 ? "" : "s"} waiting to sync`;
  }
  async function flushOfflineQueue() {
    if (!offlineQueue.length) return;
    const remaining = [];
    let sent = 0;
    for (const qItem of offlineQueue) {
      try {
        await api("/api/clipboard", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify(qItem),
        });
        sent++;
      } catch {
        remaining.push(qItem);
      }
    }
    offlineQueue = remaining;
    localStorage.setItem("droplane_offline_queue", JSON.stringify(offlineQueue));
    renderOfflineQueue();
    if (sent > 0) showToast(`Sent ${sent} queued message${sent === 1 ? "" : "s"}`);
  }
  document.getElementById("btn-flush-queue")?.addEventListener("click", flushOfflineQueue);
  window.addEventListener("online", flushOfflineQueue);
  renderOfflineQueue();

  function renderFolderRules() {
    const box = document.getElementById("folder-rules-list");
    if (!box) return;
    const rules = Array.isArray(info?.folder_rules) ? info.folder_rules : [];
    box.innerHTML = "";
    for (let i = 0; i < rules.length; i++) {
      const r = rules[i];
      const chip = document.createElement("span");
      chip.className = "rule-chip";
      chip.appendChild(document.createTextNode(`.${r.ext} → ${r.folder} `));
      const rmBtn = document.createElement("button");
      rmBtn.type = "button";
      rmBtn.title = "Remove";
      rmBtn.textContent = "✕";
      rmBtn.addEventListener("click", async () => {
        const next = rules.filter((_, idx) => idx !== i);
        await api("/api/settings", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ folder_rules: next }),
        });
        info.folder_rules = next;
        renderFolderRules();
      });
      chip.appendChild(rmBtn);
      box.appendChild(chip);
    }
  }
  document.getElementById("btn-add-rule")?.addEventListener("click", async () => {
    const extIn = document.getElementById("rule-ext-input");
    const fldIn = document.getElementById("rule-folder-input");
    const ext = (extIn?.value || "").trim().replace(/^\./, "").toLowerCase();
    const folder = (fldIn?.value || "").trim();
    if (!ext || !folder) return;
    const next = [...(info?.folder_rules || []), { ext, folder }];
    await api("/api/settings", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ folder_rules: next }),
    });
    info.folder_rules = next;
    extIn.value = "";
    fldIn.value = "";
    renderFolderRules();
    showToast(`Rule added: .${ext} → ${folder}`);
  });

  function renderPhoneRules() {
    const box = document.getElementById("ph-folder-rules-list");
    if (!box) return;
    const dirIn = document.getElementById("ph-save-dir-input");
    if (dirIn && document.activeElement !== dirIn) {
      dirIn.value = info?.save_dir || "";
    }
    const rules = Array.isArray(info?.folder_rules) ? info.folder_rules : [];
    box.innerHTML = "";
    if (!rules.length) {
      box.innerHTML = `<div class="card-meta">No custom rules yet. Add one below.</div>`;
      return;
    }
    for (let i = 0; i < rules.length; i++) {
      const r = rules[i];
      const chip = document.createElement("span");
      chip.className = "rule-chip";
      chip.appendChild(document.createTextNode(`.${r.ext} → ${r.folder} `));
      const rmBtn = document.createElement("button");
      rmBtn.type = "button";
      rmBtn.title = "Remove";
      rmBtn.textContent = "✕";
      rmBtn.addEventListener("click", async () => {
        const next = rules.filter((_, idx) => idx !== i);
        try {
          await api("/api/phone/settings", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ folder_rules: next }),
          });
          info.folder_rules = next;
          renderPhoneRules();
          showToast("Rule removed");
        } catch (err) {
          showToast(err.message || "Failed");
        }
      });
      chip.appendChild(rmBtn);
      box.appendChild(chip);
    }
  }
  document.getElementById("ph-btn-add-rule")?.addEventListener("click", async () => {
    const extIn = document.getElementById("ph-rule-ext-input");
    const fldIn = document.getElementById("ph-rule-folder-input");
    const ext = (extIn?.value || "").trim().replace(/^\./, "").toLowerCase();
    const folder = (fldIn?.value || "").trim();
    if (!ext || !folder) {
      showToast("Enter extension and folder name");
      return;
    }
    const next = [...(info?.folder_rules || []), { ext, folder }];
    try {
      await api("/api/phone/settings", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ folder_rules: next }),
      });
      info.folder_rules = next;
      extIn.value = "";
      fldIn.value = "";
      renderPhoneRules();
      showToast(`Rule added: .${ext} → ${folder}`);
    } catch (err) {
      showToast(err.message || "Failed");
    }
  });
  document.getElementById("ph-btn-save-dir")?.addEventListener("click", async () => {
    const dirIn = document.getElementById("ph-save-dir-input");
    const dir = (dirIn?.value || "").trim();
    if (!dir) {
      showToast("Enter a save location");
      return;
    }
    try {
      const res = await api("/api/phone/settings", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ save_dir: dir }),
      });
      if (info) info.save_dir = res.save_dir || dir;
      if (dirIn) dirIn.value = info?.save_dir || dir;
      showToast("Save location updated");
    } catch (err) {
      showToast(err.message || "Could not set folder");
    }
  });
  document.getElementById("phone-auto-save-folder")?.addEventListener("click", async () => {
    const rules = [
      { ext: "jpg", folder: "Photos" }, { ext: "jpeg", folder: "Photos" }, { ext: "png", folder: "Photos" },
      { ext: "mp4", folder: "Videos" }, { ext: "mkv", folder: "Videos" },
      { ext: "pdf", folder: "Documents" }, { ext: "docx", folder: "Documents" }, { ext: "txt", folder: "Documents" },
      { ext: "mp3", folder: "Audio" }, { ext: "apk", folder: "Apps" }, { ext: "zip", folder: "Archives" },
    ];
    try {
      await api("/api/phone/settings", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ folder_rules: rules }),
      });
      if (info) info.folder_rules = rules;
      renderPhoneRules();
      showToast("Smart folders applied");
    } catch (err) {
      showToast(err.message || "Failed");
    }
  });
  document.getElementById("set-otp-auto-chat")?.addEventListener("change", (e) => {
    api("/api/settings", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ otp_auto_chat: !!e.target.checked }),
    }).catch(() => {});
  });
  document.getElementById("set-chat-retention")?.addEventListener("change", (e) => {
    const days = Number(e.target.value) || 0;
    api("/api/settings", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ chat_media_retention_days: days }),
    }).then(() => showToast(days ? `Auto-delete set to ${days} days` : "Auto-delete disabled")).catch(() => {});
  });
  document.getElementById("btn-clean-chat-now")?.addEventListener("click", async () => {
    const res = await api("/api/chat/cleanup", { method: "POST" }).catch(() => null);
    showToast(res ? `Cleaned ${res.removed || 0} old media file(s)` : "Cleanup failed");
  });
  document.getElementById("btn-pick-mirror-dir")?.addEventListener("click", async () => {
    const res = await api("/api/settings/pick-mirror-dir", { method: "POST" }).catch(() => null);
    if (res && res.dir) {
      info.mirror_sync_dir = res.dir;
      renderSettings();
      showToast("Mirror folder updated");
    }
  });
  document.getElementById("set-mirror-enabled")?.addEventListener("change", (e) => {
    api("/api/settings", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ mirror_sync_enabled: !!e.target.checked }),
    }).then(() => showToast(e.target.checked ? "Mirror Mode enabled" : "Mirror Mode off")).catch(() => {});
  });
  document.getElementById("btn-clear-synced-photos")?.addEventListener("click", async () => {
    await api("/api/phone/synced-photos/clear", { method: "POST" }).catch(() => {});
    if (info) info.synced_photos_count = 0;
    renderSettings();
    showToast("Camera sync history reset");
  });
  document.getElementById("btn-open-camera-folder")?.addEventListener("click", () => {
    api("/api/open-save-dir", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ subfolder: "Camera Photos" }),
    }).catch(() => {});
  });
  document.getElementById("btn-open-mirror-dir")?.addEventListener("click", () => {
    api("/api/open-save-dir", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ mirror: true }),
    }).catch(() => {});
  });
  document.getElementById("btn-rules-preset")?.addEventListener("click", async () => {
    const preset = [
      { ext: "jpg", folder: "Photos" }, { ext: "jpeg", folder: "Photos" }, { ext: "png", folder: "Photos" },
      { ext: "mp4", folder: "Videos" }, { ext: "mkv", folder: "Videos" },
      { ext: "pdf", folder: "Documents" }, { ext: "docx", folder: "Documents" }, { ext: "txt", folder: "Documents" },
      { ext: "mp3", folder: "Audio" }, { ext: "apk", folder: "Apps" }, { ext: "zip", folder: "Archives" },
    ];
    await api("/api/settings", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ folder_rules: preset }),
    });
    if (info) info.folder_rules = preset;
    renderFolderRules();
    showToast("Smart sorting presets applied");
  });

  document.getElementById("btn-contacts-export")?.addEventListener("click", async () => {
    try {
      const res = await fetch(withToken("/api/phone/contacts/export"));
      if (!res.ok) {
        let msg = `Export failed (${res.status})`;
        try { const j = await res.json(); if (j?.error) msg = j.error; } catch {}
        showToast(msg);
        return;
      }
      const blob = await res.blob();
      const a = document.createElement("a");
      a.href = URL.createObjectURL(blob);
      a.download = "contacts_backup.csv";
      document.body.appendChild(a);
      a.click();
      a.remove();
      setTimeout(() => URL.revokeObjectURL(a.href), 5000);
      showToast("Contacts exported: contacts_backup.csv");
    } catch (e) {
      showToast(e?.message || "Export failed");
    }
  });
  document.getElementById("btn-contacts-import")?.addEventListener("click", () => {
    document.getElementById("contacts-import-file")?.click();
  });
  document.getElementById("contacts-import-file")?.addEventListener("change", async (e) => {
    const file = e.target.files?.[0];
    e.target.value = "";
    if (!file) return;
    try {
      const csvText = await file.text();
      const res = await fetch(withToken("/api/phone/contacts/import"), {
        method: "POST",
        headers: { "Content-Type": "text/csv; charset=utf-8" },
        body: csvText,
      });
      if (!res.ok) {
        let msg = `Import failed (${res.status})`;
        try { const j = await res.json(); if (j?.error) msg = j.error; } catch {}
        showToast(msg);
        return;
      }
      let msg = "Contacts imported";
      try {
        const j = await res.json();
        if (typeof j?.imported === "number") msg = `Imported ${j.imported} contacts`;
        else if (j?.message) msg = j.message;
      } catch {}
      showToast(msg);
    } catch (err) {
      showToast(err?.message || "Import failed");
    }
  });

  // Live PC Volume slider in Web Phone UI
  let volTimer = null;
  document.getElementById("web-pc-volume")?.addEventListener("input", (e) => {
    const val = Number(e.target.value);
    const vp = document.getElementById("web-pc-volume-pct");
    if (vp) vp.textContent = `${val}%`;
    clearTimeout(volTimer);
    volTimer = setTimeout(() => {
      api("/api/audio/volume", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ level: val, muted: false }),
      }).catch(() => {});
    }, 80);
  });

  // Remote Internet Tunnel controls (Cloudflare Quick Tunnel)
  function renderTunnelUi() {
    const t = tunnelStatus || {};
    const statusText = t.status === "running"
      ? "Live"
      : (t.status === "starting" ? "Starting..." : (t.status === "installing" ? "Downloading..." : (t.status === "error" ? "Error" : "Stopped")));
    const cls = "mirror-status-pill" + (t.status === "running" ? " on" : (t.status === "starting" || t.status === "installing" || t.status === "error" ? " warn" : ""));
    const running = t.status === "running" || t.status === "starting";
    const needInstall = !t.installed && t.status !== "installing";
    const inv = t.invite_url || t.url || "";

    for (const prefix of ["set", "qr"]) {
      const pill = document.getElementById(`${prefix}-tunnel-pill`);
      if (pill) { pill.textContent = statusText; pill.className = cls; }
      const bStart = document.getElementById(`btn-${prefix}-tunnel-start`.replace("btn-set-", "btn-"));
      const bStop = document.getElementById(`btn-${prefix}-tunnel-stop`.replace("btn-set-", "btn-"));
      const bInst = document.getElementById(`btn-${prefix}-tunnel-install`.replace("btn-set-", "btn-"));
      const bCopy = document.getElementById(`btn-${prefix}-tunnel-copy`.replace("btn-set-", "btn-"));
      const urlEl = document.getElementById(`${prefix}-tunnel-url`);
      if (bStart) bStart.hidden = running || needInstall || t.status === "installing";
      if (bStop) bStop.hidden = !running;
      if (bInst) bInst.hidden = !needInstall;
      if (bCopy) bCopy.hidden = !inv || t.status !== "running";
      if (urlEl) {
        if (t.status === "running" && inv) { urlEl.textContent = inv; urlEl.hidden = false; }
        else if (t.status === "error" && t.error) { urlEl.textContent = t.error; urlEl.hidden = false; }
        else { urlEl.hidden = true; }
      }
    }
    const bRot = document.getElementById("btn-tunnel-rotate");
    if (bRot) bRot.hidden = !t.remote_key && t.status !== "running";
  }

  async function fetchTunnelStatus() {
    if (!isHostMode) return;
    const data = await api("/api/tunnel/status").catch(() => null);
    if (data) {
      tunnelStatus = data;
      renderTunnelUi();
    }
  }
  async function doTunnelInstall() {
    showToast("Downloading official Cloudflare tunnel helper...");
    tunnelStatus.status = "installing";
    renderTunnelUi();
    try {
      const r = await api("/api/tunnel/install", { method: "POST" });
      if (r?.tunnel) tunnelStatus = r.tunnel;
      showToast("Tunnel helper installed! Ready to start.");
    } catch (e) {
      showToast(e.message || "Download failed");
    }
    renderTunnelUi();
  }
  async function doTunnelStart() {
    showToast("Starting encrypted internet link...");
    try {
      const r = await api("/api/tunnel/start", { method: "POST" });
      if (r?.tunnel) tunnelStatus = r.tunnel;
      renderTunnelUi();
    } catch (e) {
      showToast(e.message || "Could not start link");
    }
  }
  async function doTunnelStop() {
    const r = await api("/api/tunnel/stop", { method: "POST" }).catch(() => null);
    if (r?.tunnel) tunnelStatus = r.tunnel;
    renderTunnelUi();
    showToast("Internet link stopped");
  }
  async function doTunnelCopy() {
    const inv = tunnelStatus?.invite_url || tunnelStatus?.url || "";
    if (!inv) return;
    await copyTextSafe(inv);
    showToast("Private invite link copied");
  }
  for (const id of ["btn-tunnel-install", "btn-qr-tunnel-install"]) {
    document.getElementById(id)?.addEventListener("click", doTunnelInstall);
  }
  for (const id of ["btn-tunnel-start", "btn-qr-tunnel-start"]) {
    document.getElementById(id)?.addEventListener("click", doTunnelStart);
  }
  for (const id of ["btn-tunnel-stop", "btn-qr-tunnel-stop"]) {
    document.getElementById(id)?.addEventListener("click", doTunnelStop);
  }
  for (const id of ["btn-tunnel-copy", "btn-qr-tunnel-copy"]) {
    document.getElementById(id)?.addEventListener("click", doTunnelCopy);
  }
  document.getElementById("btn-tunnel-rotate")?.addEventListener("click", async () => {
    const r = await api("/api/tunnel/rotate-key", { method: "POST" }).catch(() => null);
    if (r?.tunnel) tunnelStatus = r.tunnel;
    renderTunnelUi();
    showToast("New private invite key generated");
  });

  // Add Remote PC (PC <-> PC) Modal
  document.getElementById("btn-add-peer")?.addEventListener("click", () => {
    document.getElementById("peer-name-input").value = "";
    document.getElementById("peer-url-input").value = "";
    document.getElementById("peer-modal").hidden = false;
  });
  for (const id of ["btn-close-peer", "btn-peer-cancel"]) {
    document.getElementById(id)?.addEventListener("click", () => {
      document.getElementById("peer-modal").hidden = true;
    });
  }
  document.getElementById("btn-peer-save")?.addEventListener("click", async () => {
    const name = (document.getElementById("peer-name-input").value || "").trim();
    const url = (document.getElementById("peer-url-input").value || "").trim();
    if (!url) { showToast("Enter the other PC's link or IP"); return; }
    try {
      const r = await api("/api/peer/save", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ name, url }),
      });
      if (info) info.peer_devices = r.peers || [];
      renderPeers();
      document.getElementById("peer-modal").hidden = true;
      showToast("Remote PC saved");
    } catch (e) {
      showToast(e.message || "Invalid PC link");
    }
  });

  // Live Speed Graph
  function drawSpeedGraph() {
    const cv = document.getElementById("session-speed-graph");
    if (!cv || !speedGraphVisible) return;
    const ctx = cv.getContext("2d");
    const w = cv.width, h = cv.height;
    ctx.clearRect(0, 0, w, h);
    if (speedSamples.length < 2) return;
    const maxV = Math.max(1024 * 1024, ...speedSamples);
    ctx.beginPath();
    ctx.strokeStyle = "#0094c6";
    ctx.lineWidth = 2;
    for (let i = 0; i < speedSamples.length; i++) {
      const x = (i / Math.max(1, speedSamples.length - 1)) * w;
      const y = h - 6 - (speedSamples[i] / maxV) * (h - 14);
      if (i === 0) ctx.moveTo(x, y); else ctx.lineTo(x, y);
    }
    ctx.stroke();
  }
  document.getElementById("btn-session-graph")?.addEventListener("click", () => {
    speedGraphVisible = !speedGraphVisible;
    const cv = document.getElementById("session-speed-graph");
    if (cv) cv.hidden = !speedGraphVisible;
    if (speedGraphVisible) drawSpeedGraph();
  });
  setInterval(() => {
    if (!transferSession || !info?.transfers?.length) return;
    const active = info.transfers.find((t) => t.status === "active");
    if (active && active.speed_bps >= 0) {
      speedSamples.push(active.speed_bps || 0);
      if (speedSamples.length > 40) speedSamples.shift();
      drawSpeedGraph();
    }
  }, 800);

  // Confirmation Modal helper (Delete All Chat / Remove Device)
  let confirmActionFn = null;
  function showConfirmModal(title, desc, okLabel, onConfirm) {
    const m = document.getElementById("confirm-modal");
    if (!m) {
      if (window.confirm(`${title}\n${desc}`)) onConfirm?.();
      return;
    }
    document.getElementById("confirm-modal-title").textContent = title;
    document.getElementById("confirm-modal-desc").textContent = desc;
    document.getElementById("btn-confirm-ok").textContent = okLabel || "Confirm";
    confirmActionFn = onConfirm;
    m.hidden = false;
  }
  document.getElementById("btn-confirm-cancel")?.addEventListener("click", () => {
    document.getElementById("confirm-modal").hidden = true;
    confirmActionFn = null;
  });
  document.getElementById("btn-confirm-ok")?.addEventListener("click", async () => {
    const fn = confirmActionFn;
    confirmActionFn = null;
    document.getElementById("confirm-modal").hidden = true;
    if (fn) await fn();
  });

  // Device Overflow Menu (safely away from Send)
  let devCtxTarget = null;
  function hideDevCtxMenu() {
    const m = document.getElementById("dev-ctx-menu");
    if (m) m.hidden = true;
    devCtxTarget = null;
  }
  function openDevCtxMenu(anchorEl, dev) {
    hideChatCtxMenu();
    const m = document.getElementById("dev-ctx-menu");
    if (!m) return;
    devCtxTarget = dev;
    document.getElementById("dev-ctx-pause").textContent = dev.paused ? "Resume receiving" : "Pause receiving";
    m.hidden = false;
    const rect = anchorEl.getBoundingClientRect();
    const mw = m.offsetWidth || 170;
    const mh = m.offsetHeight || 96;
    m.style.left = Math.min(window.innerWidth - mw - 10, Math.max(8, rect.right - mw)) + "px";
    m.style.top = Math.min(window.innerHeight - mh - 10, Math.max(8, rect.bottom + 6)) + "px";
  }
  document.getElementById("dev-ctx-pause")?.addEventListener("click", async () => {
    const dev = devCtxTarget; hideDevCtxMenu();
    if (!dev) return;
    const res = await api("/api/device/pause", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ id: dev.id, paused: !dev.paused }),
    }).catch(() => null);
    if (res?.devices) info.devices = res.devices;
    renderDevices();
    showToast(!dev.paused ? `Paused ${dev.name}` : `Resumed ${dev.name}`);
  });
  document.getElementById("dev-ctx-remove")?.addEventListener("click", () => {
    const dev = devCtxTarget; hideDevCtxMenu();
    if (!dev) return;
    showConfirmModal(
      "Remove device?",
      `Remove "${dev.name}" from your saved devices list?`,
      "Remove",
      async () => {
        const res = await api("/api/pair", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ id: dev.id, remove: true }),
        });
        info.devices = res.devices;
        renderDevices();
        showToast(`Removed ${dev.name}`);
      }
    );
  });

  // Chat 3-dot / Long-press Context Menu
  let ctxTargetItem = null;
  function hideChatCtxMenu() {
    const menu = document.getElementById("chat-ctx-menu");
    if (menu) menu.hidden = true;
    ctxTargetItem = null;
  }
  function openChatCtxMenuAt(x, y, item) {
    hideDevCtxMenu();
    const menu = document.getElementById("chat-ctx-menu");
    if (!menu) return;
    ctxTargetItem = item;
    document.getElementById("ctx-pin").textContent = item.pinned ? "Unpin" : "Pin";
    const openEl = document.getElementById("ctx-open");
    if (openEl) openEl.hidden = !item.media_url;
    const saveEl = document.getElementById("ctx-save");
    if (saveEl) {
      saveEl.hidden = !item.media_url;
      saveEl.textContent = isHostMode ? "Save copy" : "Download";
    }
    menu.hidden = false;
    const vw = window.innerWidth;
    const vh = window.innerHeight;
    const mw = menu.offsetWidth || 168;
    const mh = menu.offsetHeight || 190;
    menu.style.left = Math.min(vw - mw - 10, Math.max(8, x - mw + 24)) + "px";
    menu.style.top = Math.min(vh - mh - 10, Math.max(8, y + 6)) + "px";
  }
  function openChatCtxMenu(anchorEl, item) {
    const rect = anchorEl.getBoundingClientRect();
    openChatCtxMenuAt(rect.right, rect.bottom, item);
  }
  // ---- Info Guide Modal (Simple English explanations for Network & Firewall) ----
  const INFO_GUIDES = {
    tunnel: {
      title: "Internet Tunnel",
      sections: [
        { head: "What is it?", body: "It creates a private internet link so your phone and PC can connect even when they are NOT on the same Wi-Fi — for example, on mobile data or in a different house." },
        { head: "When to use it", body: "Turn this on when your phone is away from your PC's Wi-Fi. You do not need to change any router settings." },
        { head: "How to use it", body: "Click Start Internet Link, then copy the invite link (or scan its QR code) and open or paste it on your other device. Click Stop Link anytime to turn it off." },
        { head: "Is it safe?", body: "Yes. The connection is encrypted and locked with a private secret key, so strangers cannot see or open your files." },
      ],
    },
    remote_addr: {
      title: "Custom Remote Address",
      sections: [
        { head: "What is it?", body: "An optional box where you can paste your own connection address if you already use a private VPN app (like Tailscale or ZeroTier) or your own domain name." },
        { head: "When to use it", body: "Skip this if you don't use those tools — the normal Internet Tunnel above is much easier for most people." },
        { head: "Example", body: "Paste something like http://100.64.10.20:4747 (Tailscale IP) or https://drop.yourdomain.com, then click Save." },
      ],
    },
    firewall: {
      title: "Firewall Access (Port 4747)",
      sections: [
        { head: "What is it?", body: "Windows Firewall can sometimes block your phone from finding your PC on the same Wi-Fi." },
        { head: "When to use it", body: "Click Allow if your phone keeps saying \"Connecting...\", cannot see your PC, or file transfers fail to start on Wi-Fi." },
        { head: "Is it safe?", body: "Yes. It only lets DropLane talk on port 4747 so your own devices can connect. Windows will ask for permission once." },
      ],
    },
    autostart: {
      title: "Run in Background on Startup",
      sections: [
        { head: "What is it?", body: "Starts DropLane quietly in the background whenever you turn on your PC — no window pops up." },
        { head: "Why it helps", body: "Files and messages from your phone arrive automatically even when you haven't opened DropLane." },
      ],
    },
  };

  function openInfoGuide(key) {
    const data = INFO_GUIDES[key];
    const modal = document.getElementById("info-guide-modal");
    const titleEl = document.getElementById("info-guide-title");
    const bodyEl = document.getElementById("info-guide-body");
    if (!data || !modal || !titleEl || !bodyEl) return;
    titleEl.textContent = data.title;
    bodyEl.innerHTML = "";
    for (const sec of data.sections) {
      const box = document.createElement("div");
      box.className = "info-guide-point";
      const h = document.createElement("strong");
      h.textContent = sec.head;
      const p = document.createElement("span");
      p.textContent = sec.body;
      box.appendChild(h);
      box.appendChild(p);
      bodyEl.appendChild(box);
    }
    modal.hidden = false;
  }
  document.querySelectorAll(".info-icon-btn").forEach((btn) => {
    btn.addEventListener("click", (e) => {
      e.preventDefault();
      e.stopPropagation();
      openInfoGuide(btn.dataset.info);
    });
  });
  for (const id of ["btn-close-info-guide", "btn-ok-info-guide"]) {
    document.getElementById(id)?.addEventListener("click", () => {
      document.getElementById("info-guide-modal").hidden = true;
    });
  }
  document.getElementById("info-guide-modal")?.addEventListener("click", (e) => {
    if (e.target.id === "info-guide-modal") e.target.hidden = true;
  });

  // ---- Custom Right-Click Copy Menu for Selected Text (PC WebView2) ----
  let pendingSelectedText = "";
  function hideTextSelMenu() {
    const tm = document.getElementById("text-sel-menu");
    if (tm) tm.hidden = true;
  }
  document.addEventListener("contextmenu", (e) => {
    const sel = (window.getSelection?.()?.toString() || "");
    if (sel && sel.trim().length > 0) {
      e.preventDefault();
      hideChatCtxMenu();
      hideDevCtxMenu();
      pendingSelectedText = sel;
      const tm = document.getElementById("text-sel-menu");
      if (!tm) return;
      tm.hidden = false;
      const mw = tm.offsetWidth || 170;
      const mh = tm.offsetHeight || 44;
      tm.style.left = Math.min(window.innerWidth - mw - 10, Math.max(8, e.clientX)) + "px";
      tm.style.top = Math.min(window.innerHeight - mh - 10, Math.max(8, e.clientY)) + "px";
    }
  });
  document.getElementById("sel-ctx-copy")?.addEventListener("click", async () => {
    const txt = pendingSelectedText || (window.getSelection?.()?.toString() || "");
    hideTextSelMenu();
    if (txt) {
      await copyTextSafe(txt);
      showToast("Copied selected text");
    }
  });
  document.addEventListener("click", (e) => {
    const menu = document.getElementById("chat-ctx-menu");
    if (menu && !menu.hidden && !menu.contains(e.target)) hideChatCtxMenu();
    const dmenu = document.getElementById("dev-ctx-menu");
    if (dmenu && !dmenu.hidden && !dmenu.contains(e.target)) hideDevCtxMenu();
    const tmenu = document.getElementById("text-sel-menu");
    if (tmenu && !tmenu.hidden && !tmenu.contains(e.target)) hideTextSelMenu();
  });
  document.getElementById("ctx-open")?.addEventListener("click", async () => {
    const c = ctxTargetItem; hideChatCtxMenu();
    if (!c || !c.media_url) return;
    if (isHostMode) {
      await api("/api/chat/open", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ media_url: c.media_url }),
      }).catch(() => window.open(withToken(c.media_url), "_blank"));
    } else {
      window.open(withToken(c.media_url), "_blank");
    }
  });
  document.getElementById("ctx-pin")?.addEventListener("click", async () => {
    const c = ctxTargetItem; hideChatCtxMenu();
    if (!c) return;
    await api(`/api/clipboard/${encodeURIComponent(c.id)}/pin`, { method: "POST" });
  });
  document.getElementById("ctx-copy")?.addEventListener("click", async () => {
    const c = ctxTargetItem; hideChatCtxMenu();
    if (!c) return;
    await copyTextSafe(c.text || c.media_name || "");
    showToast("Copied");
  });
  document.getElementById("ctx-save")?.addEventListener("click", async () => {
    const c = ctxTargetItem; hideChatCtxMenu();
    if (!c || !c.media_url) return;
    if (isHostMode) {
      try {
        await api("/api/chat/save", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ id: c.id }),
        });
        showToast(`Saved ${c.media_name || "file"}`);
      } catch {
        showToast("Save failed");
      }
    } else {
      const a = document.createElement("a");
      a.href = withToken(c.media_url);
      a.download = c.media_name || "download";
      document.body.appendChild(a);
      a.click();
      a.remove();
    }
  });
  document.getElementById("ctx-delete")?.addEventListener("click", async () => {
    const c = ctxTargetItem; hideChatCtxMenu();
    if (!c) return;
    await api(`/api/clipboard/${encodeURIComponent(c.id)}`, { method: "DELETE" });
  });

  setInterval(renderShutdownBanner, 1000);

  refreshInfo().then(() => {
    if (info?.authorized) {
      connectSse();
      if (isHostMode) fetchTunnelStatus();
    }
  }).catch(() => {});
})();
