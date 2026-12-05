import { renderLegend, renderLineChart } from "/charts.js?v=20261206m";

const state = {
  cloudMode: false,
  hosts: [],
  hostStatus: {}, // hostId -> 'online' | 'offline' | 'unknown'
  activeHostId: "",
  view: "monitor",
  windowSec: 0,
  pollMs: 2000,
  tableVisible: false,
  lastMetrics: null,
  pollTimer: null,
  isPolling: false,
  editingHostId: null,
  editingPresetId: null,
  tasks: [],
  history: [],
  ws: null,
  term: null,
  fitAddon: null,
  modCtrl: false,
  modAlt: false,
  authPromptOpen: false,
  agentDetect: null,
  agentConfig: null,
  agentModeOverride: null, // null | 'vps' | 'apikey'
  agentSession: null,
  agentTaskId: null,
  agentPollTimer: null,
  agentThreadId: null,
  agentThreadData: null,
  agentThreads: [],
  agentInspectorTab: "steps",
  hostFilter: "",
  hostListSig: "",
  kpiNums: { cpu: 0, mem: 0, load: 0, net: 0 },
};

const $ = (id) => document.getElementById(id);

function canAnimate() {
  return Boolean(window.gsap) && !window.matchMedia?.("(prefers-reduced-motion: reduce)")?.matches;
}

function tweenKpiNumber(key, el, target, fmtFn) {
  if (!canAnimate() || !Number.isFinite(target)) {
    state.kpiNums[key] = target;
    el.textContent = fmtFn(target);
    return;
  }
  const proxy = { v: Number.isFinite(state.kpiNums[key]) ? state.kpiNums[key] : target };
  state.kpiNums[key] = target;
  window.gsap.to(proxy, {
    v: target,
    duration: 0.42,
    ease: "power2.out",
    overwrite: true,
    onUpdate: () => {
      el.textContent = fmtFn(proxy.v);
    },
  });
}

function fmtBytes(bytes) {
  if (!Number.isFinite(bytes) || bytes <= 0) return "0 B";
  const units = ["B", "KB", "MB", "GB", "TB"];
  const idx = Math.min(units.length - 1, Math.floor(Math.log(bytes) / Math.log(1024)));
  const val = bytes / Math.pow(1024, idx);
  return `${val >= 100 ? Math.round(val) : val.toFixed(1)} ${units[idx]}`;
}

function fmtUptime(sec) {
  if (!Number.isFinite(sec) || sec <= 0) return "—";
  const d = Math.floor(sec / 86400);
  const h = Math.floor((sec % 86400) / 3600);
  const m = Math.floor((sec % 3600) / 60);
  if (d > 0) return `${d}d ${h}h`;
  if (h > 0) return `${h}h ${m}m`;
  return `${m}m`;
}

async function api(url, opts = {}) {
  const res = await fetch(url, {
    headers: { "Content-Type": "application/json" },
    ...opts,
  });
  const data = await res.json().catch(() => ({}));
  if (res.status === 401 && data.accountAuthRequired) {
    showAccountGate(true);
    throw new Error("Account authentication required");
  }
  if (res.status === 401 && data.authRequired) {
    if (!state.authPromptOpen && !$("auth-modal").open) {
      state.authPromptOpen = true;
      $("auth-error").classList.add("hidden");
      $("auth-token-input").value = "";
      $("auth-modal").showModal();
    }
    throw new Error("Authentication required");
  }
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data;
}

function setStatusBadge(el, level, text) {
  el.replaceChildren();
  const icon = document.createElement("span");
  icon.setAttribute("aria-hidden", "true");
  const colorMap = {
    good: "var(--status-good)",
    warning: "var(--status-warning)",
    serious: "var(--status-serious)",
    critical: "var(--status-critical)",
  };
  const glyphMap = {
    good: "●",
    warning: "▲",
    serious: "▲",
    critical: "■",
  };
  icon.style.color = colorMap[level] || "var(--text-secondary)";
  icon.textContent = glyphMap[level] || "●";
  const lbl = document.createElement("span");
  lbl.textContent = text;
  el.append(icon, lbl);
}

function activeHost() {
  if (!state.hosts.length) return null;
  return state.hosts.find((h) => h.id === state.activeHostId) || state.hosts[0] || null;
}

function applyCloudModeUI() {
  const isCloud = Boolean(state.cloudMode);
  $("btn-import-ssh")?.classList.toggle("hidden", isCloud);
  const authSel = $("f-auth");
  if (authSel) {
    authSel.querySelectorAll('option[data-local-only="true"]').forEach((opt) => {
      opt.hidden = isCloud;
      opt.disabled = isCloud;
    });
  }
}

function syncEmptyFleetState() {
  const isEmpty = state.hosts.length === 0;
  $("empty-host-state")?.classList.toggle("hidden", !isEmpty);
  $("filter-bar")?.classList.toggle("hidden", isEmpty || state.view !== "monitor");
  $("telemetry-pane")?.classList.toggle("hidden", isEmpty);
  $("exec-pane")?.classList.toggle("hidden", isEmpty);
  $("agentic-pane")?.classList.toggle("hidden", isEmpty);
  $("resizer-exec-height")?.classList.toggle("hidden", isEmpty);
  $("btn-edit-host")?.classList.toggle("hidden", isEmpty);
  if (isEmpty) {
    $("error-banner")?.classList.add("hidden");
  }
}

function renderHostList() {
  const q = (state.hostFilter || "").trim().toLowerCase();
  const filtered = q
    ? state.hosts.filter((h) =>
        `${h.name} ${h.host} ${h.user}`.toLowerCase().includes(q)
      )
    : state.hosts;

  const onlineCount = state.hosts.filter((h) => state.hostStatus[h.id] === "online").length;
  const summaryEl = $("host-count-summary");
  if (summaryEl) {
    summaryEl.textContent = onlineCount > 0
      ? `Servers (${onlineCount}/${state.hosts.length})`
      : `Servers (${state.hosts.length})`;
  }

  const sig = `${q}||` + filtered
    .map((h) => `${h.id}|${h.name}|${h.host}|${h.port}|${h.user}|${state.hostStatus[h.id] || "unknown"}|${h.id === state.activeHostId}`)
    .join(";");
  if (sig === state.hostListSig) return;
  state.hostListSig = sig;

  const list = $("host-list");
  list.replaceChildren();
  if (filtered.length === 0) {
    const empty = document.createElement("div");
    empty.className = "agent-rail-empty";
    empty.textContent = q ? `No servers matching "${state.hostFilter}".` : "No servers configured.";
    list.appendChild(empty);
    return;
  }
  for (const h of filtered) {
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = `host-item${h.id === state.activeHostId ? " active" : ""}`;
    btn.setAttribute("role", "option");
    btn.setAttribute("aria-selected", h.id === state.activeHostId ? "true" : "false");

    const top = document.createElement("div");
    top.className = "host-item-top";

    const name = document.createElement("span");
    name.className = "host-item-name";
    name.textContent = h.name;

    top.append(name);

    const addr = document.createElement("div");
    addr.className = "host-item-addr";
    addr.textContent = h.authType === "local" ? `local · ${h.user}` : `${h.user}@${h.host}:${h.port}`;

    btn.append(top, addr);
    btn.addEventListener("click", () => selectHost(h.id));
    list.appendChild(btn);
  }
}

function updateHeaderIdentity(metrics = null) {
  const h = activeHost();
  if (!h) {
    $("active-host-name").textContent = "No Server Connected";
    $("active-host-meta").textContent = "Add a VPS host to start live telemetry & SSH";
    return;
  }
  $("active-host-name").textContent = h.name;

  const addr = h.authType === "local" ? `local://${h.user}` : `${h.user}@${h.host}:${h.port}`;
  if (metrics?.system) {
    const s = metrics.system;
    $("active-host-meta").textContent = `${addr} · ${s.os} · ${s.cores} cores · up ${fmtUptime(s.uptimeSec)}`;
  } else {
    $("active-host-meta").textContent = addr;
  }
}

function filterSeries(series) {
  if (!series || series.length === 0) return [];
  if (!state.windowSec) return series;
  const cutoff = Date.now() / 1000 - state.windowSec;
  const filtered = series.filter((pt) => pt.ts >= cutoff);
  return filtered.length > 0 ? filtered : series.slice(-2);
}

function renderTelemetry(data) {
  state.lastMetrics = data;

  if (data.status !== "online") {
    state.hostStatus[state.activeHostId] = "offline";
    renderHostList();
    updateHeaderIdentity(data);
    $("error-banner").classList.remove("hidden");
    $("error-banner-text").textContent = data.error || "Unable to collect metrics from host.";
    renderCharts(filterSeries(data.series || []));
    return;
  }

  state.hostStatus[state.activeHostId] = "online";
  renderHostList();
  updateHeaderIdentity(data);
  $("error-banner").classList.add("hidden");

  // KPI: CPU
  const cpuPct = data.cpu.totalPct;
  tweenKpiNumber("cpu", $("kpi-cpu-val"), cpuPct, (v) => `${v.toFixed(1)}%`);
  const cpuBar = $("kpi-cpu-bar");
  if (cpuBar) {
    cpuBar.style.width = `${Math.min(100, Math.max(0, cpuPct))}%`;
    cpuBar.className = `kpi-meter-fill${cpuPct >= 90 ? " sev-crit" : cpuPct >= 75 ? " sev-warn" : ""}`;
  }
  $("kpi-cpu-sub").textContent = `user ${data.cpu.userPct}% · sys ${data.cpu.sysPct}% · iowait ${data.cpu.iowaitPct}%`;
  setStatusBadge(
    $("kpi-cpu-status"),
    cpuPct >= 90 ? "critical" : cpuPct >= 75 ? "warning" : "good",
    cpuPct >= 90 ? "High" : cpuPct >= 75 ? "Elevated" : "Normal"
  );

  // KPI: Memory
  const memPct = data.memory.usedPct;
  tweenKpiNumber("mem", $("kpi-mem-val"), memPct, (v) => `${v.toFixed(1)}%`);
  const memBar = $("kpi-mem-bar");
  if (memBar) {
    memBar.style.width = `${Math.min(100, Math.max(0, memPct))}%`;
    memBar.className = `kpi-meter-fill${memPct >= 92 ? " sev-crit" : memPct >= 80 ? " sev-warn" : ""}`;
  }
  const swapTxt = data.memory.swapTotalBytes > 0 ? ` · swap ${data.memory.swapPct}%` : "";
  $("kpi-mem-sub").textContent = `${fmtBytes(data.memory.usedBytes)} / ${fmtBytes(data.memory.totalBytes)}${swapTxt}`;
  setStatusBadge(
    $("kpi-mem-status"),
    memPct >= 92 ? "critical" : memPct >= 80 ? "warning" : "good",
    memPct >= 92 ? "Pressure" : memPct >= 80 ? "Elevated" : "Normal"
  );

  // KPI: Load
  const cores = Math.max(1, data.system.cores || 1);
  const loadRatio = data.system.load1 / cores;
  tweenKpiNumber("load", $("kpi-load-val"), data.system.load1, (v) => v.toFixed(2));
  $("kpi-load-sub").textContent = `5m ${data.system.load5.toFixed(2)} · 15m ${data.system.load15.toFixed(2)} (${cores} cores)`;
  setStatusBadge(
    $("kpi-load-status"),
    loadRatio >= 1.5 ? "critical" : loadRatio >= 0.9 ? "warning" : "good",
    loadRatio >= 1.5 ? "Overloaded" : loadRatio >= 0.9 ? "Busy" : "Healthy"
  );

  // KPI: Network
  const totalBps = data.network.rxBps + data.network.txBps;
  tweenKpiNumber("net", $("kpi-net-val"), totalBps, (v) => `${fmtBytes(v)}/s`);
  $("kpi-net-sub").textContent = `RX ${fmtBytes(data.network.rxBps)}/s · TX ${fmtBytes(data.network.txBps)}/s`;
  setStatusBadge($("kpi-net-status"), "good", `${data.network.interfaces.length} iface`);

  // Charts + Table (lazy render table only when visible)
  const sliced = filterSeries(data.series || []);
  renderCharts(sliced);
  if (state.tableVisible) {
    renderMetricsTable(sliced);
  }

  // Disks
  const diskList = $("disk-list");
  diskList.replaceChildren();
  $("disk-count").textContent = `${data.disks.length} mounts`;
  for (const d of data.disks) {
    const row = document.createElement("div");
    row.className = "disk-row";
    const top = document.createElement("div");
    top.className = "disk-row-top";
    const mnt = document.createElement("span");
    mnt.className = "disk-mount";
    mnt.textContent = d.mount;
    const stats = document.createElement("span");
    stats.className = "disk-stats";
    stats.textContent = `${fmtBytes(d.usedBytes)} / ${fmtBytes(d.totalBytes)} (${d.usedPct}%)`;
    top.append(mnt, stats);

    const track = document.createElement("div");
    track.className = "meter-track";
    const fill = document.createElement("div");
    fill.className = `meter-fill${d.usedPct >= 95 ? " sev-crit" : d.usedPct >= 85 ? " sev-serious" : d.usedPct >= 75 ? " sev-warn" : ""}`;
    fill.style.width = `${Math.min(100, Math.max(2, d.usedPct))}%`;
    track.appendChild(fill);
    row.append(top, track);
    diskList.appendChild(row);
  }

  // Processes
  const pBody = $("proc-table-body");
  pBody.replaceChildren();
  for (const p of data.processes || []) {
    const tr = document.createElement("tr");
    const cells = [
      { text: p.pid, cls: "num" },
      { text: p.command, cls: "" },
      { text: p.cpu, cls: "num" },
      { text: p.mem, cls: "num" },
      { text: p.state, cls: "" },
    ];
    for (const c of cells) {
      const td = document.createElement("td");
      if (c.cls) td.className = c.cls;
      td.textContent = c.text;
      tr.appendChild(td);
    }
    pBody.appendChild(tr);
  }

  // Listening sockets
  const portList = $("port-list");
  portList.replaceChildren();
  $("port-count").textContent = `${(data.ports || []).length} sockets`;
  for (const line of data.ports || []) {
    const div = document.createElement("div");
    div.className = "port-row";
    div.textContent = line;
    div.title = line;
    portList.appendChild(div);
  }
}

