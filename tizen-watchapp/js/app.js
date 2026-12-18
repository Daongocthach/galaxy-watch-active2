(function () {
  var STORAGE_KEY = "gw2_companion_host";
  var DEFAULT_PORT = 8765;

  var mapImg = document.getElementById("mapImg");
  var placeholder = document.getElementById("placeholder");
  var statusText = document.getElementById("statusText");
  var ipHint = document.getElementById("ipHint");
  var clockText = document.getElementById("clockText");
  var routeSummary = document.getElementById("routeSummary");
  var turnBox = document.getElementById("turnBox");
  var turnText = document.getElementById("turnText");
  var streetText = document.getElementById("streetText");

  var ipModal = document.getElementById("ipModal");
  var ipInput = document.getElementById("ipInput");

  var host = localStorage.getItem(STORAGE_KEY) || "192.168.1.100";
  var lastSeq = -1;
  var pollTimer = null;
  var inFlight = false;

  function baseUrl() {
    if (host.indexOf(":") !== -1) return "http://" + host;
    return "http://" + host + ":" + DEFAULT_PORT;
  }

  function updateClock() {
    var d = new Date();
    var hh = String(d.getHours()).padStart(2, "0");
    var mm = String(d.getMinutes()).padStart(2, "0");
    clockText.textContent = hh + ":" + mm;
  }

  function keepScreenOn() {
    try {
      if (window.tizen && tizen.power) {
        tizen.power.request("SCREEN", "SCREEN_NORMAL");
      }
    } catch (e) {}
  }

  function sendCommand(cmd) {
    var xhr = new XMLHttpRequest();
    xhr.open("POST", baseUrl() + "/cmd", true);
    xhr.setRequestHeader("Content-Type", "application/json");
    xhr.timeout = 2000;
    xhr.send(JSON.stringify({ cmd: cmd }));
  }

  function pollState() {
    if (inFlight) return;
    inFlight = true;
    ipHint.textContent = baseUrl();

    var xhr = new XMLHttpRequest();
    xhr.open("GET", baseUrl() + "/state?t=" + Date.now(), true);
    xhr.timeout = 2500;
    xhr.onreadystatechange = function () {
      if (xhr.readyState !== 4) return;
      inFlight = false;
      if (xhr.status === 200) {
        try {
          var data = JSON.parse(xhr.responseText);
          if (data.seq !== undefined && data.seq !== lastSeq) {
            lastSeq = data.seq;
            mapImg.onload = function () {
              mapImg.classList.remove("hidden");
              placeholder.classList.add("hidden");
            };
            mapImg.src = baseUrl() + "/frame?seq=" + data.seq;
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
            turnBox.classList.remove("hidden");
          } else {
            turnBox.classList.add("hidden");
          }
          statusText.textContent = "Đã kết nối, chờ khung hình...";
        } catch (e) {
          statusText.textContent = "Lỗi dữ liệu từ ĐT";
        }
      } else {
        statusText.textContent = "Chưa kết nối (" + host + ")";
      }
    };
    xhr.ontimeout = function () {
      inFlight = false;
      statusText.textContent = "Hết thời gian chờ ĐT";
    };
    xhr.onerror = function () {
      inFlight = false;
      statusText.textContent = "Không tới được " + host;
    };
    xhr.send();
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
    }
    closeIpModal();
    pollState();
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
  pollState();
  pollTimer = setInterval(pollState, 1200);
})();
