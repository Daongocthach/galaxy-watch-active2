(function () {
  var STORAGE_KEY = "gw2_companion_host";
  var DEFAULT_PORT = 8765;

  var mapImg = document.getElementById("mapImg");
  var placeholder = document.getElementById("placeholder");
  var statusText = document.getElementById("statusText");
  var ipHint = document.getElementById("ipHint");
  var clockText = document.getElementById("clockText");
  var speedText = document.getElementById("speedText");
  var limitSign = document.getElementById("limitSign");
  var limitNum = document.getElementById("limitNum");
  var routeSummary = document.getElementById("routeSummary");
  var turnBox = document.getElementById("turnBox");
  var turnText = document.getElementById("turnText");
  var streetText = document.getElementById("streetText");

  var ipModal = document.getElementById("ipModal");
  var ipInput = document.getElementById("ipInput");

  var isHosted = window.location && (window.location.protocol === "http:" || window.location.protocol === "https:");
  var host = isHosted ? window.location.host : (localStorage.getItem(STORAGE_KEY) || "192.168.1.100");
  var lastSeq = -1;        // seq của /state (ảnh hoặc chỉ dẫn)
  var lastFrameSeq = -1;   // seq của ảnh đang hiển thị
  var pollTimer = null;
  var inFlight = false;
  var failCount = 0;
  var pendingImg = null;
  // Long-poll: điện thoại giữ request tới khi có khung mới (tối đa ~8s) => không poll liên tục.
  var LONG_POLL_TIMEOUT = 11000;

  if (isHosted) {
    var btnCfg = document.getElementById("btnConfig");
    var btnIpSm = document.getElementById("btnIpSmall");
    if (btnCfg) btnCfg.classList.add("hidden");
    if (btnIpSm) btnIpSm.classList.add("hidden");
  }

  function baseUrl() {
    if (isHosted) return window.location.origin;
    if (host.indexOf(":") !== -1) return "http://" + host;
    return "http://" + host + ":" + DEFAULT_PORT;
  }

  function updateClock() {
    var d = new Date();
    var h = d.getHours(), m = d.getMinutes();
    var hh = (h < 10 ? "0" : "") + h;
    var mm = (m < 10 ? "0" : "") + m;
    clockText.textContent = hh + ":" + mm;
  }

  // ---- Giữ màn hình luôn sáng ----
  // 1) App .wgt: tizen.power. 2) Trình duyệt mới: Screen Wake Lock API.
  // 3) Trình duyệt cũ trên đồng hồ: phát lặp một video đen rất nhỏ (2,6KB) — trình duyệt
  //    không cho màn hình tắt khi đang phát video. Cần 1 lần chạm nếu autoplay bị chặn.
  var wakeLock = null;
  var keepVideo = null;
  var awakeOk = false;
  var awakeHint = document.getElementById("awakeHint");

  function setAwake(ok) {
    awakeOk = ok;
    if (awakeHint) awakeHint.classList.toggle("hidden", ok);
  }

  function playKeepVideo() {
    if (!keepVideo) {
      keepVideo = document.createElement("video");
      keepVideo.setAttribute("muted", "");
      keepVideo.setAttribute("playsinline", "");
      keepVideo.setAttribute("loop", "");
      keepVideo.muted = true;
      keepVideo.loop = true;
      keepVideo.className = "keep-video";
      keepVideo.src = "media/keepawake.mp4?v=1";
      keepVideo.addEventListener("ended", function () {
        keepVideo.currentTime = 0;
        keepVideo.play();
      });
      document.body.appendChild(keepVideo);
    }
    try {
      var p = keepVideo.play();
      if (p && p.then) {
        p.then(function () { setAwake(true); }, function () { setAwake(false); });
      } else {
        setAwake(!keepVideo.paused);
      }
    } catch (e) {
      setAwake(false);
    }
  }

  function keepScreenOn() {
    try {
      if (window.tizen && tizen.power) {
        tizen.power.request("SCREEN", "SCREEN_NORMAL");
        setAwake(true);
        return;
      }
    } catch (e) {}
    if (navigator.wakeLock && navigator.wakeLock.request) {
      if (wakeLock) return;
      navigator.wakeLock.request("screen").then(function (lock) {
        wakeLock = lock;
        setAwake(true);
        lock.addEventListener("release", function () { wakeLock = null; });
      }, function () {
        playKeepVideo();
      });
      return;
    }
    playKeepVideo();
  }

  // Chạm bất kỳ đâu => thử lại (autoplay video cần thao tác người dùng).
  document.addEventListener("click", function () {
    if (!awakeOk) keepScreenOn();
  }, true);
  document.addEventListener("touchend", function () {
    if (!awakeOk) keepScreenOn();
  }, true);

  function sendCommand(cmd) {
    var xhr = new XMLHttpRequest();
    xhr.open("POST", baseUrl() + "/cmd", true);
    xhr.setRequestHeader("Content-Type", "application/json");
    xhr.timeout = 2000;
    xhr.send(JSON.stringify({ cmd: cmd }));
  }

  function scheduleNext(delayMs) {
    if (pollTimer) clearTimeout(pollTimer);
    pollTimer = setTimeout(pollState, delayMs);
  }

  // Tải ảnh ngầm rồi mới hoán đổi => không nháy trắng; bỏ ảnh cũ nếu đã có ảnh mới hơn.
  function loadFrame(frameSeq) {
    if (frameSeq === lastFrameSeq) return;
    lastFrameSeq = frameSeq;
    var url = baseUrl() + "/frame?seq=" + frameSeq;
    var img = new Image();
    pendingImg = img;
    img.onload = function () {
      if (pendingImg !== img) return;
      pendingImg = null;
      mapImg.src = url;
      mapImg.classList.remove("hidden");
      placeholder.classList.add("hidden");
    };
    img.onerror = function () {
      if (pendingImg === img) {
        pendingImg = null;
        lastFrameSeq = -1;
      }
    };
    img.src = url;
  }

  // ================= Bản đồ mượt (kiểu Google Maps Navigation) =================
  // Điện thoại gửi: ảnh nền lớn hướng Bắc (canvas: z, ox, oy, size) + vị trí (pose: z, x, y, b)
  // theo pixel toàn cục. Đồng hồ tự trượt + xoay lớp bản đồ bằng GPU ở ~60fps, nội suy
  // tuyến tính giữa các mẫu vị trí => chuyển động liền mạch thay vì nhảy từng khung.
  var mapLayer = document.getElementById("mapLayer");
  var userArrow = document.getElementById("userArrow");
  var ANCHOR_X = 180, ANCHOR_Y = 223;          // mũi tên ở ~62% chiều cao, nhìn xa phía trước
  var base = null;                             // {z, x, y}: gốc toạ độ cục bộ (tránh số quá lớn)
  var cur = null;                              // vị trí đang hiển thị {x, y, b}
  var animFrom = null, animTo = null, animStart = 0, animDur = 1000;
  var lastPoseAt = 0, lastPoseKey = "";
  var rafId = null;
  var curCanvasSeq = -1, pendingCanvas = null;
  var raf = window.requestAnimationFrame || window.webkitRequestAnimationFrame ||
    function (cb) { return setTimeout(cb, 33); };

  function setTransform(el, t) {
    el.style.webkitTransform = t;
    el.style.transform = t;
  }

  function applyView() {
    if (!cur) return;
    setTransform(mapLayer,
      "translate3d(" + ANCHOR_X + "px," + ANCHOR_Y + "px,0) rotate(" + (-cur.b).toFixed(2) + "deg) " +
      "translate3d(" + (-cur.x).toFixed(2) + "px," + (-cur.y).toFixed(2) + "px,0)");
  }

  function tick() {
    rafId = null;
    if (!animTo) return;
    var t = (Date.now() - animStart) / animDur;
    if (t >= 1) t = 1;
    cur.x = animFrom.x + (animTo.x - animFrom.x) * t;
    cur.y = animFrom.y + (animTo.y - animFrom.y) * t;
    cur.b = animFrom.b + (animTo.b - animFrom.b) * t;
    applyView();
    if (t < 1) rafId = raf(tick);
    else animFrom = animTo = null;
  }

  // Đặt lại vị trí/kích thước các ảnh nền theo gốc toạ độ hiện tại (dùng khi đổi zoom).
  function layoutCanvases() {
    var imgs = mapLayer.getElementsByTagName("img");
    for (var i = 0; i < imgs.length; i++) {
      var m = imgs[i]._m;
      var f = Math.pow(2, base.z - m.z);
      imgs[i].style.left = (m.ox * f - base.x) + "px";
      imgs[i].style.top = (m.oy * f - base.y) + "px";
      imgs[i].style.width = imgs[i].style.height = (m.size * f) + "px";
    }
  }

  function onPose(p) {
    var key = p.z + ":" + p.x + ":" + p.y + ":" + p.b;
    if (key === lastPoseKey) return;
    lastPoseKey = key;
    var now = Date.now();
    if (!base || base.z !== p.z) {
      var old = base;
      base = { z: p.z, x: Math.round(p.x), y: Math.round(p.y) };
      layoutCanvases();
      if (old) cur = null; // đổi zoom: nhảy thẳng tới vị trí mới
    }
    var target = { x: p.x - base.x, y: p.y - base.y, b: p.b };
    mapLayer.classList.remove("hidden");
    userArrow.classList.remove("hidden");
    if (!cur) {
      cur = { x: target.x, y: target.y, b: target.b };
      animFrom = animTo = null;
      lastPoseAt = now;
      applyView();
      return;
    }
    // Xoay theo đường ngắn nhất (359° -> 1° chỉ quay 2°).
    var db = ((target.b - cur.b) % 360 + 540) % 360 - 180;
    target.b = cur.b + db;
    var dx = target.x - cur.x, dy = target.y - cur.y;
    var interval = now - lastPoseAt;
    lastPoseAt = now;
    if (dx * dx + dy * dy > 400 * 400) {
      // Dịch chuyển quá xa (đổi vị trí, hết mô phỏng): nhảy thẳng.
      cur = target;
      animFrom = animTo = null;
      applyView();
      return;
    }
    // Thời gian nội suy = khoảng cách giữa 2 mẫu => tới đích đúng lúc mẫu tiếp theo về.
    animDur = Math.max(250, Math.min(2000, interval * 1.05));
    animFrom = { x: cur.x, y: cur.y, b: cur.b };
    animTo = target;
    animStart = now;
    if (!rafId) rafId = raf(tick);
  }

  function onCanvas(c) {
    if (!base || c.seq === curCanvasSeq || (pendingCanvas && pendingCanvas.seq === c.seq)) return;
    var img = new Image();
    var meta = { seq: c.seq, z: c.z, ox: c.ox, oy: c.oy, size: c.size };
    pendingCanvas = meta;
    img.onload = function () {
      if (pendingCanvas !== meta) return;
      pendingCanvas = null;
      curCanvasSeq = meta.seq;
      img._m = meta;
      img.className = "canvas-img";
      var f = Math.pow(2, base.z - meta.z);
      img.style.left = (meta.ox * f - base.x) + "px";
      img.style.top = (meta.oy * f - base.y) + "px";
      img.style.width = img.style.height = (meta.size * f) + "px";
      mapLayer.appendChild(img);
      // Giữ ảnh cũ thêm 1 nhịp để không nháy, sau đó xoá (chỉ giữ tối đa 2 ảnh).
      setTimeout(function () {
        var imgs = mapLayer.getElementsByTagName("img");
        while (imgs.length > 1 && imgs[0] !== img) mapLayer.removeChild(imgs[0]);
      }, 120);
      mapImg.classList.add("hidden");
      placeholder.classList.add("hidden");
    };
    img.onerror = function () {
      if (pendingCanvas === meta) pendingCanvas = null;
    };
    img.src = baseUrl() + "/canvas?seq=" + c.seq;
  }

  function pollState() {
    pollTimer = null;
    if (inFlight || document.hidden) return;
    inFlight = true;
    ipHint.textContent = baseUrl();

    var xhr = new XMLHttpRequest();
    var since = lastSeq >= 0 ? "&since=" + lastSeq : "";
    xhr.open("GET", baseUrl() + "/state?t=" + Date.now() + since, true);
    xhr.timeout = LONG_POLL_TIMEOUT;
    xhr.onreadystatechange = function () {
      if (xhr.readyState !== 4) return;
      if (!inFlight) return; // đã xử lý bởi ontimeout
      inFlight = false;
      if (xhr.status === 200) {
        failCount = 0;
        try {
          var data = JSON.parse(xhr.responseText);
          if (data.seq !== undefined) lastSeq = data.seq;
          if (data.pose && data.canvas) {
            // Chế độ mượt: tự trượt/xoay ảnh nền theo vị trí.
            onPose(data.pose);
            onCanvas(data.canvas);
          } else if (data.hasFrame) {
            loadFrame(data.frameSeq !== undefined ? data.frameSeq : data.seq);
          }
          if (data.speedKmh !== undefined) {
            var sp = data.speedKmh || 0;
            speedText.textContent = sp + " km/h";
            speedText.classList.toggle("alert", !!data.isOverspeed);
            speedText.classList.remove("hidden");
          } else {
            speedText.classList.add("hidden");
          }
          // Biển giới hạn tốc độ: CHỈ hiện khi đoạn đường có biển thật (OSM maxspeed).
          var lim = data.speedLimitKmh || 0;
          if (lim > 0) {
            limitNum.textContent = lim;
            limitSign.classList.toggle("over", !!data.isOverspeed);
            limitSign.classList.toggle("three", lim >= 100);
            limitSign.classList.remove("hidden");
          } else {
            limitSign.classList.add("hidden");
          }
          if (data.totalDistText || data.totalDurText) {
            routeSummary.textContent = [data.totalDistText, data.totalDurText].filter(Boolean).join(" · ");
            routeSummary.classList.remove("hidden");
          } else {
            routeSummary.classList.add("hidden");
          }
          if (data.turnText || data.streetText) {
            turnText.textContent = data.turnText || "";
            streetText.textContent = data.streetText || "";
            if (data.isTurnUrgent) {
              turnText.classList.add("urgent");
            } else {
              turnText.classList.remove("urgent");
            }
            turnBox.classList.remove("hidden");
          } else {
            turnBox.classList.add("hidden");
          }
          statusText.textContent = data.hasFrame
            ? "Đang tải bản đồ..."
            : "Đã kết nối ĐT — bấm Gửi lên Watch";
        } catch (e) {
          statusText.textContent = "Lỗi dữ liệu từ ĐT";
        }
        scheduleNext(150);
      } else {
        onFail(xhr.status === 0 ? "Không tới được " + host : "Chưa kết nối (" + host + ")");
      }
    };
    xhr.ontimeout = function () {
      if (!inFlight) return;
      inFlight = false;
      onFail("Hết thời gian chờ ĐT");
    };
    xhr.send();
  }

  // Lỗi mạng: lùi dần 1s → 2s → 4s → tối đa 8s để đỡ tốn pin khi mất kết nối.
  function onFail(msg) {
    failCount++;
    lastSeq = -1;
    statusText.textContent = msg;
    if (failCount >= 3) {
      mapImg.classList.add("hidden");
      placeholder.classList.remove("hidden");
      lastFrameSeq = -1;
    }
    scheduleNext(Math.min(8000, 1000 * Math.pow(2, Math.min(failCount - 1, 3))));
  }

  function openIpModal() {
    ipInput.value = host;
    ipModal.classList.remove("hidden");
  }

  function closeIpModal() {
    ipModal.classList.add("hidden");
  }

  document.getElementById("btnConfig").addEventListener("click", openIpModal);
  document.getElementById("btnIpSmall").addEventListener("click", openIpModal);
  document.getElementById("btnCancelIp").addEventListener("click", closeIpModal);
  document.getElementById("btnSaveIp").addEventListener("click", function () {
    var val = (ipInput.value || "").trim();
    if (val) {
      host = val;
      localStorage.setItem(STORAGE_KEY, host);
      lastSeq = -1;
      lastFrameSeq = -1;
      failCount = 0;
    }
    closeIpModal();
    scheduleNext(0);
  });

  document.getElementById("btnZoomIn").addEventListener("click", function () {
    sendCommand("zoom_in");
  });
  document.getElementById("btnZoomOut").addEventListener("click", function () {
    sendCommand("zoom_out");
  });

  // Galaxy Watch Active 2 touch bezel rotary event
  document.addEventListener("rotarydetent", function (ev) {
    var dir = ev.detail && ev.detail.direction;
    if (dir === "CW") sendCommand("zoom_in");
    else if (dir === "CCW") sendCommand("zoom_out");
  });

  // Tizen hardware back key
  window.addEventListener("tizenhwkey", function (ev) {
    if (ev.keyName === "back") {
      if (!ipModal.classList.contains("hidden")) {
        closeIpModal();
      } else if (window.tizen && tizen.application) {
        try {
          tizen.application.getCurrentApplication().exit();
        } catch (e) {}
      }
    }
  });

  keepScreenOn();
  updateClock();
  setInterval(updateClock, 15000);
  // Màn hình tắt / chuyển tab: dừng poll; bật lại: lấy khung mới ngay.
  document.addEventListener("visibilitychange", function () {
    if (!document.hidden) {
      lastSeq = -1;
      keepScreenOn();
      updateClock();
      scheduleNext(0);
    }
  });

  pollState();
})();