function renderCharts(sliced) {
  const cpuSeries = [
    { label: "Total", color: "var(--series-1)", accessor: (d) => d.cpuPct },
    { label: "User", color: "var(--series-3)", accessor: (d) => d.cpuUser },
    { label: "IOWait", color: "var(--series-2)", accessor: (d) => d.cpuIowait },
  ];
  renderLegend($("legend-cpu"), cpuSeries);
  renderLineChart($("chart-cpu"), {
    data: sliced,
    series: cpuSeries,
    yMaxFixed: 100,
    formatValue: (v) => `${Math.round(v)}`,
    unitSuffix: "%",
    ariaLabel: "CPU breakdown chart",
  });

  renderLineChart($("chart-mem"), {
    data: sliced,
    series: [{ label: "Memory used", color: "var(--series-1)", accessor: (d) => d.memPct }],
    yMaxFixed: 100,
    formatValue: (v) => `${Math.round(v)}`,
    unitSuffix: "%",
    ariaLabel: "Memory utilization chart",
  });

  const netSeries = [
    { label: "RX", color: "var(--series-1)", accessor: (d) => (d.netRxBps || 0) / 1024 },
    { label: "TX", color: "var(--series-2)", accessor: (d) => (d.netTxBps || 0) / 1024 },
  ];
  renderLegend($("legend-net"), netSeries);
  renderLineChart($("chart-net"), {
    data: sliced,
    series: netSeries,
    yMaxFixed: null,
    formatValue: (v) => (v >= 100 ? Math.round(v) : v.toFixed(1)),
    unitSuffix: " KB/s",
    ariaLabel: "Network traffic chart",
  });
}

function renderMetricsTable(sliced) {
  const tbody = $("metrics-table-body");
  tbody.replaceChildren();
  const rows = [...sliced].reverse().slice(0, 40);
  for (const pt of rows) {
    const tr = document.createElement("tr");
    const tStr = new Date(pt.ts * 1000).toTimeString().slice(0, 8);
    const cols = [
      { text: tStr, cls: "" },
      { text: `${pt.cpuPct.toFixed(1)}%`, cls: "num" },
      { text: `${pt.cpuIowait.toFixed(1)}%`, cls: "num" },
      { text: `${pt.memPct.toFixed(1)}%`, cls: "num" },
      { text: pt.load1.toFixed(2), cls: "num" },
      { text: ((pt.netRxBps || 0) / 1024).toFixed(1), cls: "num" },
      { text: ((pt.netTxBps || 0) / 1024).toFixed(1), cls: "num" },
    ];
    for (const c of cols) {
      const td = document.createElement("td");
      if (c.cls) td.className = c.cls;
      td.textContent = c.text;
      tr.appendChild(td);
    }
    tbody.appendChild(tr);
  }
}

async function pollMetricsOnce() {
  if (state.isPolling || !state.activeHostId || document.visibilityState === "hidden") return;
  if (state.view === "ssh" || state.view === "tasks") return;
  state.isPolling = true;
  $("telemetry-pane").classList.add("is-loading");
  const targetId = state.activeHostId;
  try {
    const data = await api(`/api/hosts/${encodeURIComponent(targetId)}/metrics`);
    if (targetId === state.activeHostId) {
      renderTelemetry(data);
    }
  } catch (err) {
    if (targetId === state.activeHostId) {
      $("error-banner").classList.remove("hidden");
      $("error-banner-text").textContent = err.message;
    }
  } finally {
    state.isPolling = false;
    $("telemetry-pane").classList.remove("is-loading");
  }
}

function restartPolling() {
  if (state.pollTimer) {
    clearInterval(state.pollTimer);
    state.pollTimer = null;
  }
  if (state.pollMs > 0) {
    state.pollTimer = setInterval(pollMetricsOnce, state.pollMs);
  }
}

// --- Interactive SSH Terminal (xterm.js + RFC 6455 WebSocket) ---

function initTerminal() {
  const Term = window.Terminal;
  const Fit = window.FitAddon?.FitAddon;
  if (!Term || !Fit) return;

  const term = new Term({
    cursorBlink: true,
    fontFamily: '"JetBrains Mono", ui-monospace, SFMono-Regular, Menlo, Consolas, monospace',
    fontSize: 13,
    lineHeight: 1.32,
    theme: {
      background: "#08090c",
      foreground: "#f3f4f6",
      cursor: "#14b8a6",
      cursorAccent: "#08090c",
      selectionBackground: "rgba(20, 184, 166, 0.28)",
    },
  });
  const fitAddon = new Fit();
  term.loadAddon(fitAddon);
  term.open($("xterm-container"));
  fitAddon.fit();

  term.onData((data) => {
    if (!state.ws || state.ws.readyState !== WebSocket.OPEN) return;
    let out = data;
    if ((state.modCtrl || state.modAlt) && data.length === 1) {
      if (state.modCtrl) {
        const code = data.toUpperCase().charCodeAt(0);
        if (code >= 64 && code <= 95) {
          out = String.fromCharCode(code - 64);
        }
      }
      if (state.modAlt) {
        out = `\x1b${out}`;
      }
      setModifier("ctrl", false);
      setModifier("alt", false);
    }
    state.ws.send(out);
  });

  term.onResize(({ cols, rows }) => {
    if (state.ws && state.ws.readyState === WebSocket.OPEN) {
      state.ws.send(JSON.stringify({ type: "resize", cols, rows }));
    }
  });

  const ro = new ResizeObserver(() => {
    try {
      fitAddon.fit();
    } catch {
      // Ignore hidden container
    }
  });
  ro.observe($("xterm-container"));

  state.term = term;
  state.fitAddon = fitAddon;
}

function updateSshBadge(connected, text) {
  const badge = $("ssh-conn-badge");
  badge.textContent = text;
  badge.classList.toggle("connected", connected);
}

function disconnectSsh() {
  if (state.ws) {
    try {
      state.ws.close();
    } catch {
      // ignore
    }
    state.ws = null;
  }
  updateSshBadge(false, "Disconnected");
}

function connectSsh() {
  if (!state.term || !state.activeHostId) return;
  disconnectSsh();
  state.fitAddon?.fit();
  const cols = state.term.cols || 100;
  const rows = state.term.rows || 28;
  const proto = location.protocol === "https:" ? "wss" : "ws";
  const url = `${proto}://${location.host}/ws/ssh?hostId=${encodeURIComponent(state.activeHostId)}&cols=${cols}&rows=${rows}`;

  updateSshBadge(false, "Connecting…");
  const ws = new WebSocket(url);
  ws.binaryType = "arraybuffer";
  state.ws = ws;

  ws.addEventListener("open", () => {
    updateSshBadge(true, "Connected");
    state.fitAddon?.fit();
    state.term.focus();
  });

  ws.addEventListener("message", (ev) => {
    if (ev.data instanceof ArrayBuffer) {
      state.term.write(new Uint8Array(ev.data));
    } else {
      state.term.write(String(ev.data));
    }
  });

  ws.addEventListener("close", () => {
    if (state.ws === ws) {
      state.ws = null;
      updateSshBadge(false, "Disconnected");
      state.term.writeln("\r\n\x1b[90m[SSH session closed]\x1b[0m");
    }
  });

  ws.addEventListener("error", () => {
    updateSshBadge(false, "Connection error");
  });
}

// --- Task Runner & History ---

async function loadTasksAndHistory() {
  const histUrl = state.activeHostId
    ? `/api/history?hostId=${encodeURIComponent(state.activeHostId)}`
    : "/api/history";
  const [tRes, hRes] = await Promise.all([
    api("/api/tasks"),
    api(histUrl),
  ]);
  state.tasks = tRes.tasks || [];
  state.history = state.activeHostId ? (hRes.history || []) : [];
  renderTasks();
  renderHistory();
}

function makeSvgIcon(paths) {
  const ns = "http://www.w3.org/2000/svg";
  const svg = document.createElementNS(ns, "svg");
  svg.setAttribute("viewBox", "0 0 24 24");
  svg.setAttribute("aria-hidden", "true");
  for (const d of paths) {
    const p = document.createElementNS(ns, "path");
    p.setAttribute("d", d);
    svg.appendChild(p);
  }
  return svg;
}

function openPresetModal(preset = null, prefillCmd = "") {
  state.editingPresetId = preset ? preset.id : null;
  $("preset-modal-title").textContent = preset ? "Edit Preset" : "New Preset";
  $("preset-name").value = preset ? preset.name : (prefillCmd ? prefillCmd.slice(0, 32) : "");
  $("preset-cmd").value = preset ? preset.cmd : prefillCmd;
  $("preset-error").classList.add("hidden");
  $("btn-delete-preset").classList.toggle("hidden", !preset);
  $("preset-modal").showModal();
  $("preset-name").focus();
}

async function deletePresetById(taskId) {
  try {
    await api(`/api/tasks/${encodeURIComponent(taskId)}`, { method: "DELETE" });
    await loadTasksAndHistory();
  } catch (err) {
    $("error-banner").classList.remove("hidden");
    $("error-banner-text").textContent = err.message;
  }
}

function renderTasks() {
  const list = $("preset-list");
  list.replaceChildren();
  if (!state.tasks.length) {
    const empty = document.createElement("div");
    empty.className = "agent-rail-empty";
    empty.textContent = "No presets yet. Click + New to add one.";
    list.appendChild(empty);
    return;
  }
  for (const t of state.tasks) {
    const row = document.createElement("div");
    row.className = "preset-item";

    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "preset-btn";
    const title = document.createElement("span");
    title.className = "preset-title";
    title.textContent = t.name;
    const cmd = document.createElement("span");
    cmd.className = "preset-cmd";
    cmd.textContent = t.cmd;
    btn.append(title, cmd);
    btn.addEventListener("click", () => {
      $("quick-cmd-input").value = t.cmd;
      executeTask(t.cmd);
    });

    const actions = document.createElement("div");
    actions.className = "preset-actions";

    const editBtn = document.createElement("button");
    editBtn.type = "button";
    editBtn.className = "preset-action-btn";
    editBtn.title = "Edit preset";
    editBtn.setAttribute("aria-label", `Edit ${t.name}`);
    editBtn.appendChild(makeSvgIcon([
      "M17 3a2.85 2.83 0 1 1 4 4L7.5 20.5 2 22l1.5-5.5Z",
      "m15 5 4 4",
    ]));
    editBtn.addEventListener("click", (ev) => {
      ev.stopPropagation();
      openPresetModal(t);
    });

    const delBtn = document.createElement("button");
    delBtn.type = "button";
    delBtn.className = "preset-action-btn is-del";
    delBtn.title = "Delete preset";
    delBtn.setAttribute("aria-label", `Delete ${t.name}`);
    delBtn.appendChild(makeSvgIcon([
      "M3 6h18",
      "M19 6v14c0 1-1 2-2 2H7c-1 0-2-1-2-2V6",
      "M8 6V4c0-1 1-2 2-2h4c1 0 2 1 2 2v2",
    ]));
    delBtn.addEventListener("click", (ev) => {
      ev.stopPropagation();
      deletePresetById(t.id);
    });

    actions.append(editBtn, delBtn);
    row.append(btn, actions);
    list.appendChild(row);
  }
}

