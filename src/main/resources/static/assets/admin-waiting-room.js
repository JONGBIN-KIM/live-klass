(() => {
  "use strict";

  const state = {
    operatorId: sessionStorage.getItem("liveklass.creatorId") || "",
    items: [],
    timer: null,
    loading: false,
    dialogItem: null,
    storeAvailable: true
  };

  const elements = {
    operatorForm: document.querySelector("#operator-form"),
    operatorId: document.querySelector("#operator-id"),
    announcement: document.querySelector("#announcement"),
    rows: document.querySelector("#course-rows"),
    refresh: document.querySelector("#refresh-button"),
    updated: document.querySelector("#last-updated"),
    active: document.querySelector("#metric-active"),
    health: document.querySelector("#metric-health"),
    waiting: document.querySelector("#metric-waiting"),
    serving: document.querySelector("#metric-serving"),
    capacity: document.querySelector("#metric-capacity"),
    dialog: document.querySelector("#control-dialog"),
    controlForm: document.querySelector("#control-form"),
    dialogCourse: document.querySelector("#dialog-course"),
    dialogHint: document.querySelector("#dialog-hint"),
    dialogCourseId: document.querySelector("#dialog-course-id"),
    admissionRate: document.querySelector("#admission-rate"),
    burstCapacity: document.querySelector("#burst-capacity"),
    reentryWindow: document.querySelector("#reentry-window"),
    ratePreview: document.querySelector("#rate-preview"),
    savePolicy: document.querySelector("#save-policy"),
    saveAutomatic: document.querySelector("#save-automatic")
  };

  const integer = new Intl.NumberFormat("ko-KR", { maximumFractionDigits: 0 });
  const decimal = new Intl.NumberFormat("ko-KR", { maximumFractionDigits: 2 });

  function node(tag, className, text) {
    const element = document.createElement(tag);
    if (className) element.className = className;
    if (text !== undefined) element.textContent = text;
    return element;
  }

  function announce(message, tone = "") {
    elements.announcement.textContent = message;
    elements.announcement.className = `announcement ${tone}`.trim();
    elements.announcement.hidden = !message;
  }

  function placeholder(message) {
    const row = node("tr", "placeholder-row");
    const cell = node("td", "", message);
    cell.colSpan = 6;
    row.append(cell);
    elements.rows.replaceChildren(row);
  }

  async function problem(response) {
    try {
      const body = await response.json();
      return body.detail || body.title || `HTTP ${response.status}`;
    } catch (_ignored) {
      return `HTTP ${response.status}`;
    }
  }

  async function request(path, options = {}) {
    const controller = new AbortController();
    const timeout = window.setTimeout(() => controller.abort(), 5000);
    try {
      const response = await fetch(path, {
        ...options,
        credentials: "same-origin",
        cache: "no-store",
        signal: controller.signal,
        headers: {
          Accept: "application/json",
          "X-User-Id": state.operatorId,
          ...(options.headers || {})
        }
      });
      if (!response.ok) throw new Error(await problem(response));
      return response.json();
    } finally {
      window.clearTimeout(timeout);
    }
  }

  function renderSummary(payload) {
    if (payload.summaryScope !== "CURRENT_PAGE") {
      throw new Error("지원하지 않는 운영 요약 범위입니다.");
    }
    const activeItems = payload.items.filter(item => item.mode === "ON");
    const total = field => activeItems.reduce((sum, item) => sum + Number(item[field] || 0), 0);
    elements.active.textContent = integer.format(payload.activeRoomCount);
    elements.waiting.textContent = integer.format(total("notYetEligibleCount"));
    elements.serving.textContent = integer.format(total("servingNumber"));
    elements.capacity.textContent = integer.format(total("admissionRatePerSecond"));

    if (!payload.featureEnabled) {
      elements.health.textContent = "기능 비활성 환경";
    } else if (payload.stale || !payload.storeAvailable) {
      elements.health.textContent = "Redis snapshot stale";
    } else {
      elements.health.textContent = "Redis snapshot healthy";
    }
    elements.updated.textContent = `관측 ${new Date(payload.observedAt).toLocaleTimeString("ko-KR")}`;
  }

  function renderRows(items) {
    if (!items.length) {
      placeholder("이 Creator ID로 생성한 상품이 없습니다.");
      return;
    }
    const fragment = document.createDocumentFragment();
    for (const item of items) {
      const known = item.stateKnown && item.mode !== "UNKNOWN";
      const row = node("tr");

      const courseCell = node("td");
      const course = node("div", "course-cell");
      const title = node("strong", "", item.title);
      const version = known
        ? `g${item.generation} · r${item.policyRevision}`
        : "상태 확인 불가";
      const id = node("small", "", `#${item.courseId} · ${item.courseStatus} · ${version}`);
      course.append(title, id);
      courseCell.append(course);

      const modeCell = node("td");
      const mode = node("div", "rate-cell");
      mode.append(
        node(
          "span",
          `mode-badge ${item.mode === "ON" ? "on" : item.mode === "UNKNOWN" ? "unknown" : ""}`,
          item.mode
        ),
        node("small", "", known
          ? `자동 ${item.automaticMode} · 수동 ${item.manualOverride}`
          : "결정 상태 확인 필요")
      );
      modeCell.append(mode);

      const waitingCell = node("td");
      waitingCell.append(
        node("span", "number-main", known ? integer.format(item.notYetEligibleCount) : "—"),
        node("span", "number-sub", known ? ` / ${integer.format(item.issuedNumber)}` : "")
      );

      const servingCell = node(
        "td",
        "number-main",
        known ? integer.format(item.servingNumber) : "—"
      );
      const rateCell = node("td");
      const rate = node("div", "rate-cell");
      rate.append(
        node("span", "number-main", known
          ? `${integer.format(item.admissionRatePerSecond)}명/s`
          : "—"),
        node("small", "", known
          ? `burst ${integer.format(item.burstCapacity)} · 재진입 ${item.reentryWindowSeconds}초`
          : "Redis 상태 확인 필요")
      );
      rateCell.append(rate);

      const actionCell = node("td");
      const button = node(
        "button",
        "manage-button",
        known && state.storeAvailable ? "정책 관리" : "안전 종료"
      );
      button.type = "button";
      button.addEventListener("click", () => openDialog(item));
      actionCell.append(button);

      row.append(courseCell, modeCell, waitingCell, servingCell, rateCell, actionCell);
      fragment.append(row);
    }
    elements.rows.replaceChildren(fragment);
  }

  function render(payload) {
    state.items = payload.items;
    state.storeAvailable = payload.storeAvailable;
    renderSummary(payload);
    renderRows(payload.items);
    if (!payload.storeAvailable) {
      announce("Redis 상태를 안전하게 확인할 수 없습니다. UNKNOWN 상품은 OFF로 추정하지 않으며 신규 ON 적용을 중단합니다.", "error");
    } else if (payload.stale) {
      announce("최근 Redis 동기화가 지연됐습니다. 숫자는 마지막 성공 스냅샷이며 0으로 대체하지 않습니다.");
    } else if (payload.items.some(item => !item.stateKnown)) {
      announce("일부 상품의 Redis 상태가 손상되어 격리됐습니다. 안전 종료로 OFF tombstone을 복구할 수 있습니다.", "error");
    } else if (payload.hasNext) {
      announce("상품이 100개를 초과해 최신 100개만 표시합니다. API는 cursor 기반 다음 페이지를 제공합니다.");
    } else {
      announce("");
    }
  }

  async function load({ quiet = false } = {}) {
    if (!state.operatorId || state.loading) return;
    state.loading = true;
    elements.refresh.classList.add("loading");
    if (!quiet) announce("운영 현황을 동기화하고 있습니다.");
    try {
      render(await request("/api/v1/admin/waiting-rooms?size=100"));
    } catch (error) {
      if (!quiet) placeholder("현황을 불러오지 못했습니다.");
      announce(error.name === "AbortError" ? "요청 시간이 초과됐습니다." : error.message, "error");
    } finally {
      state.loading = false;
      elements.refresh.classList.remove("loading");
    }
  }

  function scheduleRefresh() {
    window.clearInterval(state.timer);
    state.timer = window.setInterval(() => {
      if (!document.hidden) load({ quiet: true });
    }, 2000);
  }

  function openDialog(item) {
    state.dialogItem = item;
    elements.dialogCourseId.value = item.courseId;
    elements.dialogCourse.textContent = `${item.title} · #${item.courseId} · ${item.courseStatus}`;
    elements.admissionRate.value = item.admissionRatePerSecond ?? 20;
    elements.burstCapacity.value = item.burstCapacity ?? 20;
    elements.reentryWindow.value = item.reentryWindowSeconds ?? 30;
    const overrideMode = elements.controlForm.elements.namedItem("overrideMode");
    const automaticMode = elements.controlForm.elements.namedItem("automaticMode");
    const forcedOff = !state.storeAvailable || !item.stateKnown || item.mode === "UNKNOWN";
    for (const radio of overrideMode) {
      radio.checked = radio.value === (forcedOff ? "FORCE_OFF" : item.manualOverride);
      radio.disabled = forcedOff && radio.value !== "FORCE_OFF";
      if (item.courseStatus !== "OPEN" && radio.value === "FORCE_ON") radio.disabled = true;
      if (item.courseStatus !== "OPEN" && radio.value === "AUTO" && item.automaticMode === "ON") {
        radio.disabled = true;
      }
    }
    for (const radio of automaticMode) {
      radio.checked = radio.value === (item.automaticMode ?? "OFF");
      radio.disabled = forcedOff || (radio.value === "ON" && item.courseStatus !== "OPEN");
    }
    elements.saveAutomatic.disabled = forcedOff;
    elements.admissionRate.disabled = forcedOff;
    elements.burstCapacity.disabled = forcedOff;
    elements.reentryWindow.disabled = forcedOff;
    elements.dialogHint.hidden = !forcedOff && item.courseStatus === "OPEN";
    elements.dialogHint.textContent = forcedOff
      ? "Redis 상태를 신뢰할 수 없어 FORCE OFF만 허용합니다. 적용하면 안전한 OFF 상태를 원자적으로 복구합니다."
      : "마감된 상품에는 대기실을 새로 적용할 수 없습니다.";
    syncDialogAvailability();
    updateRatePreview();
    elements.dialog.showModal();
    const focusTarget = elements.controlForm.querySelector('input[name="overrideMode"]:checked:not(:disabled)')
      || elements.controlForm.querySelector('input[name="overrideMode"]:not(:disabled)');
    focusTarget?.focus();
  }

  function syncDialogAvailability() {
    const selectedMode = elements.controlForm.elements.namedItem("overrideMode").value;
    const automaticMode = state.dialogItem?.automaticMode;
    const effectiveOn = selectedMode === "FORCE_ON"
      || (selectedMode === "AUTO" && automaticMode === "ON");
    const closedOn = state.dialogItem?.courseStatus !== "OPEN" && effectiveOn;
    elements.savePolicy.disabled = closedOn;
  }

  function updateRatePreview() {
    const admissionRate = Number(elements.admissionRate.value);
    const burstCapacity = Number(elements.burstCapacity.value);
    const reentryWindow = Number(elements.reentryWindow.value);
    elements.ratePreview.textContent = admissionRate > 0 && burstCapacity > 0 && reentryWindow > 0
      ? `${integer.format(admissionRate)}/s · ${integer.format(burstCapacity)} · ${integer.format(reentryWindow)}s`
      : "—";
  }

  async function savePolicy(event) {
    event.preventDefault();
    if (event.submitter?.value === "cancel") {
      elements.dialog.close();
      return;
    }
    const overrideMode = elements.controlForm.elements.namedItem("overrideMode").value;
    const classId = elements.dialogCourseId.value;
    if (overrideMode !== "FORCE_OFF" && !state.storeAvailable) {
      announce("Redis 상태가 복구되기 전에는 대기실을 ON으로 전환할 수 없습니다.", "error");
      return;
    }
    elements.savePolicy.disabled = true;
    try {
      await request(`/api/v1/admin/waiting-rooms/${encodeURIComponent(classId)}`, {
        method: "PUT",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          overrideMode,
          admissionRatePerSecond: Number(elements.admissionRate.value),
          burstCapacity: Number(elements.burstCapacity.value),
          reentryWindowSeconds: Number(elements.reentryWindow.value)
        })
      });
      elements.dialog.close();
      announce(`상품 #${classId} 수동 제어를 ${overrideMode}로 적용했습니다.`, "success");
      await load({ quiet: true });
    } catch (error) {
      announce(error.name === "AbortError" ? "정책 적용 시간이 초과됐습니다." : error.message, "error");
    } finally {
      syncDialogAvailability();
    }
  }

  async function saveAutomaticMode() {
    const classId = elements.dialogCourseId.value;
    const mode = elements.controlForm.elements.namedItem("automaticMode").value;
    elements.saveAutomatic.disabled = true;
    try {
      await request(`/api/v1/admin/waiting-rooms/${encodeURIComponent(classId)}/automatic-mode`, {
        method: "PUT",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ mode })
      });
      announce(`상품 #${classId} 자동 신호를 ${mode}으로 기록했습니다.`, "success");
      elements.dialog.close();
      await load({ quiet: true });
    } catch (error) {
      announce(error.name === "AbortError" ? "자동 신호 적용 시간이 초과됐습니다." : error.message, "error");
    } finally {
      elements.saveAutomatic.disabled = false;
    }
  }

  elements.operatorForm.addEventListener("submit", event => {
    event.preventDefault();
    if (!elements.operatorForm.reportValidity()) return;
    state.operatorId = elements.operatorId.value.trim();
    sessionStorage.setItem("liveklass.creatorId", state.operatorId);
    load();
    scheduleRefresh();
  });
  elements.refresh.addEventListener("click", () => load());
  elements.controlForm.addEventListener("submit", savePolicy);
  elements.admissionRate.addEventListener("input", updateRatePreview);
  elements.burstCapacity.addEventListener("input", updateRatePreview);
  elements.reentryWindow.addEventListener("input", updateRatePreview);
  elements.saveAutomatic.addEventListener("click", saveAutomaticMode);
  for (const radio of elements.controlForm.elements.namedItem("overrideMode")) {
    radio.addEventListener("change", syncDialogAvailability);
  }
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden && state.operatorId) load({ quiet: true });
  });

  elements.operatorId.value = state.operatorId;
  if (state.operatorId) {
    load();
    scheduleRefresh();
  }
})();
