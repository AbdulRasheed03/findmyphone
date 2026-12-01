{
const DEMO = document.documentElement.dataset.demo === "true";
const $ = (id) => document.getElementById(id);
const esc = (v) => String(v ?? "").replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));

let token = null;
try { token = sessionStorage.getItem("fmp_token"); } catch (e) {}
let devices = [];
let current = null;
let timer = null;
let myEmail = null;

/* ---------------- API layer (real server or demo) ---------------- */

async function http(method, path, body) {
  const res = await fetch(path, {
    method,
    headers: { "Content-Type": "application/json", ...(token ? { Authorization: "Bearer " + token } : {}) },
    body: body ? JSON.stringify(body) : undefined,
  });
  if (res.status === 401 && token) { logout(); throw new Error("Session expired, please sign in again"); }
  if (!res.ok) {
    let msg = res.statusText;
    try { const j = await res.json(); msg = typeof j.detail === "string" ? j.detail : "Please check the form"; } catch (e) {}
    throw new Error(msg);
  }
  return res.status === 204 ? null : res.json();
}

const demo = (() => {
  const now = Date.now();
  const base = [3.1335, 101.6865];
  const locs = Array.from({ length: 12 }, (_, i) => ({
    lat: base[0] + Math.sin(i / 2) * 0.004 + i * 0.0006,
    lon: base[1] + Math.cos(i / 3) * 0.005 - i * 0.0004,
    accuracy: 8 + (i % 4) * 3,
    recorded_at: new Date(now - i * 5 * 60000).toISOString(),
  }));
  const cmds = [
    { id: 3, type: "lock", status: "done", result: "Screen locked", created_at: new Date(now - 50 * 60000).toISOString() },
    { id: 2, type: "ring", status: "done", result: "Rang for 30s", created_at: new Date(now - 95 * 60000).toISOString() },
  ];
  const alerts = [
    { id: 2, type: "unlock_failed", detail: "3 wrong PIN attempts", created_at: new Date(now - 40 * 60000).toISOString() },
    { id: 1, type: "sim_changed", detail: "SIM card was replaced", created_at: new Date(now - 6 * 3600000).toISOString() },
  ];
  const dev = { id: "demo", name: "My iQOO 15", model: "iQOO 15", last_battery: 64, last_seen: locs[0].recorded_at };
  return {
    devices: async () => [dev],
    locations: async () => locs,
    commands: async () => cmds,
    alerts: async () => alerts,
    send: async (type) => {
      const results = { ring: "Rang for 30s", stop_ring: "Ringing stopped", locate_now: "Fresh location sent", lock: "Screen locked", wipe: "Erase started" };
      const c = { id: cmds.length + 10, type, status: "done", result: results[type], created_at: new Date().toISOString() };
      cmds.unshift(c);
      return c;
    },
    pair: async () => ({ code: "K7QM4XPA" }),
  };
})();

const api = DEMO ? demo : {
  devices: () => http("GET", "/api/devices"),
  locations: (id) => http("GET", `/api/devices/${encodeURIComponent(id)}/locations?limit=50`),
  commands: (id) => http("GET", `/api/devices/${encodeURIComponent(id)}/commands`),
  alerts: (id) => http("GET", `/api/devices/${encodeURIComponent(id)}/alerts`),
  send: (type, extra = {}) => http("POST", `/api/devices/${encodeURIComponent(current)}/commands`, { type, ...extra }),
  pair: (name) => http("POST", "/api/devices/pairing-code", { device_name: name }),
  me: () => http("GET", "/api/me"),
  family: () => http("GET", "/api/family"),
  addFamily: (email) => http("POST", "/api/family", { email }),
  removeFamily: (email) => http("DELETE", `/api/family/${encodeURIComponent(email)}`),
};

/* ---------------- map: Leaflet when available, SVG fallback ---------------- */