function renderHistory() {
  const wrap = $("exec-history");
  wrap.replaceChildren();
  for (const item of state.history.slice(0, 12)) {
    const row = document.createElement("div");
    row.className = "hist-item";
    const cmd = document.createElement("span");
    cmd.className = "hist-cmd";
    cmd.textContent = item.cmd;
    const badge = document.createElement("span");
    badge.className = `exit-badge ${item.exitCode === 0 ? "ok" : "err"}`;
    badge.textContent = `${Math.round(item.durationMs)} ms`;
    row.append(cmd, badge);
    row.addEventListener("click", () => {
      $("quick-cmd-input").value = item.cmd;
      displayExecRecord(item);
    });
    wrap.appendChild(row);
  }
}

function displayExecRecord(rec) {
  const badge = $("exec-exit-badge");
  badge.classList.remove("hidden", "ok", "err");
  badge.classList.add(rec.exitCode === 0 ? "ok" : "err");
  badge.textContent = `${Math.round(rec.durationMs)} ms`;
  $("exec-meta").textContent = `$ ${rec.cmd}`;
  const combined = [rec.stdout, rec.stderr ? `\n[stderr]\n${rec.stderr}` : ""].join("").trim();
  $("exec-output").textContent = combined || "(no output)";
}

async function executeTask(cmd) {
  const trimmed = cmd.trim();
  if (!trimmed || !state.activeHostId) return;
  const runBtn = $("btn-run-cmd");
  runBtn.disabled = true;
  $("exec-meta").textContent = `Running: ${trimmed}`;
  $("exec-output").textContent = "Executing on target host…";
  $("exec-exit-badge").classList.add("hidden");
  try {
    const rec = await api(`/api/hosts/${encodeURIComponent(state.activeHostId)}/exec`, {
      method: "POST",
      body: JSON.stringify({ cmd: trimmed }),
    });
    displayExecRecord(rec);
    state.history.unshift(rec);
    renderHistory();
  } catch (err) {
    $("exec-output").textContent = `Error: ${err.message}`;
  } finally {
    runBtn.disabled = false;
  }
}

// --- Host Management ---

async function loadHosts() {
  const res = await api("/api/hosts");
  state.hosts = res.hosts || [];
  if (!state.hosts.some((h) => h.id === state.activeHostId)) {
    state.activeHostId = state.hosts[0]?.id || "";
  }
  renderHostList();
  updateHeaderIdentity();
  syncEmptyFleetState();
}

function selectHost(hostId) {
  toggleDrawer(false);
  const nextId = hostId || "";
  if (state.activeHostId === nextId && nextId !== "") return;
  state.activeHostId = nextId;
  state.lastMetrics = null;
  state.agentDetect = null;
  state.agentModeOverride = null;
  state.agentSession = null;
  stopAgentPolling();
  state.agentTaskId = null;
  state.agentThreadId = null;
  state.agentThreadData = null;
  $("agent-approval-box")?.classList.add("hidden");
  disconnectSsh();
  state.term?.reset();
  renderHostList();
  updateHeaderIdentity();
  syncEmptyFleetState();
  if (!state.activeHostId) return;
  pollMetricsOnce();
  loadTasksAndHistory();
  if (state.view === "agentic") {
    detectVpsAgents();
    newAgentTask();
    loadAgentThreads();
  }
}

function syncAuthFields() {
  const auth = $("f-auth").value;
  $("f-key-wrap").classList.toggle("hidden", auth !== "key");
  $("f-pw-wrap").classList.toggle("hidden", auth !== "password");
  $("f-key-pem-wrap")?.classList.toggle("hidden", auth !== "key_inline");
  $("f-remember-wrap")?.classList.toggle("hidden", auth !== "password" && auth !== "key_inline");
}

function openHostModal(host = null) {
  applyCloudModeUI();
  state.editingHostId = host ? host.id : null;
  $("host-modal-title").textContent = host ? `Configure: ${host.name}` : "Add VPS Host";
  $("f-name").value = host?.name || "";
  const defaultAuth = state.cloudMode ? "key_inline" : "key";
  let authVal = host?.authType === "local" ? (state.cloudMode ? "key_inline" : "agent") : (host?.authType || defaultAuth);
  if (state.cloudMode && (authVal === "key" || authVal === "agent")) {
    authVal = "key_inline";
  }
  $("f-auth").value = authVal;
  $("f-host").value = host?.host || "";
  $("f-port").value = host?.port || 22;
  $("f-user").value = host?.user || "root";
  $("f-key").value = host?.keyPath || "~/.ssh/id_ed25519";
  $("f-pw").value = "";
  if ($("f-key-pem")) {
    $("f-key-pem").value = "";
    $("f-key-pem").placeholder = host?.hasPrivateKey
      ? "Private key saved in vault (leave blank to keep existing)"
      : "-----BEGIN OPENSSH PRIVATE KEY-----\nPaste your private key\n-----END OPENSSH PRIVATE KEY-----";
  }
  if ($("f-remember")) {
    $("f-remember").checked = host ? host.rememberCredentials !== false : true;
  }
  $("host-test-result").classList.add("hidden");
  $("btn-delete-host").classList.toggle("hidden", !host || host.id === "local");
  syncAuthFields();
  $("host-modal").showModal();
}

async function openImportModal() {
  const list = $("import-list");
  list.replaceChildren();
  const res = await api("/api/ssh-config");
  const entries = res.entries || [];
  if (entries.length === 0) {
    const empty = document.createElement("div");
    empty.style.color = "var(--text-secondary)";
    empty.textContent = "No host entries found in ~/.ssh/config.";
    list.appendChild(empty);
  } else {
    for (const e of entries) {
      const row = document.createElement("div");
      row.className = "import-row";
      const info = document.createElement("div");
      const title = document.createElement("div");
      title.style.fontWeight = "600";
      title.textContent = e.alias;
      const sub = document.createElement("div");
      sub.className = "host-item-addr";
      sub.textContent = `${e.user}@${e.host}:${e.port}${e.keyPath ? ` (${e.keyPath})` : ""}`;
      info.append(title, sub);

      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "btn btn-primary btn-xs";
      btn.textContent = "Import";
      btn.addEventListener("click", async () => {
        const created = await api("/api/hosts", {
          method: "POST",
          body: JSON.stringify({
            name: e.alias,
            host: e.host,
            port: e.port,
            user: e.user,
            authType: e.keyPath ? "key" : "agent",
            keyPath: e.keyPath || "",
          }),
        });
        await loadHosts();
        $("import-modal").close();
        selectHost(created.host.id);
      });

      row.append(info, btn);
      list.appendChild(row);
    }
  }
  $("import-modal").showModal();
}

function toggleDrawer(forceOpen) {
  const sb = $("sidebar");
  const bd = $("sidebar-backdrop");
  const btn = $("btn-mobile-menu");
  const next = typeof forceOpen === "boolean" ? forceOpen : !sb.classList.contains("open");
  sb.classList.toggle("open", next);
  bd.classList.toggle("hidden", !next);
  btn?.setAttribute("aria-expanded", String(next));
}

function setModifier(mod, val) {
  if (mod === "ctrl") {
    state.modCtrl = val;
    $("key-ctrl")?.setAttribute("aria-pressed", String(val));
  } else if (mod === "alt") {
    state.modAlt = val;
    $("key-alt")?.setAttribute("aria-pressed", String(val));
  }
}

function sendTerminalKey(seq) {
  if (!state.ws || state.ws.readyState !== WebSocket.OPEN) return;
  state.ws.send(seq);
  state.term?.focus();
}

// --- Agentic AI Automation ---

const PROVIDER_DEFAULT_MODELS = {
  anthropic: "claude-opus-5-5",
  openai: "gpt-4o",
  gemini: "gemini-2.5-pro",
  openai_compatible: "gpt-4o",
};

async function loadAgentConfig() {
  try {
    state.agentConfig = await api("/api/agent/config");
    syncAgentKeyForm();
  } catch {
    // ignored if auth pending
  }
}

function syncAgentKeyForm() {
  const cfg = state.agentConfig || {};
  const prov = cfg.provider || "anthropic";
  $("ag-provider").value = prov;
  $("ag-model").value = cfg.model || PROVIDER_DEFAULT_MODELS[prov] || "claude-opus-5-5";
  $("ag-baseurl").value = cfg.baseUrl || "";
  $("ag-baseurl-wrap").classList.toggle("hidden", prov !== "openai_compatible");
  $("ag-key-status").textContent = cfg.hasApiKey
    ? `Saved: ${cfg.maskedKey} (${prov})`
    : "No API key saved yet";
  $("btn-agent-clear-key")?.classList.toggle("hidden", !cfg.hasApiKey);
}

function selectedVpsAgent() {
  const det = state.agentDetect;
  if (!det || !det.available || !det.detected?.length) return null;
  const selId = $("agent-vps-select").value;
  const base = det.detected.find((d) => d.id === selId) || det.recommended || det.detected[0];
  if (!base) return null;
  const copy = { ...base };
  if (copy.models && copy.models.length > 0 && $("agent-vps-model").value) {
    copy.model = $("agent-vps-model").value;
  }
  return copy;
}

async function detectVpsAgents() {
  if (!state.activeHostId) return;
  const pill = $("agent-conn-pill");
  pill.classList.remove("status-online", "status-offline");
  pill.classList.add("status-neutral");
  pill.querySelector(".status-label").textContent = "Scanning VPS…";

  try {
    const det = await api(`/api/hosts/${encodeURIComponent(state.activeHostId)}/agent/detect`);
    state.agentDetect = det;

    const sel = $("agent-vps-select");
    sel.replaceChildren();
    for (const d of det.detected || []) {
      const opt = document.createElement("option");
      opt.value = d.id;
      opt.textContent = d.label;
      sel.appendChild(opt);
    }
    syncVpsModelSelect();
  } catch (err) {
    state.agentDetect = { ok: false, available: false, error: err.message, detected: [] };
  }
  renderAgentConnectionState();
}

function syncVpsModelSelect() {
  const det = state.agentDetect;
  const selId = $("agent-vps-select").value;
  const item = det?.detected?.find((d) => d.id === selId);
  const wrap = $("agent-vps-model-wrap");
  const modSel = $("agent-vps-model");
  modSel.replaceChildren();
  if (item && item.models && item.models.length > 0) {
    wrap.classList.remove("hidden");
    for (const m of item.models) {
      const opt = document.createElement("option");
      opt.value = m;
      opt.textContent = m;
      modSel.appendChild(opt);
    }
  } else {
    wrap.classList.add("hidden");
  }
}

function buildHostContextSummary() {
  const h = activeHost();
  const m = state.lastMetrics;
  if (!m || m.status !== "online") {
    return `${h?.name || "VPS"} (${h?.user}@${h?.host}:${h?.port})`;
  }
  const dStr = (m.disks || []).map((d) => `${d.mount}:${d.usedPct}%`).join(", ");
  return `${m.system.hostname} | ${m.system.os} | ${m.system.cores} cores | CPU ${m.cpu.totalPct}% | Mem ${m.memory.usedPct}% | Load ${m.system.load1} | Disks: ${dStr}`;
}

// --- Agent workspace: thread manager, live run timeline, inspector ---

const AGENT_STATUS_TEXT = {
  running: "Running",
  awaiting_approval: "Needs approval",
  completed: "Completed",
  failed: "Failed",
  cancelled: "Cancelled",
  error: "Failed",
};

function agentWhen(ts) {
  if (!ts) return "";
  const diff = Math.max(0, Date.now() / 1000 - ts);
  if (diff < 60) return "just now";
  if (diff < 3600) return `${Math.floor(diff / 60)}m ago`;
  if (diff < 86400) return `${Math.floor(diff / 3600)}h ago`;
  return new Date(ts * 1000).toLocaleDateString();
}

function agentDuration(from, to) {
  if (!from || !to) return "";
  const sec = Math.max(0, Math.round(to - from));
  return sec < 60 ? `${sec}s` : `${Math.floor(sec / 60)}m ${sec % 60}s`;
}

function agentModelChipText() {
  const det = state.agentDetect;
  const hasVps = Boolean(det?.available && det.detected?.length);
  const useVps = hasVps && state.agentModeOverride !== "apikey";
  if (useVps) {
    const ag = selectedVpsAgent();
    if (ag) return `${ag.label}${ag.model ? ` · ${ag.model}` : ""}`;
    return "VPS agent";
  }
  const cfg = state.agentConfig || {};
  if (cfg.hasApiKey) return `API key · ${cfg.provider} · ${cfg.model}`;
  return "API key required";
}

