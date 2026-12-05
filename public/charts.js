/**
 * Zero-dependency interactive SVG time-series chart renderer.
 * Follows dataviz skill specs: 2px lines, 10% area wash, 8px end-dot + 2px surface ring,
 * hairline solid gridlines, single Y-axis, crosshair + multi-series tooltip via textContent.
 */

const SVG_NS = "http://www.w3.org/2000/svg";

function svgEl(tag, attrs = {}) {
  const el = document.createElementNS(SVG_NS, tag);
  for (const [k, v] of Object.entries(attrs)) {
    el.setAttribute(k, String(v));
  }
  return el;
}

function niceMax(rawMax, fixedMax = null) {
  if (fixedMax !== null) return fixedMax;
  if (!Number.isFinite(rawMax) || rawMax <= 0) return 10;
  const exp = Math.pow(10, Math.floor(Math.log10(rawMax)));
  const frac = rawMax / exp;
  let nice = 10;
  if (frac <= 1) nice = 1;
  else if (frac <= 2) nice = 2;
  else if (frac <= 5) nice = 5;
  return nice * exp;
}

function fmtClock(tsSec) {
  const d = new Date(tsSec * 1000);
  return d.toTimeString().slice(0, 8);
}

export function renderLegend(container, seriesDefs) {
  if (!container) return;
  container.replaceChildren();
  if (seriesDefs.length < 2) return;
  for (const s of seriesDefs) {
    const item = document.createElement("span");
    item.className = "legend-item";
    const key = document.createElement("span");
    key.className = "legend-key";
    key.style.background = s.color;
    const label = document.createElement("span");
    label.textContent = s.label;
    item.append(key, label);
    container.appendChild(item);
  }
}