const map = (() => {
  const el = $("map");
  if (!DEMO && window.L) {
    const m = L.map(el, { zoomControl: true }).setView([3.139, 101.6869], 13);
    L.tileLayer("https://tile.openstreetmap.org/{z}/{x}/{y}.png", { maxZoom: 19, attribution: "&copy; OpenStreetMap" }).addTo(m);
    const icon = L.divIcon({ className: "", html: '<div class="dot-marker"></div>', iconSize: [18, 18], iconAnchor: [9, 9] });
    let marker = null, trail = null, circle = null;
    // The map is created while the dashboard is still hidden (size 0), so
    // Leaflet must re-measure once the container becomes visible or resizes.
    if (window.ResizeObserver) new ResizeObserver(() => m.invalidateSize()).observe(el);
    return {
      draw(locs) {
        m.invalidateSize();
        [marker, trail, circle].forEach((x) => x && x.remove());
        if (!locs.length) return;
        const pts = locs.map((l) => [l.lat, l.lon]);
        trail = L.polyline(pts, { color: "#e8251a", weight: 3, opacity: 0.5 }).addTo(m);
        circle = L.circle(pts[0], { radius: locs[0].accuracy || 20, color: "#e8251a", weight: 1, fillOpacity: 0.08 }).addTo(m);
        marker = L.marker(pts[0], { icon }).addTo(m);
        m.setView(pts[0], Math.max(m.getZoom(), 15));
      },
    };
  }
  // SVG fallback: stylised street grid with the trail projected on it.
  let last = [];
  const draw = () => {
    const W = el.clientWidth, H = el.clientHeight;
    const locs = last;
    let g = "";
    for (let x = 0; x < W; x += 64) g += `<line x1="${x}" y1="0" x2="${x + 40}" y2="${H}" stroke="var(--line)" stroke-width="${x % 192 ? 1 : 5}"/>`;
    for (let y = 0; y < H; y += 56) g += `<line x1="0" y1="${y}" x2="${W}" y2="${y - 30}" stroke="var(--line)" stroke-width="${y % 168 ? 1 : 5}"/>`;
    g += `<path d="M0 ${H * 0.72} C ${W * 0.3} ${H * 0.6}, ${W * 0.55} ${H * 0.95}, ${W} ${H * 0.8}" stroke="light-dark(#9fc4dd,#23415a)" stroke-width="26" fill="none"/>`;
    if (locs.length) {
      const lats = locs.map((l) => l.lat), lons = locs.map((l) => l.lon);
      const pad = 0.002;
      const [a, b, c, d] = [Math.min(...lats) - pad, Math.max(...lats) + pad, Math.min(...lons) - pad, Math.max(...lons) + pad];
      const px = (l) => [((l.lon - c) / (d - c)) * W, H - ((l.lat - a) / (b - a)) * H];
      const pts = locs.map(px);
      g += `<polyline points="${pts.map((p) => p.join(",")).join(" ")}" fill="none" stroke="#e8251a" stroke-width="3" stroke-opacity=".45" stroke-linejoin="round"/>`;
      pts.slice(1).forEach((p) => (g += `<circle cx="${p[0]}" cy="${p[1]}" r="3" fill="#e8251a" fill-opacity=".5"/>`));
      const [x, y] = pts[0];
      g += `<circle class="pulse" cx="${x}" cy="${y}" r="16" fill="#e8251a"/><circle cx="${x}" cy="${y}" r="9" fill="#e8251a" stroke="#fff" stroke-width="3"/>`;
    }
    el.innerHTML = `<svg role="img" aria-label="Map showing the phone's recent trail">${g}</svg>`;
  };
  const ro = new ResizeObserver(draw);
  ro.observe(el);
  return { draw(locs) { last = locs; draw(); } };
})();

/* ---------------- rendering ---------------- */

const ago = (iso) => {
  if (!iso) return "-";
  const s = Math.max(0, (Date.now() - new Date(iso.endsWith("Z") || iso.includes("+") ? iso : iso + "Z")) / 1000);
  if (s < 60) return "just now";
  if (s < 3600) return Math.round(s / 60) + " min ago";
  if (s < 86400) return Math.round(s / 3600) + " h ago";
  return Math.round(s / 86400) + " d ago";
};
const LABEL = { ring: "Ring", stop_ring: "Stop ring", locate_now: "Locate now", lock: "Lock", wipe: "Erase",
  sim_changed: "SIM changed", unlock_failed: "Wrong unlock attempts", device_admin_disabled: "Protection turned off", boot: "Phone restarted", low_battery: "Low battery",
  sms_command: "SMS command", sms_code_failed: "Wrong SMS code" };

function renderList(el, items, fmt, emptyText) {
  el.innerHTML = items.length ? items.map(fmt).join("") : `<li class="empty">${esc(emptyText)}</li>`;
}

async function refresh() {
  if (!current) return;
  try {
    const [locs, cmds, alerts, devs] = await Promise.all([api.locations(current), api.commands(current), api.alerts(current), api.devices()]);
    devices = devs;
    const dev = devices.find((d) => d.id === current) || {};
    map.draw(locs);
    const l = locs[0];
    $("lastSeen").textContent = ago(dev.last_seen);
    $("battery").textContent = dev.last_battery != null ? dev.last_battery + "%" : "-";
    $("accuracy").textContent = l && l.accuracy != null ? "±" + Math.round(l.accuracy) + " m" : "-";
    $("coords").textContent = l ? `${l.lat.toFixed(4)}, ${l.lon.toFixed(4)}` : "No location yet";
    renderList($("alerts"), alerts, (a) =>
      `<li><span><span class="tag alert">${esc(LABEL[a.type] || a.type)}</span><br>${esc(a.detail || "")}</span><span class="when">${esc(ago(a.created_at))}</span></li>`, "No alerts");
    renderList($("commands"), cmds, (c) =>
      `<li><span><span class="tag ${c.status === "done" ? "done" : ""}">${esc(LABEL[c.type] || c.type)}</span> ${esc(c.status)}${c.result ? "<br>" + esc(c.result) : ""}</span><span class="when">${esc(ago(c.created_at))}</span></li>`, "Nothing sent yet");
  } catch (e) {
    $("actionStatus").textContent = e.message;
  }
}