function renderAgentConnectionState() {
  const det = state.agentDetect;
  const cfg = state.agentConfig || {};
  const pill = $("agent-conn-pill");
  const icon = pill.querySelector(".status-icon");
  const label = pill.querySelector(".status-label");
  pill.classList.remove("status-online", "status-offline", "status-neutral");

  const hasVps = Boolean(det && det.available && det.detected?.length);
  const usingApiKey = state.agentModeOverride === "apikey" || !hasVps;

  $("agent-vps-bar").classList.toggle("hidden", !hasVps);

  if (hasVps && !usingApiKey) {
    const activeAg = selectedVpsAgent();
    pill.classList.add("status-online");
    pill.title = activeAg?.label || "VPS Agent";
    icon.textContent = "●";
    label.textContent = "Connected";
    $("agent-conn-desc").textContent = `Detected ${det.detected.length} AI agent(s) on this VPS. Requests run directly through ${activeAg?.label || "the VPS agent"}.`;
    $("agent-apikey-panel").classList.add("hidden");
  } else {
    $("agent-apikey-panel").classList.remove("hidden");
    const notice = $("agent-fallback-notice");
    if (!hasVps) {
      notice.textContent = det?.error
        ? `Could not scan VPS (${det.error}). Configure an API key or retry scan.`
        : "No AI or agent CLI detected on this VPS. Enter an API key below to automate this server.";
    } else {
      notice.textContent = "Manual API Key override active (VPS local agent bypassed).";
    }
    if (cfg.hasApiKey) {
      pill.classList.add("status-online");
      pill.title = `API Key (${cfg.provider} · ${cfg.model})`;
      icon.textContent = "●";
      label.textContent = "Connected";
      $("agent-conn-desc").textContent = "Using configured external LLM API key with live SSH tool execution.";
    } else {
      pill.classList.add("status-offline");
      pill.title = "API Key Required";
      icon.textContent = "■";
      label.textContent = "Disconnected";
      $("agent-conn-desc").textContent = "No AI found on the VPS — add an API key below to enable Agentic automation.";
    }
  }
  const chip = $("agent-model-chip");
  if (chip) chip.textContent = agentModelChipText();
}

async function loadAgentThreads() {
  if (!state.activeHostId) return;
  try {
    const res = await api(`/api/hosts/${encodeURIComponent(state.activeHostId)}/agent/threads`);
    state.agentThreads = res.threads || [];
  } catch {
    state.agentThreads = [];
  }
  renderAgentThreadList();
}

function renderAgentThreadList() {
  const box = $("agent-thread-list");
  if (!box) return;
  const countEl = $("agent-thread-count");
  if (countEl) countEl.textContent = String(state.agentThreads.length);
  box.replaceChildren();
  if (!state.agentThreads.length) {
    const empty = document.createElement("div");
    empty.className = "agent-rail-empty";
    empty.textContent = "No runs on this host yet.";
    box.appendChild(empty);
    return;
  }
  for (const t of state.agentThreads) {
    const item = document.createElement("div");
    item.className = `agent-thread-item${t.id === state.agentThreadId ? " active" : ""}`;
    item.setAttribute("role", "listitem");
    item.tabIndex = 0;

    const body = document.createElement("div");
    body.className = "agent-thread-body";
    const title = document.createElement("div");
    title.className = "agent-thread-title";
    title.textContent = t.title || "Agent task";
    const meta = document.createElement("div");
    meta.className = "agent-thread-meta";
    meta.textContent = `${AGENT_STATUS_TEXT[t.status] || "Ready"} · ${t.stepCount || 0} steps · ${agentWhen(t.updatedAt)}`;
    body.append(title, meta);

    const del = document.createElement("button");
    del.type = "button";
    del.className = "agent-thread-del";
    del.title = "Delete run";
    del.setAttribute("aria-label", "Delete run");
    del.textContent = "×";
    del.addEventListener("click", (ev) => {
      ev.stopPropagation();
      deleteAgentThread(t.id);
    });

    item.append(body, del);
    item.addEventListener("click", () => openAgentThread(t.id));
    item.addEventListener("keydown", (ev) => {
      if (ev.key === "Enter" || ev.key === " ") {
        ev.preventDefault();
        openAgentThread(t.id);
      }
    });
    box.appendChild(item);
  }
}

async function deleteAgentThread(threadId) {
  try {
    await api(`/api/hosts/${encodeURIComponent(state.activeHostId)}/agent/threads/${encodeURIComponent(threadId)}`, { method: "DELETE" });
    if (state.agentThreadId === threadId) newAgentTask();
    await loadAgentThreads();
  } catch (err) {
    showAgentError(err.message);
  }
}

async function openAgentThread(threadId) {
  stopAgentPolling();
  try {
    const res = await api(`/api/hosts/${encodeURIComponent(state.activeHostId)}/agent/threads/${encodeURIComponent(threadId)}`);
    const thread = res.thread;
    state.agentTaskId = thread.status === "awaiting_approval" ? (thread.taskId || null) : null;
    renderAgentThread(thread);
  } catch (err) {
    showAgentError(err.message);
  }
}

function appendInlineFormatted(parent, line) {
  const regex = /(`[^`]+`|\*\*[^*]+\*\*)/g;
  let lastIdx = 0;
  let match;
  while ((match = regex.exec(line)) !== null) {
    if (match.index > lastIdx) {
      parent.appendChild(document.createTextNode(line.slice(lastIdx, match.index)));
    }
    const token = match[0];
    if (token.startsWith("`")) {
      const code = document.createElement("code");
      code.textContent = token.slice(1, -1);
      parent.appendChild(code);
    } else if (token.startsWith("**")) {
      const strong = document.createElement("strong");
      strong.textContent = token.slice(2, -2);
      parent.appendChild(strong);
    }
    lastIdx = match.index + token.length;
  }
  if (lastIdx < line.length) {
    parent.appendChild(document.createTextNode(line.slice(lastIdx)));
  }
}