export function renderLineChart(container, opts) {
  const {
    data,
    series,
    yMaxFixed = null,
    formatValue = (v) => String(Math.round(v)),
    unitSuffix = "",
    areaSeriesIndex = 0,
  } = opts;

  const prevCount = Number(container.dataset.ptCount || 0);
  const width = Math.max(260, container.clientWidth || Number(container.dataset.lastWidth || 320));
  container.dataset.lastWidth = String(width);

  if (!data || data.length === 0) {
    container.dataset.ptCount = "0";
    container.replaceChildren();
    const empty = document.createElement("div");
    empty.style.cssText = "height:100%;display:flex;align-items:center;justify-content:center;color:var(--text-secondary);font-size:12px;";
    empty.textContent = "Waiting for telemetry samples…";
    container.appendChild(empty);
    return;
  }

  container.dataset.ptCount = String(data.length);
  const height = 176;
  const pad = { top: 10, right: 14, bottom: 22, left: 40 };
  const plotW = width - pad.left - pad.right;
  const plotH = height - pad.top - pad.bottom;

  let maxVal = 0;
  for (const pt of data) {
    for (const s of series) {
      const v = Number(s.accessor(pt) ?? 0);
      if (v > maxVal) maxVal = v;
    }
  }
  const yMax = niceMax(maxVal * 1.15, yMaxFixed);

  const svg = svgEl("svg", {
    class: "chart-svg",
    viewBox: `0 0 ${width} ${height}`,
    role: "img",
    tabindex: "0",
    "aria-label": opts.ariaLabel || "Time series chart",
  });

  // Gridlines + Y ticks (4 intervals)
  const tickCount = 4;
  for (let i = 0; i <= tickCount; i++) {
    const ratio = i / tickCount;
    const val = yMax * ratio;
    const y = pad.top + plotH - ratio * plotH;
    const lineAttrs = {
      x1: pad.left,
      y1: y.toFixed(1),
      x2: width - pad.right,
      y2: y.toFixed(1),
      stroke: i === 0 ? "var(--axis)" : "var(--gridline)",
      "stroke-width": 1,
    };
    if (i > 0) lineAttrs["stroke-dasharray"] = "3 3";
    svg.appendChild(svgEl("line", lineAttrs));
    const txt = svgEl("text", {
      x: pad.left - 6,
      y: (y + 3.5).toFixed(1),
      "text-anchor": "end",
      class: "chart-tick",
    });
    txt.textContent = formatValue(val);
    svg.appendChild(txt);
  }

  const n = data.length;
  const xAt = (idx) => {
    if (n === 1) return pad.left + plotW;
    return pad.left + (idx / (n - 1)) * plotW;
  };
  const yAt = (val) => {
    const clamped = Math.max(0, Math.min(yMax, Number(val || 0)));
    return pad.top + plotH - (clamped / yMax) * plotH;
  };

  // X-axis first & last time ticks
  const firstTick = svgEl("text", {
    x: pad.left,
    y: height - 5,
    "text-anchor": "start",
    class: "chart-tick",
  });
  firstTick.textContent = fmtClock(data[0].ts);
  svg.appendChild(firstTick);

  if (n > 1) {
    const lastTick = svgEl("text", {
      x: width - pad.right,
      y: height - 5,
      "text-anchor": "end",
      class: "chart-tick",
    });
    lastTick.textContent = fmtClock(data[n - 1].ts);
    svg.appendChild(lastTick);
  }

  // Area wash (subtle vertical fade 14% -> 0%) for primary series
  let areaPoly = null;
  if (areaSeriesIndex !== null && series[areaSeriesIndex] && n > 1) {
    const s = series[areaSeriesIndex];
    const gradId = `cg-${container.id || "c"}-${Math.random().toString(36).slice(2, 7)}`;
    const defs = svgEl("defs");
    const lg = svgEl("linearGradient", { id: gradId, x1: "0", y1: "0", x2: "0", y2: "1" });
    lg.appendChild(svgEl("stop", { offset: "0%", "stop-color": s.color, "stop-opacity": "0.16" }));
    lg.appendChild(svgEl("stop", { offset: "100%", "stop-color": s.color, "stop-opacity": "0.0" }));
    defs.appendChild(lg);
    svg.appendChild(defs);

    const pts = data.map((d, i) => `${xAt(i).toFixed(1)},${yAt(s.accessor(d)).toFixed(1)}`);
    const baseRight = `${xAt(n - 1).toFixed(1)},${(pad.top + plotH).toFixed(1)}`;
    const baseLeft = `${xAt(0).toFixed(1)},${(pad.top + plotH).toFixed(1)}`;
    areaPoly = svgEl("polygon", {
      points: `${pts.join(" ")} ${baseRight} ${baseLeft}`,
      fill: `url(#${gradId})`,
    });
    svg.appendChild(areaPoly);
  }

  // Series lines + 8px end-dot with 2px surface ring
  const drawnPaths = [];
  const endDots = [];
  for (const s of series) {
    if (n > 1) {
      const dAttr = data
        .map((pt, i) => `${i === 0 ? "M" : "L"}${xAt(i).toFixed(1)},${yAt(s.accessor(pt)).toFixed(1)}`)
        .join(" ");
      const p = svgEl("path", {
        d: dAttr,
        fill: "none",
        stroke: s.color,
        "stroke-width": 2,
        "stroke-linecap": "round",
        "stroke-linejoin": "round",
      });
      svg.appendChild(p);
      drawnPaths.push(p);
    }

    const lastPt = data[n - 1];
    const cx = xAt(n - 1).toFixed(1);
    const cy = yAt(s.accessor(lastPt)).toFixed(1);
    const dot = svgEl("circle", {
      cx,
      cy,
      r: 4,
      fill: s.color,
      stroke: "var(--surface-1)",
      "stroke-width": 2,
    });
    svg.appendChild(dot);
    endDots.push(dot);
  }

  // Crosshair + hover dots + tooltip
  const crosshair = svgEl("line", {
    x1: 0,
    y1: pad.top,
    x2: 0,
    y2: pad.top + plotH,
    stroke: "var(--axis)",
    "stroke-width": 1,
    visibility: "hidden",
  });
  svg.appendChild(crosshair);

  const hoverDots = series.map((s) => {
    const dot = svgEl("circle", {
      cx: 0,
      cy: 0,
      r: 4,
      fill: s.color,
      stroke: "var(--surface-1)",
      "stroke-width": 2,
      visibility: "hidden",
    });
    svg.appendChild(dot);
    return dot;
  });

  const tooltip = document.createElement("div");
  tooltip.className = "chart-tooltip hidden";
  container.replaceChildren(svg, tooltip);

  // GSAP line-draw reveal on initial chart appearance
  const reduceMotion = window.matchMedia?.("(prefers-reduced-motion: reduce)")?.matches;
  if (!reduceMotion && window.gsap && prevCount <= 1 && n > 1) {
    for (const p of drawnPaths) {
      const len = p.getTotalLength?.() || 0;
      if (len > 0) {
        p.style.strokeDasharray = `${len}`;
        p.style.strokeDashoffset = `${len}`;
        window.gsap.to(p, {
          strokeDashoffset: 0,
          duration: 0.55,
          ease: "power2.out",
          clearProps: "strokeDasharray,strokeDashoffset",
        });
      }
    }
    if (areaPoly) {
      window.gsap.fromTo(areaPoly, { opacity: 0 }, { opacity: 1, duration: 0.5, ease: "power2.out" });
    }
    window.gsap.fromTo(endDots, { scale: 0, transformOrigin: "center" }, { scale: 1, duration: 0.35, delay: 0.2, ease: "back.out(2)" });
  }

  let activeIdx = n - 1;

  function showAt(idx) {
    activeIdx = Math.max(0, Math.min(n - 1, idx));
    const pt = data[activeIdx];
    const x = xAt(activeIdx);

    crosshair.setAttribute("x1", x.toFixed(1));
    crosshair.setAttribute("x2", x.toFixed(1));
    crosshair.setAttribute("visibility", "visible");

    series.forEach((s, si) => {
      hoverDots[si].setAttribute("cx", x.toFixed(1));
      hoverDots[si].setAttribute("cy", yAt(s.accessor(pt)).toFixed(1));
      hoverDots[si].setAttribute("visibility", "visible");
    });

    tooltip.replaceChildren();
    const timeEl = document.createElement("div");
    timeEl.className = "tooltip-time";
    timeEl.textContent = fmtClock(pt.ts);
    tooltip.appendChild(timeEl);

    for (const s of series) {
      const row = document.createElement("div");
      row.className = "tooltip-row";
      const left = document.createElement("span");
      left.className = "tooltip-key-wrap";
      const lineKey = document.createElement("span");
      lineKey.className = "legend-key";
      lineKey.style.background = s.color;
      const lbl = document.createElement("span");
      lbl.textContent = s.label;
      left.append(lineKey, lbl);

      const val = document.createElement("span");
      val.className = "tooltip-val";
      val.textContent = `${formatValue(s.accessor(pt))}${unitSuffix}`;

      row.append(left, val);
      tooltip.appendChild(row);
    }

    tooltip.classList.remove("hidden");
    const tipW = tooltip.offsetWidth || 130;
    const placeLeft = x + 12 + tipW > width ? Math.max(4, x - tipW - 10) : x + 10;
    tooltip.style.left = `${placeLeft}px`;
    tooltip.style.top = "8px";
  }

  function hideTip() {
    crosshair.setAttribute("visibility", "hidden");
    hoverDots.forEach((d) => d.setAttribute("visibility", "hidden"));
    tooltip.classList.add("hidden");
  }

  svg.addEventListener("pointermove", (ev) => {
    const rect = svg.getBoundingClientRect();
    const relX = ev.clientX - rect.left;
    const clamped = Math.max(pad.left, Math.min(width - pad.right, relX));
    const idx = n === 1 ? 0 : Math.round(((clamped - pad.left) / plotW) * (n - 1));
    showAt(idx);
  });

  svg.addEventListener("pointerleave", hideTip);
  svg.addEventListener("focus", () => showAt(activeIdx));
  svg.addEventListener("blur", hideTip);
  svg.addEventListener("keydown", (ev) => {
    if (ev.key === "ArrowLeft") {
      ev.preventDefault();
      showAt(activeIdx - 1);
    } else if (ev.key === "ArrowRight") {
      ev.preventDefault();
      showAt(activeIdx + 1);
    }
  });
}