async function loadDevices() {
  devices = await api.devices();
  const sel = $("deviceSelect");
  sel.innerHTML = devices.length
    ? devices.map((d) => `<option value="${esc(d.id)}">${esc(d.name)}${d.owner && d.owner !== myEmail ? " · " + esc(d.owner) : ""}</option>`).join("")
    : `<option value="">No devices yet</option>`;
  current = devices.length ? (devices.find((d) => d.id === current) ? current : devices[0].id) : null;
  sel.value = current || "";
  if (!current) {
    $("actionStatus").textContent = "Add your phone with the Add device button to start.";
    map.draw([]);
  }
  await refresh();
}

function showApp() {
  $("login").hidden = true;
  $("app").hidden = false;
  $("demoNote").hidden = !DEMO;
  $("logoutBtn").hidden = DEMO;
  $("familyBtn").hidden = true;
  if (!DEMO) {
    api.me().then((m) => {
      myEmail = m.email;
      $("familyBtn").hidden = !m.is_master;
      return loadDevices();
    }).catch((e) => ($("actionStatus").textContent = e.message));
  } else {
    loadDevices().catch((e) => ($("actionStatus").textContent = e.message));
  }
  clearInterval(timer);
  timer = setInterval(refresh, 15000);
}

function logout() {
  token = null;
  try { sessionStorage.removeItem("fmp_token"); } catch (e) {}
  clearInterval(timer);
  $("app").hidden = true;
  $("login").hidden = false;
}

/* ---------------- events ---------------- */

async function auth(path) {
  const email = $("email").value, password = $("password").value;
  $("loginError").textContent = "";
  try {
    const r = await http("POST", path, { email, password });
    token = r.access_token;
    try { sessionStorage.setItem("fmp_token", token); } catch (e) {}
    showApp();
  } catch (e) { $("loginError").textContent = e.message; }
}
$("loginForm").addEventListener("submit", (e) => { e.preventDefault(); auth("/api/auth/login"); });
$("registerBtn").addEventListener("click", () => { if ($("loginForm").reportValidity()) auth("/api/auth/register"); });
$("logoutBtn").addEventListener("click", logout);
$("deviceSelect").addEventListener("change", (e) => { current = e.target.value; refresh(); });

async function send(type, extra) {
  if (!current) return;
  const btns = document.querySelectorAll(".actions .btn");
  btns.forEach((b) => (b.disabled = true));
  try {
    await api.send(type, extra);
    $("actionStatus").textContent = DEMO
      ? `${LABEL[type]} sent. In the real app the phone acts within about 30 seconds.`
      : `${LABEL[type]} sent. The phone picks it up within about 30 seconds.`;
    refresh();
  } catch (e) {
    $("actionStatus").textContent = e.message;
    throw e;
  } finally {
    btns.forEach((b) => (b.disabled = false));
  }
}
document.querySelectorAll("[data-cmd]").forEach((b) => b.addEventListener("click", () => send(b.dataset.cmd).catch(() => {})));

document.querySelectorAll("[data-close]").forEach((b) => b.addEventListener("click", () => b.closest("dialog").close()));

$("addDeviceBtn").addEventListener("click", () => {
  $("pairStep1").hidden = false;
  $("pairStep2").hidden = true;
  $("pairDialog").showModal();
});
$("pairForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  try {
    const r = await api.pair($("pairName").value.trim());
    $("pairCode").textContent = r.code;
    $("pairStep1").hidden = true;
    $("pairStep2").hidden = false;
  } catch (err) { $("actionStatus").textContent = err.message; $("pairDialog").close(); }
});
$("pairDialog").addEventListener("close", () => loadDevices().catch(() => {}));

async function loadFamily() {
  const rows = await api.family();
  renderList($("familyList"), rows, (r) =>
    `<li><span>${esc(r.email)}<br><span class="muted small">${r.registered ? `Signed up · ${r.devices} phone${r.devices === 1 ? "" : "s"}` : "Not signed up yet"}</span></span>` +
    `<button type="button" class="btn ghost" data-remove="${esc(r.email)}">Remove</button></li>`, "No family members yet");
  $("familyList").querySelectorAll("[data-remove]").forEach((b) => b.addEventListener("click", async () => {
    try { await api.removeFamily(b.dataset.remove); await loadFamily(); loadDevices().catch(() => {}); }
    catch (e) { $("familyError").textContent = e.message; }
  }));
}
$("familyBtn").addEventListener("click", () => {
  $("familyEmail").value = "";
  $("familyError").textContent = "";
  $("familyDialog").showModal();
  loadFamily().catch((e) => ($("familyError").textContent = e.message));
});
$("familyForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  $("familyError").textContent = "";
  try { await api.addFamily($("familyEmail").value.trim()); $("familyEmail").value = ""; await loadFamily(); }
  catch (err) { $("familyError").textContent = err.message; }
});

$("wipeBtn").addEventListener("click", () => {
  $("wipePassword").value = "";
  $("wipeError").textContent = "";
  $("wipeDialog").showModal();
});
$("wipeForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  try {
    await send("wipe", { confirm_password: $("wipePassword").value });
    $("wipeDialog").close();
  } catch (err) { $("wipeError").textContent = err.message; }
});

if (DEMO || token) showApp(); else $("login").hidden = false;
}