function renderSafeMarkdown(container, rawText) {
  container.replaceChildren();
  const lines = String(rawText || "").replace(/\r\n/g, "\n").split("\n");
  let inCode = false;
  let codeLines = [];
  let listEl = null;
  let listTag = null;

  const flushList = () => {
    if (listEl) {
      container.appendChild(listEl);
      listEl = null;
      listTag = null;
    }
  };

  for (const line of lines) {
    if (line.trim().startsWith("```")) {
      flushList();
      if (!inCode) {
        inCode = true;
        codeLines = [];
      } else {
        const pre = document.createElement("pre");
        const code = document.createElement("code");
        code.textContent = codeLines.join("\n");
        pre.appendChild(code);
        container.appendChild(pre);
        inCode = false;
        codeLines = [];
      }
      continue;
    }
    if (inCode) {
      codeLines.push(line);
      continue;
    }

    const trimmed = line.trim();
    if (!trimmed) {
      flushList();
      continue;
    }

    const headingMatch = trimmed.match(/^#{1,4}\s+(.+)$/);
    if (headingMatch) {
      flushList();
      const h = document.createElement("h4");
      appendInlineFormatted(h, headingMatch[1]);
      container.appendChild(h);
      continue;
    }

    const ulMatch = trimmed.match(/^[-*•]\s+(.+)$/);
    if (ulMatch) {
      if (listTag !== "ul") {
        flushList();
        listEl = document.createElement("ul");
        listTag = "ul";
      }
      const li = document.createElement("li");
      appendInlineFormatted(li, ulMatch[1]);
      listEl.appendChild(li);
      continue;
    }

    const olMatch = trimmed.match(/^\d+\.\s+(.+)$/);
    if (olMatch) {
      if (listTag !== "ol") {
        flushList();
        listEl = document.createElement("ol");
        listTag = "ol";
      }
      const li = document.createElement("li");
      appendInlineFormatted(li, olMatch[1]);
      listEl.appendChild(li);
      continue;
    }

    flushList();
    const p = document.createElement("p");
    appendInlineFormatted(p, line);
    container.appendChild(p);
  }

  flushList();
  if (inCode && codeLines.length) {
    const pre = document.createElement("pre");
    const code = document.createElement("code");
    code.textContent = codeLines.join("\n");
    pre.appendChild(code);
    container.appendChild(pre);
  }
}

function renderAgentStep(step, idx) {
  const card = document.createElement("article");
  card.className = "agent-step";
  card.id = `agent-step-${idx}`;
  card.dataset.ok = step.exitCode === 0 ? "1" : "0";

  const head = document.createElement("div");
  head.className = "agent-step-head";
  const num = document.createElement("span");
  num.className = "agent-step-n";
  num.textContent = String(step.step ?? idx + 1).padStart(2, "0");
  const title = document.createElement("span");
  title.className = "agent-step-title";
  title.textContent = step.reason || "Run command";
  const badge = document.createElement("span");
  badge.className = `exit-badge ${step.exitCode === 0 ? "ok" : "err"}`;
  badge.textContent = `${Math.round(step.durationMs || 0)} ms`;
  head.append(num, title, badge);

  const cmd = document.createElement("div");
  cmd.className = "agent-step-cmd";
  const sign = document.createElement("span");
  sign.className = "agent-step-sign";
  sign.textContent = "$";
  const code = document.createElement("code");
  code.textContent = step.cmd || "";
  const copyBtn = document.createElement("button");
  copyBtn.type = "button";
  copyBtn.className = "step-copy-btn";
  copyBtn.textContent = "Copy";
  copyBtn.addEventListener("click", async () => {
    try {
      await navigator.clipboard.writeText(step.cmd || "");
      copyBtn.textContent = "Copied";
      setTimeout(() => { copyBtn.textContent = "Copy"; }, 1400);
    } catch {
      copyBtn.textContent = "Failed";
    }
  });
  cmd.append(sign, code, copyBtn);

  const output = [step.stdout || "", step.stderr ? `[stderr]\n${step.stderr}` : ""].filter(Boolean).join("\n").trim() || "(no output)";
  const details = document.createElement("details");
  details.className = "agent-step-out";
  if (step.exitCode !== 0) details.open = true;
  const summary = document.createElement("summary");
  const lines = output.split("\n").length;
  summary.textContent = `Output · ${lines} line${lines === 1 ? "" : "s"}`;
  const pre = document.createElement("pre");
  pre.textContent = output;
  details.append(summary, pre);

  card.append(head, cmd, details);
  return card;
}

function renderAgentThread(thread) {
  if (!thread) return;
  state.agentThreadData = thread;
  state.agentThreadId = thread.id || state.agentThreadId;

  $("agent-empty").classList.add("hidden");
  const timeline = $("agent-timeline");
  timeline.classList.remove("hidden");
  timeline.replaceChildren();

  const kicker = document.createElement("div");
  kicker.className = "agent-turn-kicker";
  kicker.textContent = `${agentWhen(thread.createdAt)} · ${thread.usedMode || agentModelChipText()}`;

  const bubble = document.createElement("div");
  bubble.className = "agent-user-msg";
  const role = document.createElement("div");
  role.className = "agent-msg-role";
  role.textContent = "You";
  const text = document.createElement("p");
  text.textContent = thread.prompt || thread.title || "";
  bubble.append(role, text);
  timeline.append(kicker, bubble);

  const steps = Array.isArray(thread.steps) ? thread.steps : [];
  if (steps.length) {
    const label = document.createElement("div");
    label.className = "agent-timeline-label";
    label.textContent = `Tool calls · ${steps.length}`;
    timeline.appendChild(label);
    steps.forEach((step, i) => timeline.appendChild(renderAgentStep(step, i)));
  }

  if (thread.status === "running") {
    const thinking = document.createElement("div");
    thinking.className = "agent-thinking";
    const dots = document.createElement("span");
    dots.className = "agent-thinking-dots";
    dots.textContent = "● ● ●";
    const label = document.createElement("span");
    label.textContent = "Agent is reasoning and running tools…";
    thinking.append(dots, label);
    timeline.appendChild(thinking);
  }

  if (thread.summary) {
    const report = document.createElement("div");
    report.className = "agent-report";
    const top = document.createElement("div");
    top.className = "agent-report-top";
    const head = document.createElement("div");
    head.className = "agent-report-head";
    head.textContent = "Walkthrough report";
    const copyReport = document.createElement("button");
    copyReport.type = "button";
    copyReport.className = "step-copy-btn";
    copyReport.textContent = "Copy report";
    copyReport.addEventListener("click", async () => {
      try {
        await navigator.clipboard.writeText(thread.summary || "");
        copyReport.textContent = "Copied";
        setTimeout(() => { copyReport.textContent = "Copy report"; }, 1400);
      } catch {
        copyReport.textContent = "Failed";
      }
    });
    top.append(head, copyReport);
    const body = document.createElement("div");
    body.className = "agent-report-body";
    renderSafeMarkdown(body, thread.summary);
    report.append(top, body);
    timeline.appendChild(report);
  }

  if (thread.status === "failed" && thread.error) {
    const err = document.createElement("div");
    err.className = "agent-report is-error";
    err.textContent = `Agent error: ${thread.error}`;
    timeline.appendChild(err);
  }

  const approval = $("agent-approval-box");
  if (thread.status === "awaiting_approval" && thread.pendingAction) {
    $("agent-approval-cmd").textContent = thread.pendingAction.cmd || "";
    $("agent-approval-reason").textContent = thread.pendingAction.reason || "";
    approval.classList.remove("hidden");
  } else {
    approval.classList.add("hidden");
  }

  $("agent-stage-kicker").textContent = `${activeHost()?.name || "VPS"} · ${agentWhen(thread.createdAt)}`;
  $("agent-stage-title").textContent = thread.title || "Agent task";
  $("btn-agent-stop").classList.toggle("hidden", thread.status !== "running");
  $("btn-agent-run").disabled = thread.status === "running";

  renderAgentInspector();
  renderAgentThreadList();

  if (canAnimate()) {
    window.gsap.fromTo(timeline.children, { y: 6, opacity: 0 }, { y: 0, opacity: 1, duration: 0.22, stagger: 0.025, ease: "power2.out", clearProps: "transform,opacity" });
  }
}

function agentInspectorEmpty(message) {
  const el = document.createElement("div");
  el.className = "agent-inspector-empty";
  el.textContent = message;
  return el;
}

function renderAgentInspector() {
  const body = $("agent-inspector-body");
  if (!body) return;
  body.replaceChildren();

  document.querySelectorAll(".agent-insp-tab").forEach((tab) => {
    const on = tab.dataset.insp === state.agentInspectorTab;
    tab.classList.toggle("active", on);
    tab.setAttribute("aria-selected", on ? "true" : "false");
  });

  const thread = state.agentThreadData;
  if (!thread) {
    body.appendChild(agentInspectorEmpty("Run a task to inspect its steps, artifacts and context."));
    return;
  }

  const steps = Array.isArray(thread.steps) ? thread.steps : [];

  if (state.agentInspectorTab === "steps") {
    if (!steps.length) {
      body.appendChild(agentInspectorEmpty("No tool calls yet."));
      return;
    }
    const list = document.createElement("div");
    list.className = "agent-insp-steps";
    for (const [i, step] of steps.entries()) {
      const row = document.createElement("button");
      row.type = "button";
      row.className = "agent-insp-step";
      row.dataset.ok = step.exitCode === 0 ? "1" : "0";
      const n = document.createElement("span");
      n.className = "agent-step-n";
      n.textContent = String(step.step ?? i + 1).padStart(2, "0");
      const info = document.createElement("div");
      info.className = "agent-insp-step-info";
      const reason = document.createElement("div");
      reason.className = "agent-insp-step-reason";
      reason.textContent = step.reason || "Run command";
      const cmd = document.createElement("code");
      cmd.textContent = step.cmd || "";
      info.append(reason, cmd);
      const badge = document.createElement("span");
      badge.className = `exit-badge ${step.exitCode === 0 ? "ok" : "err"}`;
      badge.textContent = `${Math.round(step.durationMs || 0)} ms`;
      row.append(n, info, badge);
      row.addEventListener("click", () => {
        const target = $(`agent-step-${i}`);
        if (!target) return;
        target.scrollIntoView({ behavior: "smooth", block: "center" });
        target.classList.add("is-highlighted");
        setTimeout(() => target.classList.remove("is-highlighted"), 1200);
      });
      list.appendChild(row);
    }
    body.appendChild(list);
    return;
  }

  if (state.agentInspectorTab === "artifacts") {
    const report = document.createElement("div");
    report.className = "agent-artifact";
    const rHead = document.createElement("div");
    rHead.className = "agent-artifact-head";
    rHead.textContent = "Agent report";
    const rBody = document.createElement("div");
    rBody.className = "agent-artifact-body";
    rBody.textContent = thread.summary || "No report yet. The agent writes one when the run finishes.";
    report.append(rHead, rBody);
    body.appendChild(report);

    const commands = document.createElement("div");
    commands.className = "agent-artifact";
    const cHead = document.createElement("div");
    cHead.className = "agent-artifact-head";
    cHead.textContent = `Command log · ${steps.length}`;
    const cBody = document.createElement("div");
    cBody.className = "agent-artifact-body";
    if (steps.length) {
      for (const step of steps) {
        const line = document.createElement("code");
        line.className = "agent-artifact-cmd";
        line.textContent = step.cmd || "";
        cBody.appendChild(line);
      }
      const copy = document.createElement("button");
      copy.type = "button";
      copy.className = "btn btn-ghost btn-xs";
      copy.textContent = "Copy commands";
      copy.addEventListener("click", async () => {
        const text = steps.map((s) => s.cmd || "").join("\n");
        try {
          await navigator.clipboard.writeText(text);
          copy.textContent = "Copied";
        } catch {
          copy.textContent = "Copy failed";
        }
      });
      cBody.appendChild(copy);
    } else {
      cBody.textContent = "No commands recorded yet.";
    }
    commands.append(cHead, cBody);
    body.appendChild(commands);
    return;
  }

  const host = activeHost();
  const rows = [
    ["Host", host ? `${host.name} (${host.user}@${host.host}:${host.port})` : (thread.hostId || "—")],
    ["Agent", thread.usedMode || agentModelChipText()],
    ["Status", AGENT_STATUS_TEXT[thread.status] || "Ready"],
    ["Started", thread.createdAt ? new Date(thread.createdAt * 1000).toLocaleString() : "—"],
    ["Updated", thread.updatedAt ? new Date(thread.updatedAt * 1000).toLocaleString() : "—"],
    ["Duration", agentDuration(thread.createdAt, thread.updatedAt) || "—"],
    ["Tool calls", String(steps.length)],
  ];
  const dl = document.createElement("dl");
  dl.className = "agent-context";
  for (const [k, v] of rows) {
    const dt = document.createElement("dt");
    dt.textContent = k;
    const dd = document.createElement("dd");
    dd.textContent = v;
    dl.append(dt, dd);
  }
  body.appendChild(dl);
}

function showAgentError(message) {
  $("agent-empty").classList.add("hidden");
  const timeline = $("agent-timeline");
  timeline.classList.remove("hidden");
  const err = document.createElement("div");
  err.className = "agent-report is-error";
  err.textContent = `Agent error: ${message}`;
  timeline.appendChild(err);
}

function newAgentTask() {
  stopAgentPolling();
  state.agentTaskId = null;
  state.agentThreadId = null;
  state.agentThreadData = null;
  $("agent-empty").classList.remove("hidden");
  $("agent-timeline").classList.add("hidden");
  $("agent-timeline").replaceChildren();
  $("agent-approval-box").classList.add("hidden");
  $("agent-stage-kicker").textContent = "New task";
  $("agent-stage-title").textContent = "Hand work to the agent on this VPS";
  $("btn-agent-stop").classList.add("hidden");
  $("btn-agent-run").disabled = false;
  renderAgentInspector();
  renderAgentThreadList();
  $("ag-prompt-input").focus();
}

async function startAgentTask(prompt) {
  if (!prompt || state.agentTaskId) return;
  const hasVps = Boolean(state.agentDetect?.available);
  const useVps = hasVps && state.agentModeOverride !== "apikey";
  const body = {
    prompt,
    hostContext: buildHostContextSummary(),
    mode: useVps ? "vps" : "apikey",
    vpsAgent: useVps ? selectedVpsAgent() : null,
    autoExecute: $("ag-auto-exec").checked,
  };

  $("btn-agent-run").disabled = true;
  try {
    const res = await api(`/api/hosts/${encodeURIComponent(state.activeHostId)}/agent/tasks`, {
      method: "POST",
      body: JSON.stringify(body),
    });
    state.agentTaskId = res.taskId;
    res.thread.prompt = prompt;
    renderAgentThread(res.thread);
    pollAgentTask();
    await loadAgentThreads();
  } catch (err) {
    showAgentError(err.message);
    $("btn-agent-run").disabled = false;
  }
}

function stopAgentPolling() {
  if (state.agentPollTimer) {
    clearTimeout(state.agentPollTimer);
    state.agentPollTimer = null;
  }
}

function pollAgentTask() {
  stopAgentPolling();
  const tick = async () => {
    const taskId = state.agentTaskId;
    if (!taskId) return;
    let task;
    try {
      const res = await api(`/api/agent/tasks/${encodeURIComponent(taskId)}`);
      task = res.task;
    } catch (err) {
      showAgentError(err.message);
      state.agentTaskId = null;
      return;
    }

    const prev = state.agentThreadData || {};
    state.agentThreadData = {
      ...prev,
      id: task.threadId || prev.id,
      taskId,
      status: task.status,
      steps: task.steps || [],
      summary: task.summary || "",
      usedMode: task.usedMode || prev.usedMode || "",
      pendingAction: task.pendingAction,
      error: task.error || "",
      updatedAt: task.updatedAt,
    };
    renderAgentThread(state.agentThreadData);

    if (task.status === "running") {
      state.agentPollTimer = setTimeout(tick, 700);
      return;
    }
    if (task.status !== "awaiting_approval") {
      state.agentTaskId = null;
    }
    loadAgentThreads();
  };
  tick();
}

async function decideAgentTask(decision) {
  const taskId = state.agentTaskId || state.agentThreadData?.taskId;
  if (!taskId) {
    showAgentError("This approval is no longer live. Start the task again.");
    return;
  }
  $("agent-approval-box").classList.add("hidden");
  try {
    await api(`/api/agent/tasks/${encodeURIComponent(taskId)}/decision`, {
      method: "POST",
      body: JSON.stringify({ decision }),
    });
    state.agentTaskId = taskId;
    if (state.agentThreadData) {
      state.agentThreadData.status = "running";
      state.agentThreadData.pendingAction = null;
    }
    renderAgentThread(state.agentThreadData);
    pollAgentTask();
  } catch (err) {
    showAgentError(err.message);
  }
}

async function cancelAgentTask() {
  const taskId = state.agentTaskId;
  if (!taskId) return;
  try {
    await api(`/api/agent/tasks/${encodeURIComponent(taskId)}/cancel`, { method: "POST", body: "{}" });
    pollAgentTask();
  } catch (err) {
    showAgentError(err.message);
  }
}

function applyTheme(theme) {
  const next = theme === "light" ? "light" : "dark";
  document.documentElement.setAttribute("data-theme", next);
  try {
    localStorage.setItem("vpsops_theme", next);
  } catch {
    // ignore storage errors
  }
  const label = next === "dark" ? "Light" : "Dark";
  if ($("btn-theme-toggle")) $("btn-theme-toggle").textContent = label;
  const gateTxt = $("btn-gate-theme")?.querySelector(".theme-toggle-text");
  if (gateTxt) gateTxt.textContent = label;
  const metaTheme = document.querySelector('meta[name="theme-color"]');
  if (metaTheme) metaTheme.setAttribute("content", next === "dark" ? "#0a0b0d" : "#f6f7f9");
  if (state.lastMetrics) renderCharts(filterSeries(state.lastMetrics.series || []));
}

function toggleTheme() {
  const curr = document.documentElement.getAttribute("data-theme") || "dark";
  applyTheme(curr === "dark" ? "light" : "dark");
}

function switchWorkspaceView(viewName) {
  if (!viewName) return;
  document.querySelectorAll(".segmented-tabs .tab-btn").forEach((b) => {
    const isActive = b.dataset.view === viewName;
    b.classList.toggle("active", isActive);
    b.setAttribute("aria-selected", String(isActive));
  });
  state.view = viewName;
  const body = $("workspace-body");
  body.className = `workspace-body view-${state.view}`;
  syncEmptyFleetState();
  if (!state.hosts.length) return;
  $("filter-bar").classList.toggle("hidden", state.view === "ssh" || state.view === "tasks" || state.view === "agentic");
  if (state.view === "agentic") {
    if (!state.agentDetect) detectVpsAgents();
    loadAgentThreads();
    renderAgentInspector();
  }
  if (canAnimate()) {
    const target = state.view === "agentic" ? "#agentic-pane" : state.view === "ssh" ? "#ssh-panel" : state.view === "tasks" ? "#tasks-panel" : "#telemetry-pane";
    window.gsap.fromTo(target, { opacity: 0, y: 6 }, { opacity: 1, y: 0, duration: 0.22, ease: "power2.out", clearProps: "transform,opacity" });
  }
  setTimeout(() => {
    state.fitAddon?.fit();
    if (state.lastMetrics) renderCharts(filterSeries(state.lastMetrics.series || []));
  }, 30);
}

// --- Command Palette (Ctrl+K / Cmd+K) ---

let cmdPaletteItems = [];
let cmdPaletteIdx = 0;

function buildCommandPaletteItems(query) {
  const q = (query || "").trim().toLowerCase();
  const items = [];

  for (const h of state.hosts) {
    items.push({
      group: "Servers",
      label: h.name,
      sub: h.authType === "local" ? `local · ${h.user}` : `${h.user}@${h.host}:${h.port}`,
      run: () => selectHost(h.id),
    });
  }

  const views = [
    { id: "monitor", label: "Telemetry View", sub: "Full server metrics" },
    { id: "ssh", label: "SSH Terminal", sub: "Full-screen PTY shell" },
    { id: "tasks", label: "Task Runner", sub: "One-shot commands & presets" },
    { id: "agentic", label: "Agentic AI Mission Control", sub: "Autonomous VPS tasks" },
  ];
  for (const v of views) {
    items.push({
      group: "Workspace Views",
      label: v.label,
      sub: v.sub,
      run: () => switchWorkspaceView(v.id),
    });
  }

  for (const t of state.tasks.slice(0, 8)) {
    items.push({
      group: "Task Presets",
      label: t.name,
      sub: t.cmd,
      run: () => {
        if (state.view === "monitor" || state.view === "ssh" || state.view === "agentic") {
          switchWorkspaceView("tasks");
        }
        $("quick-cmd-input").value = t.cmd;
        executeTask(t.cmd);
      },
    });
  }

  items.push(
    { group: "Actions", label: "Add VPS Host", sub: "Configure new SSH target", run: () => openHostModal(null) },
    ...(state.cloudMode ? [] : [{ group: "Actions", label: "Import ~/.ssh/config", sub: "Scan local SSH config", run: () => openImportModal() }]),
    ...(activeHost() ? [{ group: "Actions", label: "Configure Active Host", sub: activeHost().name, run: () => openHostModal(activeHost()) }] : []),
    { group: "Actions", label: "Connect Interactive SSH", sub: "Open PTY WebSocket", run: () => { switchWorkspaceView("ssh"); connectSsh(); } },
    { group: "Actions", label: "New Agentic AI Task", sub: "Open Mission Control", run: () => { switchWorkspaceView("agentic"); newAgentTask(); } },
    { group: "Actions", label: "Agent Connection Settings", sub: "VPS agents & API keys", run: () => { switchWorkspaceView("agentic"); $("agent-conn-modal").showModal(); } },
    { group: "Actions", label: "Toggle Server Sidebar", sub: "Show or hide left server list (Ctrl+B)", run: () => toggleSidebarDesktop() },
    { group: "Actions", label: "Reset All Window Sizes", sub: "Restore default panel widths & heights", run: () => resetAllPaneSizes() },
    { group: "Actions", label: "Toggle Dark / Light Theme", sub: "Switch interface polarity", run: () => toggleTheme() },
    { group: "Actions", label: "Refresh Telemetry Now", sub: "Poll active host metrics", run: () => pollMetricsOnce() },
  );

  if (!q) return items;
  return items.filter((it) => `${it.group} ${it.label} ${it.sub}`.toLowerCase().includes(q));
}

function renderCommandPalette() {
  const list = $("cmd-palette-list");
  if (!list) return;
  list.replaceChildren();
  cmdPaletteItems = buildCommandPaletteItems($("cmd-palette-input")?.value || "");
  if (cmdPaletteIdx >= cmdPaletteItems.length) cmdPaletteIdx = 0;

  if (!cmdPaletteItems.length) {
    const empty = document.createElement("div");
    empty.className = "cmd-empty";
    empty.textContent = "No matching commands or servers.";
    list.appendChild(empty);
    return;
  }

  let lastGroup = "";
  cmdPaletteItems.forEach((item, idx) => {
    if (item.group !== lastGroup) {
      lastGroup = item.group;
      const g = document.createElement("div");
      g.className = "cmd-group-label";
      g.textContent = item.group;
      list.appendChild(g);
    }
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = `cmd-item${idx === cmdPaletteIdx ? " selected" : ""}`;
    btn.setAttribute("role", "option");
    btn.setAttribute("aria-selected", String(idx === cmdPaletteIdx));

    const lbl = document.createElement("span");
    lbl.textContent = item.label;
    const sub = document.createElement("span");
    sub.className = "cmd-item-sub";
    sub.textContent = item.sub;
    btn.append(lbl, sub);

    btn.addEventListener("mouseenter", () => {
      cmdPaletteIdx = idx;
      list.querySelectorAll(".cmd-item").forEach((el, i) => {
        el.classList.toggle("selected", i === idx);
        el.setAttribute("aria-selected", String(i === idx));
      });
    });
    btn.addEventListener("click", () => {
      $("cmd-palette-modal").close();
      item.run();
    });
    list.appendChild(btn);
  });
}

function openCommandPalette() {
  const modal = $("cmd-palette-modal");
  if (!modal || !$("account-gate").classList.contains("hidden")) return;
  if (modal.open) {
    modal.close();
    return;
  }
  $("cmd-palette-input").value = "";
  cmdPaletteIdx = 0;
  renderCommandPalette();
  modal.showModal();
  $("cmd-palette-input").focus();
}

// --- IDE-grade Draggable Pane Resizers (Antigravity / VS Code style) ---

const PANE_DEFAULTS = {
  sidebarW: { cssVar: "--sidebar-w", unit: "px", def: 248, min: 180, max: 460 },
  agentRailW: { cssVar: "--agent-rail-w", unit: "px", def: 264, min: 180, max: 480 },
  agentInspW: { cssVar: "--agent-insp-w", unit: "px", def: 316, min: 220, max: 600 },
  execSshPct: { cssVar: "--exec-ssh-pct", unit: "%", def: 55, min: 25, max: 78 },
  execPaneH: { cssVar: "--exec-pane-h", unit: "px", def: 360, min: 240, max: 760 },
  presetColW: { cssVar: "--preset-col-w", unit: "px", def: 196, min: 130, max: 380 },
};

let paneSizes = {};

function loadPaneSizes() {
  try {
    const raw = localStorage.getItem("vpsops_pane_sizes");
    const parsed = raw ? JSON.parse(raw) : {};
    paneSizes = parsed && typeof parsed === "object" ? parsed : {};
  } catch {
    paneSizes = {};
  }
  for (const [key, cfg] of Object.entries(PANE_DEFAULTS)) {
    const val = Number(paneSizes[key]);
    if (Number.isFinite(val)) {
      applyPaneSize(key, val, false);
    }
  }
}

function savePaneSizes() {
  try {
    localStorage.setItem("vpsops_pane_sizes", JSON.stringify(paneSizes));
  } catch {
    // ignore storage errors
  }
}

function applyPaneSize(key, rawVal, persist = true) {
  const cfg = PANE_DEFAULTS[key];
  if (!cfg) return cfg?.def;
  const clamped = Math.max(cfg.min, Math.min(cfg.max, Math.round(rawVal * 10) / 10));
  paneSizes[key] = clamped;
  document.documentElement.style.setProperty(cfg.cssVar, `${clamped}${cfg.unit}`);
  if (persist) savePaneSizes();
  return clamped;
}

function resetPaneSize(key) {
  const cfg = PANE_DEFAULTS[key];
  if (!cfg) return;
  delete paneSizes[key];
  document.documentElement.style.removeProperty(cfg.cssVar);
  savePaneSizes();
  schedulePaneReflow();
}

function resetAllPaneSizes() {
  paneSizes = {};
  for (const cfg of Object.values(PANE_DEFAULTS)) {
    document.documentElement.style.removeProperty(cfg.cssVar);
  }
  savePaneSizes();
  schedulePaneReflow();
}

let paneReflowRaf = 0;
function schedulePaneReflow() {
  if (paneReflowRaf) cancelAnimationFrame(paneReflowRaf);
  paneReflowRaf = requestAnimationFrame(() => {
    state.fitAddon?.fit();
    if (state.lastMetrics) renderCharts(filterSeries(state.lastMetrics.series || []));
  });
}

function wirePaneResizer(handleId, opts) {
  const handle = $(handleId);
  if (!handle) return;
  const { key, axis = "x", getValueFromEvent, step = 16 } = opts;
  const bodyCls = axis === "y" ? "is-resizing-row" : "is-resizing-col";

  handle.addEventListener("pointerdown", (ev) => {
    if (ev.button !== 0) return;
    ev.preventDefault();
    handle.setPointerCapture(ev.pointerId);
    handle.classList.add("is-dragging");
    document.body.classList.add(bodyCls);

    const startVal = Number.isFinite(paneSizes[key]) ? paneSizes[key] : PANE_DEFAULTS[key].def;
    const startX = ev.clientX;
    const startY = ev.clientY;

    const onMove = (moveEv) => {
      const next = getValueFromEvent(moveEv, { startVal, startX, startY });
      if (Number.isFinite(next)) {
        applyPaneSize(key, next, false);
        schedulePaneReflow();
      }
    };

    const onUp = () => {
      handle.classList.remove("is-dragging");
      document.body.classList.remove(bodyCls);
      savePaneSizes();
      schedulePaneReflow();
      handle.removeEventListener("pointermove", onMove);
      handle.removeEventListener("pointerup", onUp);
      handle.removeEventListener("pointercancel", onUp);
    };

    handle.addEventListener("pointermove", onMove);
    handle.addEventListener("pointerup", onUp);
    handle.addEventListener("pointercancel", onUp);
  });

  handle.addEventListener("dblclick", () => resetPaneSize(key));

  handle.addEventListener("keydown", (ev) => {
    const curr = Number.isFinite(paneSizes[key]) ? paneSizes[key] : PANE_DEFAULTS[key].def;
    if (ev.key === "Home") {
      ev.preventDefault();
      resetPaneSize(key);
      return;
    }
    const decKey = axis === "y" ? "ArrowUp" : "ArrowLeft";
    const incKey = axis === "y" ? "ArrowDown" : "ArrowRight";
    const dir = opts.invertKeys ? -1 : 1;
    if (ev.key === decKey) {
      ev.preventDefault();
      applyPaneSize(key, curr - step * dir, true);
      schedulePaneReflow();
    } else if (ev.key === incKey) {
      ev.preventDefault();
      applyPaneSize(key, curr + step * dir, true);
      schedulePaneReflow();
    }
  });
}

function initPaneResizers() {
  loadPaneSizes();

  // 1. Main left server sidebar
  wirePaneResizer("resizer-sidebar", {
    key: "sidebarW",
    axis: "x",
    getValueFromEvent: (ev, { startVal, startX }) => startVal + (ev.clientX - startX),
  });

  // 2. Agentic left thread rail
  wirePaneResizer("resizer-agent-rail", {
    key: "agentRailW",
    axis: "x",
    getValueFromEvent: (ev, { startVal, startX }) => {
      const ws = $("agent-workspace");
      const maxAllow = ws ? Math.min(PANE_DEFAULTS.agentRailW.max, ws.clientWidth - 420) : PANE_DEFAULTS.agentRailW.max;
      return Math.min(maxAllow, startVal + (ev.clientX - startX));
    },
  });

  // 3. Agentic right inspector panel (dragging left widens inspector)
  wirePaneResizer("resizer-agent-inspector", {
    key: "agentInspW",
    axis: "x",
    invertKeys: true,
    getValueFromEvent: (ev, { startVal, startX }) => {
      const ws = $("agent-workspace");
      const maxAllow = ws ? Math.min(PANE_DEFAULTS.agentInspW.max, ws.clientWidth - 420) : PANE_DEFAULTS.agentInspW.max;
      return Math.min(maxAllow, startVal - (ev.clientX - startX));
    },
  });

  // 4. Split View: SSH vs Task Runner horizontal split
  wirePaneResizer("resizer-exec-split", {
    key: "execSshPct",
    axis: "x",
    step: 3,
    getValueFromEvent: (ev) => {
      const pane = $("exec-pane");
      if (!pane) return NaN;
      const rect = pane.getBoundingClientRect();
      if (rect.width <= 0) return NaN;
      return ((ev.clientX - rect.left) / rect.width) * 100;
    },
  });

  // 5. Split View: Execution pane height (dragging up increases height)
  wirePaneResizer("resizer-exec-height", {
    key: "execPaneH",
    axis: "y",
    invertKeys: true,
    getValueFromEvent: (ev, { startVal, startY }) => startVal - (ev.clientY - startY),
  });

  // 6. Task Runner: Presets column width
  wirePaneResizer("resizer-tasks-presets", {
    key: "presetColW",
    axis: "x",
    getValueFromEvent: (ev, { startVal, startX }) => startVal + (ev.clientX - startX),
  });
}

function setSidebarCollapsed(collapsed) {
  const shell = $("app-shell");
  if (!shell) return;
  shell.classList.toggle("sidebar-collapsed", Boolean(collapsed));
  $("btn-sidebar-toggle")?.setAttribute("aria-expanded", String(!collapsed));
  try {
    localStorage.setItem("vpsops_sidebar_collapsed", collapsed ? "1" : "0");
  } catch {
    // ignore storage errors
  }
  setTimeout(() => {
    state.fitAddon?.fit();
    if (state.lastMetrics) renderCharts(filterSeries(state.lastMetrics.series || []));
  }, 220);
}

function toggleSidebarDesktop() {
  const shell = $("app-shell");
  if (!shell) return;
  setSidebarCollapsed(!shell.classList.contains("sidebar-collapsed"));
}

function wireEvents() {
  // Desktop collapsible sidebar & mobile drawer
  $("btn-sidebar-toggle")?.addEventListener("click", toggleSidebarDesktop);
  $("btn-sidebar-close")?.addEventListener("click", () => {
    if (window.innerWidth <= 780) toggleDrawer(false);
    else setSidebarCollapsed(true);
  });
  $("btn-mobile-menu").addEventListener("click", () => toggleDrawer());
  $("sidebar-backdrop").addEventListener("click", () => toggleDrawer(false));

  // Host search filter
  $("host-search")?.addEventListener("input", (ev) => {
    state.hostFilter = ev.target.value || "";
    renderHostList();
  });

  // Command palette events
  $("btn-cmd-palette")?.addEventListener("click", openCommandPalette);
  $("cmd-palette-input")?.addEventListener("input", () => {
    cmdPaletteIdx = 0;
    renderCommandPalette();
  });
  $("cmd-palette-input")?.addEventListener("keydown", (ev) => {
    if (ev.key === "ArrowDown") {
      ev.preventDefault();
      if (cmdPaletteItems.length) {
        cmdPaletteIdx = (cmdPaletteIdx + 1) % cmdPaletteItems.length;
        renderCommandPalette();
      }
    } else if (ev.key === "ArrowUp") {
      ev.preventDefault();
      if (cmdPaletteItems.length) {
        cmdPaletteIdx = (cmdPaletteIdx - 1 + cmdPaletteItems.length) % cmdPaletteItems.length;
        renderCommandPalette();
      }
    } else if (ev.key === "Enter") {
      ev.preventDefault();
      const item = cmdPaletteItems[cmdPaletteIdx];
      if (item) {
        $("cmd-palette-modal").close();
        item.run();
      }
    }
  });
  $("cmd-palette-modal")?.addEventListener("click", (ev) => {
    if (ev.target === $("cmd-palette-modal")) $("cmd-palette-modal").close();
  });

  // Android SSH Accessory Keybar (pointerdown prevents stealing focus from soft keyboard)
  const KEY_SEQ = {
    ESC: "\x1b",
    TAB: "\t",
    UP: "\x1b[A",
    DOWN: "\x1b[B",
    RIGHT: "\x1b[C",
    LEFT: "\x1b[D",
    CTRL_C: "\x03",
  };
  $("ssh-keybar").addEventListener("pointerdown", (ev) => {
    const btn = ev.target.closest(".key-btn");
    if (!btn) return;
    ev.preventDefault();
    if (btn.dataset.mod === "ctrl") {
      setModifier("ctrl", !state.modCtrl);
      state.term?.focus();
    } else if (btn.dataset.mod === "alt") {
      setModifier("alt", !state.modAlt);
      state.term?.focus();
    } else if (btn.dataset.key && KEY_SEQ[btn.dataset.key]) {
      sendTerminalKey(KEY_SEQ[btn.dataset.key]);
    } else if (btn.dataset.char) {
      sendTerminalKey(btn.dataset.char);
    }
  });

  // Auth gate unlock
  $("auth-form").addEventListener("submit", async (ev) => {
    ev.preventDefault();
    const token = $("auth-token-input").value.trim();
    try {
      await api("/api/auth", { method: "POST", body: JSON.stringify({ token }) });
      state.authPromptOpen = false;
      $("auth-modal").close();
      await loadSessionData();
    } catch (err) {
      $("auth-error").classList.remove("hidden");
      $("auth-error").textContent = err.message;
    }
  });

  // Workspace view tabs
  document.querySelectorAll(".segmented-tabs .tab-btn").forEach((btn) => {
    btn.addEventListener("click", () => switchWorkspaceView(btn.dataset.view));
  });

  // Window filter
  $("window-filter").addEventListener("click", (ev) => {
    const btn = ev.target.closest(".pill-btn");
    if (!btn) return;
    $("window-filter").querySelectorAll(".pill-btn").forEach((b) => b.classList.remove("active"));
    btn.classList.add("active");
    state.windowSec = Number(btn.dataset.window || 0);
    if (state.lastMetrics) {
      const sliced = filterSeries(state.lastMetrics.series || []);
      renderCharts(sliced);
      renderMetricsTable(sliced);
    }
  });

  // Poll interval filter
  $("poll-filter").addEventListener("click", (ev) => {
    const btn = ev.target.closest(".pill-btn");
    if (!btn) return;
    $("poll-filter").querySelectorAll(".pill-btn").forEach((b) => b.classList.remove("active"));
    btn.classList.add("active");
    state.pollMs = Number(btn.dataset.poll || 0);
    restartPolling();
  });

  // Table view toggle
  $("btn-table-toggle").addEventListener("click", () => {
    state.tableVisible = !state.tableVisible;
    $("metrics-table-wrap").classList.toggle("hidden", !state.tableVisible);
    $("btn-table-toggle").setAttribute("aria-pressed", String(state.tableVisible));
    if (state.tableVisible && state.lastMetrics) {
      renderMetricsTable(filterSeries(state.lastMetrics.series || []));
      if (canAnimate()) {
        window.gsap.fromTo("#metrics-table-wrap", { opacity: 0, y: 8 }, { opacity: 1, y: 0, duration: 0.24, ease: "power2.out" });
      }
    }
  });

  $("btn-refresh-now").addEventListener("click", pollMetricsOnce);
  $("btn-retry-conn").addEventListener("click", pollMetricsOnce);

  // Theme toggles (console + landing gate)
  $("btn-theme-toggle").addEventListener("click", toggleTheme);
  $("btn-gate-theme")?.addEventListener("click", toggleTheme);

  // SSH controls
  $("btn-ssh-connect").addEventListener("click", connectSsh);
  $("btn-ssh-disconnect").addEventListener("click", disconnectSsh);
  $("btn-ssh-clear").addEventListener("click", () => state.term?.clear());

  // Task Runner
  $("quick-exec-form").addEventListener("submit", (ev) => {
    ev.preventDefault();
    executeTask($("quick-cmd-input").value);
  });

  $("btn-copy-exec")?.addEventListener("click", async () => {
    const btn = $("btn-copy-exec");
    try {
      await navigator.clipboard.writeText($("exec-output").textContent || "");
      btn.textContent = "Copied";
      setTimeout(() => { btn.textContent = "Copy"; }, 1400);
    } catch {
      btn.textContent = "Failed";
    }
  });

  $("btn-save-task").addEventListener("click", () => {
    const cmd = $("quick-cmd-input").value.trim();
    openPresetModal(null, cmd);
  });

  $("btn-new-preset")?.addEventListener("click", () => openPresetModal(null, ""));
  $("btn-close-preset-modal")?.addEventListener("click", () => $("preset-modal").close());
  $("btn-cancel-preset")?.addEventListener("click", () => $("preset-modal").close());

  $("preset-form")?.addEventListener("submit", async (ev) => {
    ev.preventDefault();
    const name = $("preset-name").value.trim();
    const cmd = $("preset-cmd").value.trim();
    const errBox = $("preset-error");
    errBox.classList.add("hidden");
    if (!name || !cmd) {
      errBox.classList.remove("hidden");
      errBox.textContent = "Preset name and command are required.";
      return;
    }
    try {
      if (state.editingPresetId) {
        await api(`/api/tasks/${encodeURIComponent(state.editingPresetId)}`, {
          method: "PUT",
          body: JSON.stringify({ name, cmd }),
        });
      } else {
        await api("/api/tasks", {
          method: "POST",
          body: JSON.stringify({ name, cmd }),
        });
      }
      $("preset-modal").close();
      await loadTasksAndHistory();
    } catch (err) {
      errBox.classList.remove("hidden");
      errBox.textContent = err.message;
    }
  });

  $("btn-delete-preset")?.addEventListener("click", async () => {
    if (!state.editingPresetId) return;
    const id = state.editingPresetId;
    $("preset-modal").close();
    await deletePresetById(id);
  });

  // Agentic AI events
  $("btn-agent-new").addEventListener("click", newAgentTask);
  $("btn-agent-settings").addEventListener("click", () => $("agent-conn-modal").showModal());
  $("agent-model-chip")?.addEventListener("click", () => $("agent-conn-modal").showModal());
  $("btn-agent-conn-close").addEventListener("click", () => $("agent-conn-modal").close());

  $("btn-agent-inspector-toggle")?.addEventListener("click", () => {
    const ws = $("agent-workspace");
    const btn = $("btn-agent-inspector-toggle");
    if (!ws) return;
    if (window.innerWidth <= 1220) {
      const open = ws.classList.toggle("inspector-open");
      btn?.setAttribute("aria-expanded", String(open));
    } else {
      const collapsed = ws.classList.toggle("inspector-collapsed");
      btn?.setAttribute("aria-expanded", String(!collapsed));
    }
  });

  $("ag-prompt-input")?.addEventListener("keydown", (ev) => {
    if ((ev.ctrlKey || ev.metaKey) && ev.key === "Enter") {
      ev.preventDefault();
      $("agentic-prompt-form").requestSubmit();
    }
  });

  $("btn-agent-detect").addEventListener("click", () => {
    state.agentModeOverride = null;
    detectVpsAgents();
  });

  $("btn-agent-toggle-key").addEventListener("click", () => {
    const panel = $("agent-apikey-panel");
    const isHidden = panel.classList.contains("hidden");
    if (isHidden) {
      state.agentModeOverride = "apikey";
      renderAgentConnectionState();
    } else if (state.agentDetect?.available) {
      state.agentModeOverride = null;
      renderAgentConnectionState();
    }
  });

  $("agent-vps-select").addEventListener("change", () => {
    syncVpsModelSelect();
    state.agentModeOverride = null;
    renderAgentConnectionState();
  });

  $("agent-vps-model").addEventListener("change", renderAgentConnectionState);

  $("ag-provider").addEventListener("change", () => {
    const prov = $("ag-provider").value;
    $("ag-baseurl-wrap").classList.toggle("hidden", prov !== "openai_compatible");
    $("ag-model").value = PROVIDER_DEFAULT_MODELS[prov] || "claude-opus-5-5";
  });

  $("agent-apikey-panel").addEventListener("submit", async (ev) => {
    ev.preventDefault();
    const payload = {
      provider: $("ag-provider").value,
      model: $("ag-model").value.trim(),
      baseUrl: $("ag-baseurl").value.trim(),
    };
    const keyVal = $("ag-apikey").value.trim();
    if (keyVal) payload.apiKey = keyVal;
    try {
      state.agentConfig = await api("/api/agent/config", {
        method: "POST",
        body: JSON.stringify(payload),
      });
      $("ag-apikey").value = "";
      syncAgentKeyForm();
      renderAgentConnectionState();
    } catch (err) {
      $("ag-key-status").textContent = err.message;
    }
  });

  $("btn-agent-clear-key").addEventListener("click", async () => {
    try {
      state.agentConfig = await api("/api/agent/config", { method: "DELETE" });
      $("ag-apikey").value = "";
      state.agentModeOverride = null;
      syncAgentKeyForm();
      await detectVpsAgents();
    } catch (err) {
      $("ag-key-status").textContent = err.message;
    }
  });

  document.querySelectorAll(".agent-chip").forEach((chip) => {
    chip.addEventListener("click", () => {
      const prompt = chip.dataset.prompt || "";
      $("ag-prompt-input").value = prompt;
      newAgentTask();
      startAgentTask(prompt);
    });
  });

  $("agentic-prompt-form").addEventListener("submit", (ev) => {
    ev.preventDefault();
    const prompt = $("ag-prompt-input").value.trim();
    if (!prompt) return;
    $("ag-prompt-input").value = "";
    newAgentTask();
    startAgentTask(prompt);
  });

  $("btn-agent-approve").addEventListener("click", () => decideAgentTask("approve"));
  $("btn-agent-deny").addEventListener("click", () => decideAgentTask("deny"));
  $("btn-agent-stop").addEventListener("click", cancelAgentTask);

  document.querySelectorAll(".agent-insp-tab").forEach((tab) => {
    tab.addEventListener("click", () => {
      state.agentInspectorTab = tab.dataset.insp || "steps";
      renderAgentInspector();
    });
  });

  // Modals
  $("btn-add-host").addEventListener("click", () => openHostModal(null));
  $("btn-empty-add-host")?.addEventListener("click", () => openHostModal(null));
  $("btn-edit-host").addEventListener("click", () => {
    const h = activeHost();
    if (h) openHostModal(h);
  });
  $("btn-close-host-modal").addEventListener("click", () => $("host-modal").close());
  $("btn-import-ssh").addEventListener("click", openImportModal);
  $("btn-close-import-modal").addEventListener("click", () => $("import-modal").close());
  $("f-auth").addEventListener("change", syncAuthFields);

  $("host-form").addEventListener("submit", async (ev) => {
    ev.preventDefault();
    const authType = state.editingHostId === "local" ? "local" : $("f-auth").value;
    const payload = {
      name: $("f-name").value.trim(),
      authType,
      host: $("f-host").value.trim(),
      port: Number($("f-port").value),
      user: $("f-user").value.trim(),
      keyPath: authType === "key" ? $("f-key").value.trim() : "",
      rememberCredentials: $("f-remember") ? Boolean($("f-remember").checked) : true,
    };
    const pw = $("f-pw").value;
    if (pw) payload.password = pw;
    const pem = $("f-key-pem")?.value?.trim() || "";
    if (pem) payload.privateKeyPem = pem;

    try {
      let saved;
      if (state.editingHostId) {
        saved = await api(`/api/hosts/${encodeURIComponent(state.editingHostId)}`, {
          method: "PUT",
          body: JSON.stringify(payload),
        });
      } else {
        saved = await api("/api/hosts", {
          method: "POST",
          body: JSON.stringify(payload),
        });
      }
      await loadHosts();
      $("host-modal").close();
      selectHost(saved.host.id);
    } catch (err) {
      const box = $("host-test-result");
      box.classList.remove("hidden");
      box.textContent = err.message;
    }
  });

  $("btn-delete-host").addEventListener("click", async () => {
    if (!state.editingHostId || (state.editingHostId === "local" && !state.cloudMode)) return;
    await api(`/api/hosts/${encodeURIComponent(state.editingHostId)}`, { method: "DELETE" });
    $("host-modal").close();
    await loadHosts();
    selectHost(state.hosts[0]?.id || "");
  });

  // Debounced resize + visibility-aware polling
  let resizeRaf = 0;
  window.addEventListener("resize", () => {
    if (resizeRaf) cancelAnimationFrame(resizeRaf);
    resizeRaf = requestAnimationFrame(() => {
      state.fitAddon?.fit();
      if (state.lastMetrics) renderCharts(filterSeries(state.lastMetrics.series || []));
    });
  });
  document.addEventListener("visibilitychange", () => {
    if (document.visibilityState === "visible") {
      pollMetricsOnce();
    }
  });
  window.visualViewport?.addEventListener("resize", () => {
    setTimeout(() => {
      state.fitAddon?.fit();
      state.term?.scrollToBottom();
    }, 60);
  });

  // Keyboard shortcuts (Ctrl+K Command Palette, Ctrl+B Sidebar, Ctrl+` SSH, R Refresh)
  window.addEventListener("keydown", (ev) => {
    if ((ev.ctrlKey || ev.metaKey) && ev.key.toLowerCase() === "k") {
      ev.preventDefault();
      openCommandPalette();
    } else if ((ev.ctrlKey || ev.metaKey) && ev.key.toLowerCase() === "b") {
      ev.preventDefault();
      toggleSidebarDesktop();
    } else if (ev.ctrlKey && ev.key === "`") {
      ev.preventDefault();
      state.term?.focus();
    } else if (
      ev.key.toLowerCase() === "r" &&
      !ev.ctrlKey &&
      !ev.metaKey &&
      !["INPUT", "TEXTAREA", "SELECT"].includes(document.activeElement?.tagName || "") &&
      !document.activeElement?.closest(".xterm")
    ) {
      pollMetricsOnce();
    }
  });
}

async function loadSessionData() {
  try {
    await loadHosts();
    await loadAgentConfig();
    await loadTasksAndHistory();
    await pollMetricsOnce();
    restartPolling();
  } catch (err) {
    if (err.message !== "Authentication required") {
      $("error-banner").classList.remove("hidden");
      $("error-banner-text").textContent = err.message;
    }
  }
}

let accountRegisterMode = false;

function updatePwStrength() {
  const box = $("acc-pw-strength");
  const txt = $("acc-pw-strength-text");
  if (!box || !txt) return;
  const val = $("acc-pw")?.value || "";
  if (!accountRegisterMode || !val) {
    box.classList.add("hidden");
    return;
  }
  box.classList.remove("hidden");
  let score = 1;
  if (val.length >= 8 && (/[0-9]/.test(val) || /[^a-zA-Z0-9]/.test(val))) score = 2;
  if (val.length >= 12 && /[A-Z]/.test(val) && /[0-9]/.test(val)) score = 3;
  box.dataset.level = String(score);
  txt.textContent = score === 1 ? "Weak" : score === 2 ? "Good" : "Strong";
}

function setAccountMode(reg) {
  accountRegisterMode = reg;
  $("acc-tab-login").classList.toggle("active", !reg);
  $("acc-tab-register").classList.toggle("active", reg);
  $("acc-tab-login").setAttribute("aria-selected", String(!reg));
  $("acc-tab-register").setAttribute("aria-selected", String(reg));
  if ($("acc-form-title")) {
    $("acc-form-title").textContent = reg ? "Create operator account" : "Sign in to Console";
  }
  if ($("acc-form-sub")) {
    $("acc-form-sub").textContent = reg
      ? "Provision a new account on your self-hosted auth node."
      : "Authenticate against your self-hosted auth node to manage servers and agents.";
  }
  $("acc-user-label").textContent = reg ? "Username" : "Username or email";
  $("acc-user").placeholder = reg ? "operator" : "operator@domain.com";
  $("acc-email-wrap").classList.toggle("hidden", !reg);
  $("acc-confirm-wrap").classList.toggle("hidden", !reg);
  $("acc-submit").textContent = reg ? "Create account & sign in" : "Sign in";
  $("acc-error").classList.add("hidden");
  updatePwStrength();
}

function showAccountGate(show) {
  $("account-gate").classList.toggle("hidden", !show);
  $("app-shell").classList.toggle("hidden", show);
  if (show) probeGateAuth();
}

function updateAccountBadge(user) {
  const row = $("account-badge-row");
  if (user) {
    row.classList.remove("hidden");
    const displayName = (user.username || "Operator").trim();
    $("account-user-label").textContent = displayName;
    const av = $("account-avatar");
    if (av) {
      av.textContent = displayName.slice(0, 2).toUpperCase();
    }
  } else {
    row.classList.add("hidden");
  }
}

let gateSparkPts = [];

function drawGateSpark() {
  const svg = $("gate-auth-spark");
  if (!svg) return;
  const w = 560, h = 44;
  const pts = gateSparkPts.slice(-60);
  if (pts.length < 2) {
    svg.innerHTML = "";
    return;
  }
  const max = Math.max(...pts), min = Math.min(...pts);
  const span = Math.max(max - min, 4);
  const step = w / (pts.length - 1);
  const yOf = (v) => h - 6 - ((v - min) / span) * (h - 14);
  const d = pts.map((v, i) => `${i ? "L" : "M"}${(i * step).toFixed(1)},${yOf(v).toFixed(1)}`).join(" ");
  svg.innerHTML =
    `<path d="${d}" fill="none" stroke="var(--series-1)" stroke-width="1.75" stroke-linejoin="round"/>` +
    `<circle cx="${((pts.length - 1) * step).toFixed(1)}" cy="${yOf(pts[pts.length - 1]).toFixed(1)}" r="3" fill="var(--series-1)"/>`;
}

// Live probe of the account database on the VPS, shown on the gate itself.
// Repeats every 5 s while the gate is open so the sparkline draws real latency.
async function probeGateAuth() {
  const wrap = $("gate-auth-status");
  const txt = $("gate-auth-text");
  if (!wrap || !txt) return;
  const saved = (localStorage.getItem("vpsops_auth_url") || "").replace(/\/+$/, "");
  const base = saved || `${location.origin}/vps-ops-auth`;
  const hostEl = $("gate-auth-host");
  if (hostEl) {
    try {
      hostEl.textContent = new URL(base).host;
    } catch {
      hostEl.textContent = location.host || "Self-hosted";
    }
  }
  wrap.classList.remove("is-online", "is-offline");
  if (!txt.textContent.startsWith("Online") && txt.textContent !== "Offline") {
    txt.textContent = "Checking…";
  }
  const started = performance.now();
  try {
    const ctrl = new AbortController();
    const timer = setTimeout(() => ctrl.abort(), 6000);
    const res = await fetch(`${base}/health`, { signal: ctrl.signal, cache: "no-store" });
    clearTimeout(timer);
    if (!res.ok) throw new Error(`HTTP ${res.status}`);
    const ms = Math.round(performance.now() - started);
    wrap.classList.add("is-online");
    txt.textContent = `Online · ${ms} ms`;
    gateSparkPts.push(ms);
    if (gateSparkPts.length > 60) gateSparkPts.shift();
    drawGateSpark();
  } catch {
    wrap.classList.add("is-offline");
    txt.textContent = "Offline";
  }
  setTimeout(() => {
    if (!$("account-gate").classList.contains("hidden") && document.visibilityState === "visible") {
      probeGateAuth();
    }
  }, 5000);
}

function wireAccountGate() {
  const savedUrl = localStorage.getItem("vpsops_auth_url") || "";
  $("acc-url").value = savedUrl;

  $("acc-tab-login").addEventListener("click", () => setAccountMode(false));
  $("acc-tab-register").addEventListener("click", () => setAccountMode(true));

  // Password visibility toggle & strength indicator
  $("btn-toggle-pw")?.addEventListener("click", () => {
    const pw = $("acc-pw");
    const btn = $("btn-toggle-pw");
    if (!pw || !btn) return;
    const isText = pw.type === "text";
    pw.type = isText ? "password" : "text";
    btn.textContent = isText ? "Show" : "Hide";
    btn.setAttribute("aria-label", isText ? "Show password" : "Hide password");
  });
  $("acc-pw")?.addEventListener("input", updatePwStrength);

  // Interactive landing preview tabs
  document.querySelectorAll(".gate-preview-tab").forEach((tab) => {
    tab.addEventListener("click", () => {
      const target = tab.dataset.preview;
      document.querySelectorAll(".gate-preview-tab").forEach((t) => {
        const on = t.dataset.preview === target;
        t.classList.toggle("active", on);
        t.setAttribute("aria-selected", String(on));
      });
      document.querySelectorAll("[data-preview-pane]").forEach((pane) => {
        pane.classList.toggle("hidden", pane.dataset.previewPane !== target);
      });
    });
  });

  $("account-form").addEventListener("submit", async (ev) => {
    ev.preventDefault();
    const customUrl = $("acc-url").value.trim().replace(/\/+$/, "");
    const u = $("acc-user").value.trim();
    const pw = $("acc-pw").value;
    const errBox = $("acc-error");
    errBox.classList.add("hidden");

    if (accountRegisterMode) {
      const em = $("acc-email").value.trim();
      if (!em) {
        errBox.classList.remove("hidden");
        errBox.textContent = "Email is required.";
        return;
      }
      if (pw !== $("acc-confirm").value) {
        errBox.classList.remove("hidden");
        errBox.textContent = "Passwords do not match.";
        return;
      }
    }

    const submitBtn = $("acc-submit");
    submitBtn.disabled = true;
    try {
      const endpoint = accountRegisterMode ? "/api/account/register" : "/api/account/login";
      const payload = accountRegisterMode
        ? { username: u, email: $("acc-email").value.trim(), password: pw, authUrl: customUrl }
        : { login: u, password: pw, authUrl: customUrl };
      const res = await fetch(endpoint, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(payload),
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok || !data.ok) {
        throw new Error(data.error || `HTTP ${res.status}`);
      }
      if (customUrl) localStorage.setItem("vpsops_auth_url", customUrl);
      else localStorage.removeItem("vpsops_auth_url");
      $("acc-pw").value = "";
      $("acc-confirm").value = "";
      updateAccountBadge(data.user);
      showAccountGate(false);
      await loadSessionData();
    } catch (err) {
      errBox.classList.remove("hidden");
      errBox.textContent = err.message || "Could not reach the auth server on the VPS";
    } finally {
      submitBtn.disabled = false;
    }
  });

  $("btn-account-logout").addEventListener("click", async () => {
    await fetch("/api/account/logout", { method: "POST" }).catch(() => {});
    updateAccountBadge(null);
    if (state.pollTimer) clearInterval(state.pollTimer);
    disconnectSsh();
    showAccountGate(true);
  });
}

async function bootAuth() {
  try {
    const savedTheme = localStorage.getItem("vpsops_theme");
    if (savedTheme === "light" || savedTheme === "dark") {
      applyTheme(savedTheme);
    }
    if (localStorage.getItem("vpsops_sidebar_collapsed") === "1") {
      setSidebarCollapsed(true);
    }
  } catch {
    // ignore storage errors
  }
  initTerminal();
  initPaneResizers();
  wireEvents();
  wireAccountGate();
  try {
    const infoRes = await fetch("/api/app-info");
    if (infoRes.ok) {
      const info = await infoRes.json().catch(() => ({}));
      state.cloudMode = Boolean(info.cloudMode);
      applyCloudModeUI();
    }
  } catch {
    // ignore app-info fetch error
  }
  try {
    const res = await fetch("/api/account/me");
    const data = await res.json().catch(() => ({}));
    if (typeof data.cloudMode === "boolean") {
      state.cloudMode = data.cloudMode;
      applyCloudModeUI();
    }
    if (res.ok && data.ok) {
      if (data.user) updateAccountBadge(data.user);
      showAccountGate(false);
      await loadSessionData();
      return;
    }
  } catch {
    // fall through to login screen
  }
  showAccountGate(true);
}

bootAuth();
