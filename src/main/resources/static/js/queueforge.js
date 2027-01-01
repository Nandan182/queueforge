(function () {
  "use strict";

  // Theme toggle (dark default, persisted in localStorage)
  function updateThemeButtons(theme) {
    document.querySelectorAll("[data-theme-toggle]").forEach(function (btn) {
      var next = theme === "dark" ? "light" : "dark";
      btn.setAttribute("aria-label", "Switch to " + next + " theme");
      btn.setAttribute("data-current-theme", theme);
      var label = btn.querySelector(".theme-label");
      if (label) {
        label.textContent = theme === "dark" ? "Light" : "Dark";
      }
    });
  }

  var initial = document.documentElement.getAttribute("data-theme") || "dark";
  updateThemeButtons(initial);

  document.addEventListener("click", function (evt) {
    var toggle = evt.target.closest("[data-theme-toggle]");
    if (toggle) {
      var current = document.documentElement.getAttribute("data-theme") === "light" ? "light" : "dark";
      var next = current === "dark" ? "light" : "dark";
      document.documentElement.setAttribute("data-theme", next);
      try {
        localStorage.setItem("qf-theme", next);
      } catch (e) {
        // Storage unavailable
      }
      updateThemeButtons(next);
      return;
    }

    var menuBtn = evt.target.closest("[data-nav-toggle]");
    if (menuBtn) {
      var nav = document.getElementById(menuBtn.getAttribute("aria-controls"));
      if (nav) {
        var expanded = menuBtn.getAttribute("aria-expanded") === "true";
        menuBtn.setAttribute("aria-expanded", String(!expanded));
        nav.classList.toggle("is-open", !expanded);
      }
      return;
    }

    var copyBtn = evt.target.closest("[data-copy-target]");
    if (copyBtn) {
      var targetEl = document.getElementById(copyBtn.getAttribute("data-copy-target"));
      if (targetEl && navigator.clipboard) {
        var text = targetEl.textContent || targetEl.value || "";
        navigator.clipboard.writeText(text.trim()).then(function () {
          var prev = copyBtn.textContent;
          copyBtn.textContent = "Copied";
          setTimeout(function () {
            copyBtn.textContent = prev;
          }, 1600);
        }).catch(function () {});
      }
    }
  });

  // DLQ select-all checkbox
  var selectAll = document.getElementById("dlq-select-all");
  if (selectAll) {
    selectAll.addEventListener("change", function () {
      document.querySelectorAll(".dlq-row-check:not(:disabled)").forEach(function (cb) {
        cb.checked = selectAll.checked;
      });
    });
  }

  // Admin dashboard live refresh (safe DOM APIs only; never innerHTML with dynamic data)
  var dashRoot = document.getElementById("admin-dashboard-root");
  if (dashRoot) {
    var statusEl = document.getElementById("live-refresh-status");
    var refreshBtn = document.getElementById("manual-refresh-btn");

    function setText(id, val) {
      var el = document.getElementById(id);
      if (el) el.textContent = String(val);
    }

    function setRect(id, x, w) {
      var el = document.getElementById(id);
      if (!el) return;
      el.setAttribute("x", String(x));
      el.setAttribute("width", String(w));
    }

    function createBadge(text, cls) {
      var span = document.createElement("span");
      span.className = "badge " + cls;
      span.textContent = text;
      return span;
    }

    function circuitBadgeClass(state) {
      if (state === "CLOSED") return "badge-ok";
      if (state === "HALF_OPEN") return "badge-info";
      return "badge-danger";
    }

    function updateStatusChart(data) {
      var empty = document.getElementById("status-chart-empty");
      var content = document.getElementById("status-chart-content");
      var total = (data.delivered_count || 0) + (data.in_flight_count || 0)
        + (data.pending_count || 0) + (data.dead_letter_count || 0);
      setText("chart-total-label", total + " total deliveries");
      if (!empty || !content) return;
      if (total === 0) {
        empty.hidden = false;
        content.hidden = true;
        return;
      }
      empty.hidden = true;
      content.hidden = false;

      var wDel = (data.delivered_count * 600) / total;
      var wInf = (data.in_flight_count * 600) / total;
      var wPen = (data.pending_count * 600) / total;
      var wDlq = (data.dead_letter_count * 600) / total;

      setRect("bar-delivered", 0, wDel);
      setRect("bar-in-flight", wDel, wInf);
      setRect("bar-pending", wDel + wInf, wPen);
      setRect("bar-dead-letter", wDel + wInf + wPen, wDlq);

      setText("chart-delivered-val", data.delivered_count + " (" + Math.round((data.delivered_count * 100) / total) + "%)");
      setText("chart-in-flight-val", data.in_flight_count + " (" + Math.round((data.in_flight_count * 100) / total) + "%)");
      setText("chart-pending-val", data.pending_count + " (" + Math.round((data.pending_count * 100) / total) + "%)");
      setText("chart-dead-letter-val", data.dead_letter_count + " (" + Math.round((data.dead_letter_count * 100) / total) + "%)");
    }

    function renderLeases(leases) {
      var tbody = document.getElementById("active-leases-tbody");
      var empty = document.getElementById("active-leases-empty");
      var wrap = document.getElementById("active-leases-wrap");
      if (!tbody || !empty || !wrap) return;
      while (tbody.firstChild) tbody.removeChild(tbody.firstChild);
      if (!leases || leases.length === 0) {
        wrap.hidden = true;
        empty.hidden = false;
        return;
      }
      wrap.hidden = false;
      empty.hidden = true;
      leases.forEach(function (l) {
        var tr = document.createElement("tr");

        var tdEvent = document.createElement("td");
        var link = document.createElement("a");
        link.className = "mono link-accent text-xs";
        link.href = "/admin/deliveries/" + encodeURIComponent(l.delivery_id || "");
        link.textContent = l.event_type || "event";
        tdEvent.appendChild(link);
        tr.appendChild(tdEvent);

        var tdKey = document.createElement("td");
        tdKey.className = "text-xs";
        tdKey.textContent = l.api_key_name || "";
        tr.appendChild(tdKey);

        var tdWorker = document.createElement("td");
        tdWorker.className = "mono text-xs break-all";
        tdWorker.textContent = l.worker_id || "—";
        tr.appendChild(tdWorker);

        var tdAttempt = document.createElement("td");
        tdAttempt.className = "mono text-xs";
        tdAttempt.textContent = (l.attempt_count || 0) + " / " + (l.max_attempts || 5);
        tr.appendChild(tdAttempt);

        tbody.appendChild(tr);
      });
    }

    function renderRecentActivity(items) {
      var tbody = document.getElementById("recent-activity-tbody");
      var empty = document.getElementById("recent-activity-empty");
      var wrap = document.getElementById("recent-activity-wrap");
      if (!tbody || !empty || !wrap) return;
      while (tbody.firstChild) tbody.removeChild(tbody.firstChild);
      if (!items || items.length === 0) {
        wrap.hidden = true;
        empty.hidden = false;
        return;
      }
      wrap.hidden = false;
      empty.hidden = true;
      items.forEach(function (act) {
        var tr = document.createElement("tr");

        var tdEvent = document.createElement("td");
        var link = document.createElement("a");
        link.className = "mono link-accent text-xs";
        link.href = "/admin/deliveries/" + encodeURIComponent(act.delivery_id || "");
        link.textContent = act.event_type || "event";
        var sub = document.createElement("div");
        sub.className = "mono faint text-xs";
        sub.textContent = "try #" + (act.attempt_number || 1);
        tdEvent.appendChild(link);
        tdEvent.appendChild(sub);
        tr.appendChild(tdEvent);

        var tdKey = document.createElement("td");
        tdKey.className = "text-xs";
        tdKey.textContent = act.api_key_name || "";
        tr.appendChild(tdKey);

        var tdResult = document.createElement("td");
        if (act.http_status != null && act.http_status >= 200 && act.http_status < 300) {
          tdResult.appendChild(createBadge("HTTP " + act.http_status, "badge-ok"));
        } else if (act.http_status != null) {
          tdResult.appendChild(createBadge("HTTP " + act.http_status, "badge-danger"));
        } else {
          tdResult.appendChild(createBadge("TIMEOUT / ERR", "badge-danger"));
        }
        tr.appendChild(tdResult);

        var tdLat = document.createElement("td");
        tdLat.className = "mono text-xs muted";
        tdLat.textContent = act.latency_ms != null ? act.latency_ms + " ms" : "—";
        tr.appendChild(tdLat);

        tbody.appendChild(tr);
      });
    }

    function renderCircuits(endpoints) {
      var tbody = document.getElementById("circuit-states-tbody");
      var empty = document.getElementById("circuit-states-empty");
      var wrap = document.getElementById("circuit-states-wrap");
      if (!tbody || !empty || !wrap) return;
      while (tbody.firstChild) tbody.removeChild(tbody.firstChild);
      if (!endpoints || endpoints.length === 0) {
        wrap.hidden = true;
        empty.hidden = false;
        return;
      }
      wrap.hidden = false;
      empty.hidden = true;
      endpoints.forEach(function (ep) {
        var tr = document.createElement("tr");

        var tdKey = document.createElement("td");
        var keyName = document.createElement("div");
        keyName.className = "font-medium";
        keyName.textContent = ep.api_key_name || "";
        var keyPref = document.createElement("div");
        keyPref.className = "mono text-xs muted";
        keyPref.textContent = ep.api_key_prefix || "";
        tdKey.appendChild(keyName);
        tdKey.appendChild(keyPref);
        tr.appendChild(tdKey);

        var tdUrl = document.createElement("td");
        tdUrl.className = "mono text-xs break-all";
        tdUrl.textContent = ep.url || "";
        tr.appendChild(tdUrl);

        var tdState = document.createElement("td");
        if (!ep.active) {
          tdState.appendChild(createBadge("INACTIVE", "badge-muted"));
        } else {
          tdState.appendChild(createBadge(ep.circuit_state || "CLOSED", circuitBadgeClass(ep.circuit_state)));
        }
        tr.appendChild(tdState);

        var tdFail = document.createElement("td");
        tdFail.className = "mono";
        tdFail.textContent = String(ep.consecutive_failures || 0);
        tr.appendChild(tdFail);

        var tdDef = document.createElement("td");
        tdDef.className = "mono";
        tdDef.textContent = String(ep.circuit_deferrals || 0);
        tr.appendChild(tdDef);

        tbody.appendChild(tr);
      });
    }

    function refreshSummary() {
      if (statusEl) statusEl.textContent = "Refreshing...";
      fetch("/admin/api/summary", { credentials: "same-origin", headers: { "Accept": "application/json" } })
        .then(function (resp) {
          if (!resp.ok) throw new Error("HTTP " + resp.status);
          return resp.json();
        })
        .then(function (data) {
          setText("stat-pending", data.pending_count);
          setText("stat-in-flight", data.in_flight_count);
          setText("stat-delivered", data.delivered_count);
          setText("stat-dead-letter", data.dead_letter_count);
          setText("stat-closed", data.closed_circuits);
          setText("stat-open", data.open_circuits);
          setText("stat-half-open", data.half_open_circuits);
          setText("stat-deferrals", data.total_deferrals);
          updateStatusChart(data);
          renderLeases(data.active_leases);
          renderRecentActivity(data.recent_activity);
          renderCircuits(data.endpoints);
          if (statusEl) {
            statusEl.textContent = "Live · Updated " + new Date().toLocaleTimeString();
          }
        })
        .catch(function () {
          if (statusEl) statusEl.textContent = "Live update paused (retrying)";
        });
    }

    if (refreshBtn) {
      refreshBtn.addEventListener("click", refreshSummary);
    }
    setInterval(refreshSummary, 3000);
  }
})();
