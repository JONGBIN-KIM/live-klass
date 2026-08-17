(() => {
  "use strict";

  const state = {
    courseId: null,
    timer: null,
    countdown: null,
    controller: null,
    requestTimeout: null,
    view: null,
    waiting: false,
    networkFailures: 0,
    lastQueue: null,
    enrollmentAllowed: false
  };

  const elements = {
    lookup: document.querySelector("#course-lookup"),
    courseId: document.querySelector("#course-id"),
    empty: document.querySelector("#lookup-empty"),
    waiting: document.querySelector("#waiting-view"),
    error: document.querySelector("#error-view"),
    errorTitle: document.querySelector("#error-title"),
    errorMessage: document.querySelector("#error-message"),
    retry: document.querySelector("#retry-button"),
    course: document.querySelector("#course-view"),
    queueOrbit: document.querySelector("#queue-number-orbit"),
    queueNumber: document.querySelector("#queue-number"),
    peopleAhead: document.querySelector("#people-ahead"),
    estimatedWait: document.querySelector("#estimated-wait"),
    progress: document.querySelector("#waiting-progress"),
    pollStatus: document.querySelector("#poll-status"),
    status: document.querySelector("#course-status"),
    title: document.querySelector("#course-title"),
    description: document.querySelector("#course-description"),
    descriptionLong: document.querySelector("#course-description-long"),
    period: document.querySelector("#course-period"),
    capacity: document.querySelector("#course-capacity"),
    price: document.querySelector("#course-price"),
    studentId: document.querySelector("#student-id"),
    enroll: document.querySelector("#enroll-button"),
    enrollmentResult: document.querySelector("#enrollment-result")
  };

  function show(view) {
    const changed = state.view !== view;
    state.view = view;
    elements.empty.hidden = view !== "empty";
    elements.waiting.hidden = view !== "waiting";
    elements.error.hidden = view !== "error";
    elements.course.hidden = view !== "course";
    if (changed) {
      const focusTarget = view === "waiting" ? document.querySelector("#waiting-title")
        : view === "error" ? elements.errorTitle
          : view === "course" ? elements.title : null;
      window.requestAnimationFrame(() => focusTarget?.focus({ preventScroll: true }));
    }
  }

  function stopPolling() {
    window.clearTimeout(state.timer);
    window.clearInterval(state.countdown);
    window.clearTimeout(state.requestTimeout);
    state.controller?.abort();
    state.timer = null;
    state.countdown = null;
    state.controller = null;
    state.requestTimeout = null;
    document.querySelector(".store-main").setAttribute("aria-busy", "false");
  }

  async function readBody(response) {
    try {
      return await response.json();
    } catch (_ignored) {
      return {};
    }
  }

  function retryDelay(response, body) {
    const header = Number(response.headers.get("Retry-After"));
    const requested = Number(body.retryAfterSeconds);
    const base = Number.isFinite(header) && header > 0 ? header
      : Number.isFinite(requested) && requested > 0 ? requested : 1;
    return Math.min(10, Math.max(1, base));
  }

  function renderWaiting(body) {
    state.waiting = true;
    state.lastQueue = body;
    show("waiting");
    elements.queueOrbit.textContent = `#${body.queueNumber}`;
    elements.queueNumber.textContent = `#${body.queueNumber}`;
    elements.peopleAhead.textContent = new Intl.NumberFormat("ko-KR").format(body.peopleAhead);
    elements.estimatedWait.textContent = `약 ${body.estimatedWaitSeconds}초`;
    const percent = Math.max(4, Math.min(95, (body.servingNumber / body.queueNumber) * 100));
    elements.progress.style.width = `${percent}%`;
  }

  function schedulePoll(seconds) {
    window.clearTimeout(state.timer);
    window.clearInterval(state.countdown);
    let remaining = seconds;
    const message = value => {
      if (value <= 0) return "입장 가능 여부를 확인하고 있습니다.";
      return state.lastQueue?.eligibilityReached
        ? `순번 도달 · ${value}초 뒤 입장 슬롯을 다시 확인합니다.`
        : `${value}초 뒤 입장 가능 여부를 다시 확인합니다.`;
    };
    elements.pollStatus.textContent = message(remaining);
    state.countdown = window.setInterval(() => {
      remaining -= 1;
      elements.pollStatus.textContent = message(remaining);
    }, 1000);
    const jitter = Math.floor(Math.random() * 300);
    state.timer = window.setTimeout(() => loadCourse({ polling: true }), seconds * 1000 + jitter);
  }

  function formatDate(value) {
    return new Intl.DateTimeFormat("ko-KR", {
      year: "numeric",
      month: "short",
      day: "numeric",
      hour: "2-digit",
      minute: "2-digit",
      timeZoneName: "short"
    }).format(new Date(value));
  }

  function formatPrice(price) {
    try {
      return new Intl.NumberFormat("ko-KR", {
        style: "currency",
        currency: price.currency,
        minimumFractionDigits: 2,
        maximumFractionDigits: 2
      }).format(Number(price.amount));
    } catch (_ignored) {
      return `${Number(price.amount).toFixed(2)} ${price.currency}`;
    }
  }

  function renderCourse(course) {
    state.waiting = false;
    state.networkFailures = 0;
    show("course");
    document.title = `${course.title} · LiveKlass`;
    elements.status.textContent = course.status;
    elements.title.textContent = course.title;
    elements.description.textContent = course.description;
    elements.descriptionLong.textContent = course.description;
    elements.period.textContent = `${formatDate(course.startsAt)} – ${formatDate(course.endsAt)}`;
    elements.capacity.textContent = `${new Intl.NumberFormat("ko-KR").format(course.remainingCount)} / ${new Intl.NumberFormat("ko-KR").format(course.capacity)}`;
    elements.price.textContent = formatPrice(course.price);
    state.enrollmentAllowed = course.enrollmentAvailability === "AVAILABLE";
    elements.enroll.disabled = !state.enrollmentAllowed;
    elements.enroll.textContent = course.enrollmentAvailability === "AVAILABLE"
      ? "수강 신청"
      : course.enrollmentAvailability === "SOLD_OUT"
        ? "품절"
        : "신청 마감";
    elements.enrollmentResult.textContent = "";
  }

  function renderError(message) {
    state.waiting = false;
    show("error");
    elements.errorMessage.textContent = message;
  }

  async function loadCourse({ polling = false } = {}) {
    if (!state.courseId) return;
    state.controller?.abort();
    const controller = new AbortController();
    state.controller = controller;
    let timedOut = false;
    const requestTimeout = window.setTimeout(() => {
      timedOut = true;
      controller.abort();
    }, 5000);
    state.requestTimeout = requestTimeout;
    document.querySelector(".store-main").setAttribute("aria-busy", "true");
    try {
      const response = await fetch(`/api/v1/classes/${encodeURIComponent(state.courseId)}`, {
        method: "GET",
        credentials: "same-origin",
        cache: "no-store",
        headers: { Accept: "application/json" },
        signal: controller.signal
      });
      const body = await readBody(response);
      if (response.status === 202 && body.status === "WAITING") {
        state.networkFailures = 0;
        renderWaiting(body);
        schedulePoll(retryDelay(response, body));
        return;
      }
      if (response.ok) {
        stopPolling();
        renderCourse(body);
        return;
      }
      if (polling && (response.status === 429 || response.status === 503)) {
        const delay = retryDelay(response, body);
        elements.pollStatus.textContent = "입장 확인 서버가 혼잡합니다. 안전하게 재시도합니다.";
        schedulePoll(delay);
        return;
      }
      stopPolling();
      renderError(body.detail || body.title || `상품 상세 요청이 실패했습니다. (HTTP ${response.status})`);
    } catch (error) {
      if (error.name === "AbortError" && !timedOut) return;
      if (polling || state.waiting) {
        state.networkFailures += 1;
        const delay = Math.min(10, 2 ** Math.min(state.networkFailures, 3));
        elements.pollStatus.textContent = "네트워크 연결을 복구하는 중입니다. 순번은 브라우저에 안전하게 보관됩니다.";
        schedulePoll(delay);
      } else {
        renderError(timedOut
          ? "응답 시간이 초과됐습니다. 잠시 뒤 다시 시도해 주세요."
          : "네트워크에 연결할 수 없습니다. 잠시 뒤 다시 시도해 주세요.");
      }
    } finally {
      window.clearTimeout(requestTimeout);
      if (state.controller === controller) {
        state.controller = null;
        state.requestTimeout = null;
        document.querySelector(".store-main").setAttribute("aria-busy", "false");
      }
    }
  }

  async function enroll() {
    const studentId = elements.studentId.value.trim();
    if (!/^[1-9][0-9]*$/.test(studentId)) {
      elements.enrollmentResult.textContent = "양의 정수 Student ID를 입력해 주세요.";
      elements.studentId.focus();
      return;
    }
    elements.enroll.disabled = true;
    elements.enrollmentResult.textContent = "좌석을 원자적으로 확인하고 있습니다.";
    try {
      const response = await fetch(`/api/v1/classes/${encodeURIComponent(state.courseId)}/enrollments`, {
        method: "POST",
        credentials: "same-origin",
        headers: { Accept: "application/json", "X-User-Id": studentId }
      });
      const body = await readBody(response);
      if (!response.ok) {
        elements.enrollmentResult.textContent = body.detail || `신청이 실패했습니다. (HTTP ${response.status})`;
        return;
      }
      elements.enrollmentResult.textContent = body.status === "PENDING"
        ? `신청 #${body.id} · 10분 안에 결제를 확정해 주세요.`
        : `신청 #${body.id} · 수강이 확정됐습니다.`;
    } catch (_error) {
      elements.enrollmentResult.textContent = "응답을 확인할 수 없습니다. 재시도하면 기존 신청이 조회됩니다.";
    } finally {
      elements.enroll.disabled = !state.enrollmentAllowed;
    }
  }

  function selectCourse(courseId) {
    if (!/^[1-9][0-9]*$/.test(courseId)) {
      renderError("Class ID는 양의 정수여야 합니다.");
      return;
    }
    stopPolling();
    state.courseId = courseId;
    state.waiting = false;
    state.networkFailures = 0;
    elements.courseId.value = courseId;
    history.replaceState(null, "", `/store/course.html?id=${encodeURIComponent(courseId)}`);
    elements.empty.hidden = true;
    elements.pollStatus.textContent = "상품 상세 진입을 확인하고 있습니다.";
    loadCourse();
  }

  elements.lookup.addEventListener("submit", event => {
    event.preventDefault();
    selectCourse(elements.courseId.value.trim());
  });
  elements.retry.addEventListener("click", () => loadCourse());
  elements.enroll.addEventListener("click", enroll);
  window.addEventListener("beforeunload", stopPolling);
  document.addEventListener("visibilitychange", () => {
    if (!state.waiting) return;
    if (document.hidden) {
      stopPolling();
      elements.pollStatus.textContent = "이 탭을 다시 열면 입장 가능 여부를 확인합니다.";
      return;
    }
    loadCourse({ polling: true });
  });

  const initialId = new URLSearchParams(location.search).get("id");
  if (initialId) selectCourse(initialId);
  else show("empty");
})();
