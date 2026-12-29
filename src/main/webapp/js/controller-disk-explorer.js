(function () {
    "use strict";

    var root = document.getElementById("cde-root");
    if (!root) {
        return;
    }

    var baseUrl = root.getAttribute("data-base-url") || "/controller-disk-explorer";
    var PROTECTED_ROOTS = {
        jobs: true,
        workspace: true,
        tools: true,
        caches: true,
        plugins: true
    };
    var SVG_NS = "http://www.w3.org/2000/svg";

    var state = {
        canAdminister: false,
        diskSpace: { usableSpaceBytes: 0, totalPartitionBytes: 0 },
        snapshot: null,
        progress: { scanning: false, cancelled: false, filesScanned: 0, bytesScanned: 0, currentPath: "" },
        mode: "culprits", // "culprits" | "tree"
        currentPath: "",
        breadcrumbs: [],
        treeChildren: [],
        search: "",
        category: "ALL",
        minSizeBytes: 0,
        minAgeDays: 0,
        orphanedOnly: false,
        sortKey: "sizeBytes",
        sortDir: "desc",
        selectedPaths: {},
        deletedPaths: {},
        pendingDeleteItems: [],
        pendingModalAction: "delete",
        pendingLogRotateJob: null,
        pollTimer: null,
        wasScanning: false
    };

    var els = {
        readonlyBadge: document.getElementById("cde-readonly-badge"),
        btnScan: document.getElementById("cde-btn-scan"),
        scanIcon: document.getElementById("cde-scan-icon"),
        btnCancel: document.getElementById("cde-btn-cancel"),
        progressBanner: document.getElementById("cde-progress-banner"),
        progressLabel: document.getElementById("cde-progress-label"),
        progressStats: document.getElementById("cde-progress-stats"),
        progressPath: document.getElementById("cde-progress-path"),
        warnings: document.getElementById("cde-warnings"),
        kpiDisk: document.getElementById("cde-kpi-disk"),
        kpiDiskFill: document.getElementById("cde-kpi-disk-fill"),
        kpiDiskMeta: document.getElementById("cde-kpi-disk-meta"),
        kpiTotal: document.getElementById("cde-kpi-total"),
        kpiTotalMeta: document.getElementById("cde-kpi-total-meta"),
        kpiJobs: document.getElementById("cde-kpi-jobs"),
        kpiJobsMeta: document.getElementById("cde-kpi-jobs-meta"),
        kpiWorkspaces: document.getElementById("cde-kpi-workspaces"),
        kpiWorkspacesMeta: document.getElementById("cde-kpi-workspaces-meta"),
        kpiTools: document.getElementById("cde-kpi-tools"),
        kpiToolsMeta: document.getElementById("cde-kpi-tools-meta"),
        kpiCaches: document.getElementById("cde-kpi-caches"),
        kpiCachesMeta: document.getElementById("cde-kpi-caches-meta"),
        kpiOrphaned: document.getElementById("cde-kpi-orphaned"),
        kpiOrphanedMeta: document.getElementById("cde-kpi-orphaned-meta"),
        modeCulprits: document.getElementById("cde-mode-culprits"),
        modeTree: document.getElementById("cde-mode-tree"),
        search: document.getElementById("cde-search"),
        filterSize: document.getElementById("cde-filter-size"),
        filterAge: document.getElementById("cde-filter-age"),
        toggleOrphaned: document.getElementById("cde-toggle-orphaned"),
        btnBulkClean: document.getElementById("cde-btn-bulk-clean"),
        bulkLabel: document.getElementById("cde-bulk-label"),
        categoryPills: document.getElementById("cde-category-pills"),
        resultCount: document.getElementById("cde-result-count"),
        breadcrumbs: document.getElementById("cde-breadcrumbs"),
        selectAll: document.getElementById("cde-select-all"),
        tableBody: document.getElementById("cde-table-body"),
        emptyState: document.getElementById("cde-empty-state"),
        emptyTitle: document.getElementById("cde-empty-title"),
        emptyDesc: document.getElementById("cde-empty-desc"),
        modalBackdrop: document.getElementById("cde-modal-backdrop"),
        modalTitle: document.getElementById("cde-modal-title"),
        modalSummary: document.getElementById("cde-modal-summary"),
        modalWarning: document.getElementById("cde-modal-warning"),
        modalReclaim: document.getElementById("cde-modal-reclaim"),
        modalPaths: document.getElementById("cde-modal-paths"),
        modalCancel: document.getElementById("cde-modal-cancel"),
        modalConfirm: document.getElementById("cde-modal-confirm"),
        toastContainer: document.getElementById("cde-toast-container")
    };

    function buildPostHeaders(contentType) {
        var headers = { "Content-Type": contentType || "application/x-www-form-urlencoded; charset=UTF-8" };
        if (window.crumb && typeof window.crumb.wrap === "function") {
            return window.crumb.wrap(headers);
        }
        return headers;
    }

    function formatBytes(bytes) {
        var val = Number(bytes) || 0;
        if (val < 1024) {
            return val + " B";
        }
        var units = ["KB", "MB", "GB", "TB", "PB"];
        var idx = -1;
        do {
            val /= 1024;
            idx++;
        } while (val >= 1024 && idx < units.length - 1);
        return val.toFixed(val >= 100 ? 0 : val >= 10 ? 1 : 2) + " " + units[idx];
    }

    function formatNumber(num) {
        return (Number(num) || 0).toLocaleString();
    }

    function formatCount(num, singular, plural) {
        var n = Number(num) || 0;
        return formatNumber(n) + " " + (n === 1 ? singular : plural);
    }

    function formatDate(millis) {
        if (!millis || millis <= 0) {
            return "-";
        }
        return new Date(millis).toLocaleString();
    }

    function formatRelativeAge(millis) {
        if (!millis || millis <= 0) {
            return "";
        }
        var diffMs = Date.now() - millis;
        if (diffMs < 0) {
            return "just now";
        }
        var days = Math.floor(diffMs / 86400000);
        if (days > 0) {
            return days + "d ago";
        }
        var hours = Math.floor(diffMs / 3600000);
        if (hours > 0) {
            return hours + "h ago";
        }
        var mins = Math.floor(diffMs / 60000);
        return mins > 0 ? mins + "m ago" : "just now";
    }

    function createSvgIcon(kind) {
        var svg = document.createElementNS(SVG_NS, "svg");
        svg.setAttribute("width", "15");
        svg.setAttribute("height", "15");
        svg.setAttribute("viewBox", "0 0 24 24");
        svg.setAttribute("fill", "none");
        svg.setAttribute("stroke", "currentColor");
        svg.setAttribute("stroke-width", "2");
        svg.setAttribute("stroke-linecap", "round");
        svg.setAttribute("stroke-linejoin", "round");

        if (kind === "folder") {
            var p1 = document.createElementNS(SVG_NS, "path");
            p1.setAttribute("d", "M22 19a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h5l2 3h9a2 2 0 0 1 2 2z");
            svg.appendChild(p1);
        } else if (kind === "file") {
            var p2 = document.createElementNS(SVG_NS, "path");
            p2.setAttribute("d", "M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z");
            var poly = document.createElementNS(SVG_NS, "polyline");
            poly.setAttribute("points", "14 2 14 8 20 8");
            svg.appendChild(p2);
            svg.appendChild(poly);
        } else if (kind === "trash") {
            var pLine = document.createElementNS(SVG_NS, "polyline");
            pLine.setAttribute("points", "3 6 5 6 21 6");
            var pTrash = document.createElementNS(SVG_NS, "path");
            pTrash.setAttribute("d", "M19 6v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V6m3 0V4a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2");
            svg.appendChild(pLine);
            svg.appendChild(pTrash);
        } else if (kind === "chevron") {
            var cPoly = document.createElementNS(SVG_NS, "polyline");
            cPoly.setAttribute("points", "9 18 15 12 9 6");
            svg.appendChild(cPoly);
        }
        return svg;
    }

    function showToast(message, variant) {
        var toast = document.createElement("div");
        toast.className = "cde-toast" + (variant ? " cde-toast--" + variant : "");
        toast.textContent = message;
        els.toastContainer.appendChild(toast);
        window.setTimeout(function () {
            toast.remove();
        }, 4200);
    }

    function isDeletable(entry) {
        if (!state.canAdminister || !entry || !entry.path) {
            return false;
        }
        if (PROTECTED_ROOTS[entry.path] || entry.inUse) {
            return false;
        }
        return true;
    }

    function getDeleteDisabledReason(entry) {
        if (!state.canAdminister) {
            return "Requires Jenkins Administrator permission";
        }
        if (PROTECTED_ROOTS[entry.path]) {
            return "Top-level directory cannot be deleted";
        }
        if (entry.inUse) {
            return "Currently in use by an active build or job";
        }
        return "";
    }

    function fetchSnapshot() {
        return fetch(baseUrl + "/snapshot", { credentials: "same-origin" })
            .then(function (resp) {
                if (!resp.ok) {
                    throw new Error("HTTP " + resp.status);
                }
                return resp.json();
            })
            .then(function (data) {
                state.canAdminister = Boolean(data.canAdminister);
                state.diskSpace = data.diskSpace || { usableSpaceBytes: 0, totalPartitionBytes: 0 };
                state.snapshot = data.snapshot || null;
                state.progress = data.progress || state.progress;
                state.deletedPaths = {};
                state.selectedPaths = {};

                if (state.mode === "tree") {
                    if (state.currentPath) {
                        return fetchChildren(state.currentPath);
                    }
                    state.treeChildren = state.snapshot ? (state.snapshot.rootEntries || []) : [];
                    state.breadcrumbs = [];
                }
                renderAll();
                syncPolling();
            })
            .catch(function (err) {
                showToast("Failed to load disk snapshot: " + err.message, "error");
            });
    }

    function fetchChildren(path) {
        var url = baseUrl + "/children" + (path ? "?path=" + encodeURIComponent(path) : "");
        return fetch(url, { credentials: "same-origin" })
            .then(function (resp) {
                if (resp.status === 404) {
                    state.currentPath = "";
                    return fetchChildren("");
                }
                if (!resp.ok) {
                    throw new Error("HTTP " + resp.status);
                }
                return resp.json();
            })
            .then(function (data) {
                if (!data) {
                    return;
                }
                state.currentPath = data.path || "";
                state.breadcrumbs = data.breadcrumbs || [];
                state.treeChildren = data.children || [];
                state.selectedPaths = {};
                renderAll();
            })
            .catch(function (err) {
                showToast("Failed to load directory children: " + err.message, "error");
            });
    }

    function pollStatus() {
        fetch(baseUrl + "/status", { credentials: "same-origin" })
            .then(function (resp) {
                if (!resp.ok) {
                    throw new Error("HTTP " + resp.status);
                }
                return resp.json();
            })
            .then(function (progress) {
                state.progress = progress;
                renderProgressAndControls();
                if (!progress.scanning && state.wasScanning) {
                    state.wasScanning = false;
                    stopPolling();
                    fetchSnapshot();
                    showToast(progress.cancelled ? "Disk scan cancelled." : "Disk scan completed.", "success");
                }
            })
            .catch(function () {
                stopPolling();
            });
    }

    function syncPolling() {
        if (state.progress && state.progress.scanning) {
            state.wasScanning = true;
            if (!state.pollTimer) {
                state.pollTimer = window.setInterval(pollStatus, 1200);
            }
        } else {
            state.wasScanning = false;
            stopPolling();
        }
    }

    function stopPolling() {
        if (state.pollTimer) {
            window.clearInterval(state.pollTimer);
            state.pollTimer = null;
        }
    }

    function triggerScan() {
        if (!state.canAdminister) {
            return;
        }
        fetch(baseUrl + "/scan", {
            method: "POST",
            credentials: "same-origin",
            headers: buildPostHeaders()
        })
            .then(function (resp) {
                if (!resp.ok) {
                    throw new Error("HTTP " + resp.status);
                }
                return resp.json();
            })
            .then(function (data) {
                state.progress = data.progress || state.progress;
                renderProgressAndControls();
                syncPolling();
                showToast(data.started ? "Controller disk scan started." : "A disk scan is already running.");
            })
            .catch(function (err) {
                showToast("Failed to start scan: " + err.message, "error");
            });
    }

    function cancelScan() {
        if (!state.canAdminister) {
            return;
        }
        fetch(baseUrl + "/cancel", {
            method: "POST",
            credentials: "same-origin",
            headers: buildPostHeaders()
        })
            .then(function (resp) {
                if (!resp.ok) {
                    throw new Error("HTTP " + resp.status);
                }
                return resp.json();
            })
            .then(function (data) {
                state.progress = data.progress || state.progress;
                renderProgressAndControls();
                showToast("Cancellation requested.");
            })
            .catch(function (err) {
                showToast("Failed to cancel scan: " + err.message, "error");
            });
    }

    function openDeleteModal(entries) {
        if (!state.canAdminister || !entries || entries.length === 0) {
            return;
        }
        state.pendingModalAction = "delete";
        state.pendingLogRotateJob = null;
        state.pendingDeleteItems = entries;

        var totalBytes = 0;
        var totalFiles = 0;
        var managedCount = 0;
        while (els.modalPaths.firstChild) {
            els.modalPaths.removeChild(els.modalPaths.firstChild);
        }

        entries.forEach(function (entry) {
            totalBytes += Number(entry.sizeBytes) || 0;
            totalFiles += Number(entry.fileCount) || 0;
            if (!entry.orphaned) {
                managedCount++;
            }
            var item = document.createElement("div");
            item.className = "cde-modal-path-item";
            item.textContent = entry.path + " (" + formatBytes(entry.sizeBytes) + ")";
            els.modalPaths.appendChild(item);
        });

        if (els.modalTitle) {
            els.modalTitle.textContent = "Confirm Disk Cleanup";
        }
        els.modalSummary.textContent =
            entries.length === 1
                ? "Are you sure you want to permanently delete this controller path?"
                : "Are you sure you want to permanently delete these " + entries.length + " controller paths?";
        if (els.modalWarning) {
            if (managedCount > 0) {
                els.modalWarning.textContent =
                    "Warning: " +
                    (managedCount === 1 ? "This is a managed item" : formatNumber(managedCount) + " selected items are managed") +
                    " (not orphaned). Deleting it permanently may remove build history, installed tools, or active caches.";
                els.modalWarning.classList.remove("cde-hidden");
            } else {
                els.modalWarning.classList.add("cde-hidden");
            }
        }
        els.modalReclaim.textContent =
            "Estimated space to reclaim: " +
            formatBytes(totalBytes) +
            " (" +
            formatNumber(totalBytes) +
            " bytes, " +
            formatCount(totalFiles, "file", "files") +
            ")";
        els.modalConfirm.textContent = "Delete Permanently";
        els.modalConfirm.classList.add("cde-btn-danger");
        els.modalConfirm.classList.add("jenkins-button--danger");
        els.modalConfirm.classList.remove("jenkins-button--primary");
        els.modalConfirm.disabled = false;
        els.modalBackdrop.classList.remove("cde-hidden");
        els.modalCancel.focus();
    }

    function openLogRotateModal(entry) {
        if (!state.canAdminister || !entry || !entry.owningJobFullName) {
            return;
        }
        state.pendingModalAction = "logRotate";
        state.pendingDeleteItems = [];
        state.pendingLogRotateJob = entry.owningJobFullName;

        while (els.modalPaths.firstChild) {
            els.modalPaths.removeChild(els.modalPaths.firstChild);
        }
        var item = document.createElement("div");
        item.className = "cde-modal-path-item";
        item.textContent = entry.owningJobFullName;
        els.modalPaths.appendChild(item);

        if (els.modalTitle) {
            els.modalTitle.textContent = "Run Build Retention";
        }
        els.modalSummary.textContent =
            "Run Jenkins' configured Discard Old Builds policy (logRotate) for this job? This is safer than raw directory deletion.";
        if (els.modalWarning) {
            els.modalWarning.classList.add("cde-hidden");
        }
        els.modalReclaim.textContent = "Current job size: " + formatBytes(entry.sizeBytes) + " (" + formatCount(entry.fileCount, "file", "files") + ")";
        els.modalConfirm.textContent = "Run Retention";
        els.modalConfirm.classList.remove("cde-btn-danger");
        els.modalConfirm.classList.remove("jenkins-button--danger");
        els.modalConfirm.classList.add("jenkins-button--primary");
        els.modalConfirm.disabled = false;
        els.modalBackdrop.classList.remove("cde-hidden");
        els.modalCancel.focus();
    }

    function closeDeleteModal() {
        state.pendingDeleteItems = [];
        state.pendingLogRotateJob = null;
        state.pendingModalAction = "delete";
        els.modalBackdrop.classList.add("cde-hidden");
    }

    function executePendingDelete() {
        if (state.pendingModalAction === "logRotate") {
            var targetJob = state.pendingLogRotateJob;
            if (!targetJob) {
                closeDeleteModal();
                return;
            }
            els.modalConfirm.disabled = true;
            fetch(baseUrl + "/logRotate", {
                method: "POST",
                credentials: "same-origin",
                headers: buildPostHeaders("application/json; charset=UTF-8"),
                body: JSON.stringify({ job: targetJob })
            })
                .then(function (resp) {
                    if (!resp.ok) {
                        throw new Error("HTTP " + resp.status);
                    }
                    return resp.json();
                })
                .then(function (data) {
                    closeDeleteModal();
                    if (data.success) {
                        showToast((data.result && data.result.message) || "Build retention completed.", "success");
                        triggerScan();
                    } else {
                        showToast((data.result && data.result.message) || "Build retention failed.", "error");
                    }
                })
                .catch(function (err) {
                    closeDeleteModal();
                    showToast("Build retention failed: " + err.message, "error");
                });
            return;
        }
        var items = state.pendingDeleteItems.slice();
        if (items.length === 0) {
            closeDeleteModal();
            return;
        }
        els.modalConfirm.disabled = true;

        var isBulk = items.length > 1;
        var endpoint = isBulk ? "/bulkDelete" : "/delete";
        var body = isBulk
            ? JSON.stringify({
                paths: items.map(function (i) {
                    return i.path;
                })
            })
            : JSON.stringify({ path: items[0].path });

        fetch(baseUrl + endpoint, {
            method: "POST",
            credentials: "same-origin",
            headers: buildPostHeaders("application/json; charset=UTF-8"),
            body: body
        })
            .then(function (resp) {
                if (!resp.ok) {
                    throw new Error("HTTP " + resp.status);
                }
                return resp.json();
            })
            .then(function (data) {
                closeDeleteModal();
                if (isBulk) {
                    var results = data.results || [];
                    results.forEach(function (r) {
                        if (r.success) {
                            state.deletedPaths[r.relativePath] = true;
                            delete state.selectedPaths[r.relativePath];
                        }
                    });
                    if (data.successCount > 0) {
                        showToast(
                            "Deleted " + data.successCount + " item(s), reclaimed " + formatBytes(data.totalFreedBytes) + ".",
                            "success"
                        );
                    }
                    if (data.failureCount > 0) {
                        showToast(data.failureCount + " item(s) could not be deleted.", "error");
                    }
                } else {
                    var res = data.result || {};
                    if (data.success) {
                        state.deletedPaths[res.relativePath || items[0].path] = true;
                        delete state.selectedPaths[res.relativePath || items[0].path];
                        showToast("Deleted " + (res.relativePath || items[0].path) + " (" + formatBytes(res.freedBytes) + " freed).", "success");
                    } else {
                        showToast(res.message || "Deletion failed.", "error");
                    }
                }
                renderAll();
            })
            .catch(function (err) {
                els.modalConfirm.disabled = false;
                showToast("Cleanup request failed: " + err.message, "error");
            });
    }

    function renderProgressAndControls() {
        var scanning = Boolean(state.progress && state.progress.scanning);

        if (state.canAdminister) {
            els.readonlyBadge.classList.add("cde-hidden");
            els.btnScan.classList.remove("cde-hidden");
            els.btnBulkClean.classList.remove("cde-hidden");
            els.btnScan.disabled = scanning;
            if (scanning) {
                els.scanIcon.classList.add("cde-spin");
                els.btnCancel.classList.remove("cde-hidden");
                els.btnCancel.disabled = Boolean(state.progress.cancelled);
            } else {
                els.scanIcon.classList.remove("cde-spin");
                els.btnCancel.classList.add("cde-hidden");
            }
        } else {
            els.readonlyBadge.classList.remove("cde-hidden");
            els.btnScan.classList.add("cde-hidden");
            els.btnCancel.classList.add("cde-hidden");
            els.btnBulkClean.classList.add("cde-hidden");
        }

        var adminCols = document.querySelectorAll(".cde-admin-col");
        adminCols.forEach(function (col) {
            col.classList.toggle("cde-hidden", !state.canAdminister);
        });

        if (scanning) {
            els.progressBanner.classList.remove("cde-hidden");
            els.progressLabel.textContent = state.progress.cancelled ? "Cancelling scan..." : "Scanning controller disk...";
            els.progressStats.textContent =
                formatNumber(state.progress.filesScanned) + " files · " + formatBytes(state.progress.bytesScanned);
            els.progressPath.textContent = state.progress.currentPath || "Preparing...";
        } else {
            els.progressBanner.classList.add("cde-hidden");
        }
    }

    function renderSummaryCards() {
        var usable = Number(state.diskSpace.usableSpaceBytes) || 0;
        var totalPart = Number(state.diskSpace.totalPartitionBytes) || 0;
        if (totalPart > 0) {
            var usedPart = Math.max(0, totalPart - usable);
            var usedPct = Math.min(100, Math.round((usedPart / totalPart) * 100));
            els.kpiDisk.textContent = formatBytes(usable) + " free";
            els.kpiDiskMeta.textContent = "of " + formatBytes(totalPart) + " · " + usedPct + "% used";
            els.kpiDiskFill.style.width = usedPct + "%";
            els.kpiDiskFill.classList.toggle("is-warn", usedPct >= 75 && usedPct < 90);
            els.kpiDiskFill.classList.toggle("is-danger", usedPct >= 90);
        } else {
            els.kpiDisk.textContent = "-";
            els.kpiDiskMeta.textContent = "Unavailable";
            els.kpiDiskFill.style.width = "0%";
        }

        var snap = state.snapshot;
        if (!snap) {
            els.kpiTotal.textContent = "-";
            els.kpiTotalMeta.textContent = "No scan completed yet";
            els.kpiJobs.textContent = "-";
            els.kpiJobsMeta.textContent = "0 files";
            els.kpiWorkspaces.textContent = "-";
            els.kpiWorkspacesMeta.textContent = "0 files";
            els.kpiTools.textContent = "-";
            els.kpiToolsMeta.textContent = "0 files";
            els.kpiCaches.textContent = "-";
            els.kpiCachesMeta.textContent = "0 files";
            els.kpiOrphaned.textContent = "-";
            els.kpiOrphanedMeta.textContent = "0 orphaned entries";
            els.warnings.classList.add("cde-hidden");
            return;
        }

        els.kpiTotal.textContent = formatBytes(snap.totalBytes);
        els.kpiTotalMeta.textContent =
            formatCount(snap.totalFiles, "file", "files") + " · " + formatDate(snap.timestampMillis) + " (" + snap.durationMillis + " ms)";

        var catTotals = snap.categoryTotals || {};
        var catFiles = snap.categoryFileCounts || {};
        els.kpiJobs.textContent = formatBytes(catTotals.JOB || 0);
        els.kpiJobsMeta.textContent = formatCount(catFiles.JOB || 0, "file", "files");

        els.kpiWorkspaces.textContent = formatBytes(catTotals.WORKSPACE || 0);
        els.kpiWorkspacesMeta.textContent = formatCount(catFiles.WORKSPACE || 0, "file", "files");

        els.kpiTools.textContent = formatBytes(catTotals.TOOL || 0);
        els.kpiToolsMeta.textContent = formatCount(catFiles.TOOL || 0, "file", "files");

        els.kpiCaches.textContent = formatBytes(catTotals.CACHE || 0);
        els.kpiCachesMeta.textContent = formatCount(catFiles.CACHE || 0, "file", "files");

        els.kpiOrphaned.textContent = formatBytes(snap.orphanedBytes || 0);
        els.kpiOrphanedMeta.textContent = formatCount(snap.orphanedCount || 0, "orphaned entry", "orphaned entries");

        while (els.warnings.firstChild) {
            els.warnings.removeChild(els.warnings.firstChild);
        }
        var warnings = snap.warnings || [];
        if (warnings.length > 0) {
            warnings.forEach(function (w) {
                var line = document.createElement("div");
                line.textContent = w;
                els.warnings.appendChild(line);
            });
            els.warnings.classList.remove("cde-hidden");
        } else {
            els.warnings.classList.add("cde-hidden");
        }
    }

    function renderBreadcrumbs() {
        while (els.breadcrumbs.firstChild) {
            els.breadcrumbs.removeChild(els.breadcrumbs.firstChild);
        }
        if (state.mode !== "tree") {
            els.breadcrumbs.classList.add("cde-hidden");
            return;
        }
        els.breadcrumbs.classList.remove("cde-hidden");

        var rootBtn = document.createElement("button");
        rootBtn.type = "button";
        rootBtn.className = state.breadcrumbs.length === 0 ? "cde-crumb-current" : "cde-crumb-btn";
        rootBtn.textContent = "JENKINS_HOME";
        if (state.breadcrumbs.length > 0) {
            rootBtn.addEventListener("click", function () {
                fetchChildren("");
            });
        }
        els.breadcrumbs.appendChild(rootBtn);

        state.breadcrumbs.forEach(function (crumb, idx) {
            var sep = document.createElement("span");
            sep.className = "cde-crumb-sep";
            sep.textContent = "/";
            els.breadcrumbs.appendChild(sep);

            var isLast = idx === state.breadcrumbs.length - 1;
            if (isLast) {
                var current = document.createElement("span");
                current.className = "cde-crumb-current";
                current.textContent = crumb.displayName;
                els.breadcrumbs.appendChild(current);
            } else {
                var btn = document.createElement("button");
                btn.type = "button";
                btn.className = "cde-crumb-btn";
                btn.textContent = crumb.displayName;
                btn.addEventListener("click", function () {
                    fetchChildren(crumb.path);
                });
                els.breadcrumbs.appendChild(btn);
            }
        });
    }

    function getFilteredSortedEntries() {
        var source = [];
        if (state.mode === "tree") {
            source = state.treeChildren || [];
        } else if (state.snapshot) {
            source = state.snapshot.topCulprits || [];
        }

        var searchLower = state.search.trim().toLowerCase();
        var now = Date.now();
        var ageCutoff = state.minAgeDays > 0 ? now - state.minAgeDays * 86400000 : 0;

        var filtered = source.filter(function (entry) {
            if (!entry || state.deletedPaths[entry.path]) {
                return false;
            }
            if (state.category !== "ALL" && entry.category !== state.category) {
                return false;
            }
            if (state.orphanedOnly && !entry.orphaned) {
                return false;
            }
            if (state.minSizeBytes > 0 && (Number(entry.sizeBytes) || 0) < state.minSizeBytes) {
                return false;
            }
            if (ageCutoff > 0 && (Number(entry.lastModifiedMillis) || 0) > ageCutoff) {
                return false;
            }
            if (searchLower) {
                var hay = ((entry.path || "") + " " + (entry.displayName || "") + " " + (entry.owningJobFullName || "")).toLowerCase();
                if (hay.indexOf(searchLower) === -1) {
                    return false;
                }
            }
            return true;
        });

        var dir = state.sortDir === "asc" ? 1 : -1;
        var key = state.sortKey;
        filtered.sort(function (a, b) {
            var av = a[key];
            var bv = b[key];
            if (typeof av === "string" || typeof bv === "string") {
                return String(av || "").localeCompare(String(bv || "")) * dir;
            }
            return ((Number(av) || 0) - (Number(bv) || 0)) * dir;
        });

        return filtered;
    }

    function updateBulkButton(visibleEntries) {
        var selectedList = [];
        var selectedBytes = 0;
        var byPath = {};
        visibleEntries.forEach(function (e) {
            byPath[e.path] = e;
        });

        Object.keys(state.selectedPaths).forEach(function (path) {
            if (state.selectedPaths[path] && byPath[path] && isDeletable(byPath[path])) {
                selectedList.push(byPath[path]);
                selectedBytes += Number(byPath[path].sizeBytes) || 0;
            }
        });

        els.btnBulkClean.disabled = selectedList.length === 0;
        els.bulkLabel.textContent =
            selectedList.length > 0
                ? "Bulk Clean (" + selectedList.length + " · " + formatBytes(selectedBytes) + ")"
                : "Bulk Clean Selected";
    }

    function renderSortIndicators() {
        var headers = document.querySelectorAll(".cde-sortable");
        headers.forEach(function (th) {
            var ind = th.querySelector(".cde-sort-indicator");
            if (!ind) {
                return;
            }
            if (th.getAttribute("data-sort") === state.sortKey) {
                ind.textContent = state.sortDir === "asc" ? "ASC" : "DESC";
            } else {
                ind.textContent = "";
            }
        });
    }

    function renderTable() {
        renderSortIndicators();
        var entries = getFilteredSortedEntries();
        els.resultCount.textContent = entries.length + (entries.length === 1 ? " entry" : " entries");

        while (els.tableBody.firstChild) {
            els.tableBody.removeChild(els.tableBody.firstChild);
        }

        if (entries.length === 0) {
            els.emptyState.classList.remove("cde-hidden");
            if (!state.snapshot) {
                els.emptyTitle.textContent = "No disk scan data yet";
                els.emptyDesc.textContent = state.canAdminister
                    ? "Click Scan Now to inspect disk usage on the Jenkins controller."
                    : "Awaiting the first controller disk scan by an administrator.";
            } else {
                els.emptyTitle.textContent = "No matching entries";
                els.emptyDesc.textContent = "Try adjusting your search or filter criteria.";
            }
            els.selectAll.checked = false;
            els.selectAll.disabled = true;
            updateBulkButton([]);
            return;
        }

        els.emptyState.classList.add("cde-hidden");

        var maxBytes = 1;
        entries.forEach(function (e) {
            if ((Number(e.sizeBytes) || 0) > maxBytes) {
                maxBytes = Number(e.sizeBytes);
            }
        });

        var eligibleCount = 0;
        var eligibleSelectedCount = 0;

        entries.forEach(function (entry) {
            var tr = document.createElement("tr");
            var canDelete = isDeletable(entry);
            if (canDelete) {
                eligibleCount++;
                if (state.selectedPaths[entry.path]) {
                    eligibleSelectedCount++;
                }
            }

            // Checkbox cell (admin only)
            var tdCheck = document.createElement("td");
            tdCheck.className = "cde-col-check cde-admin-col" + (state.canAdminister ? "" : " cde-hidden");
            var cb = document.createElement("input");
            cb.type = "checkbox";
            cb.disabled = !canDelete;
            cb.checked = Boolean(canDelete && state.selectedPaths[entry.path]);
            cb.setAttribute("aria-label", "Select " + entry.path);
            if (!canDelete) {
                cb.title = getDeleteDisabledReason(entry);
            }
            cb.addEventListener("change", function () {
                if (cb.checked) {
                    state.selectedPaths[entry.path] = true;
                } else {
                    delete state.selectedPaths[entry.path];
                }
                updateBulkButton(entries);
            });
            tdCheck.appendChild(cb);
            tr.appendChild(tdCheck);

            // Name / Path cell
            var tdName = document.createElement("td");
            var nameWrap = document.createElement("div");
            nameWrap.className = "cde-entry-name-wrap";

            var titleRow = document.createElement("div");
            titleRow.className = "cde-entry-title-row";
            var iconSpan = document.createElement("span");
            iconSpan.className = "cde-entry-icon";
            iconSpan.appendChild(createSvgIcon(entry.directory ? "folder" : "file"));
            titleRow.appendChild(iconSpan);

            if (entry.hasChildren) {
                var linkBtn = document.createElement("button");
                linkBtn.type = "button";
                linkBtn.className = "cde-entry-link";
                linkBtn.textContent = entry.displayName;
                linkBtn.addEventListener("click", function () {
                    state.mode = "tree";
                    updateModeButtons();
                    fetchChildren(entry.path);
                });
                titleRow.appendChild(linkBtn);
            } else {
                var plainName = document.createElement("span");
                plainName.className = "cde-entry-name-plain";
                plainName.textContent = entry.displayName;
                titleRow.appendChild(plainName);
            }
            nameWrap.appendChild(titleRow);

            var pathDiv = document.createElement("div");
            pathDiv.className = "cde-entry-path";
            pathDiv.textContent = entry.path;
            nameWrap.appendChild(pathDiv);

            if (entry.owningJobFullName) {
                var ownerDiv = document.createElement("div");
                ownerDiv.className = "cde-entry-owner";
                ownerDiv.textContent = "Job: " + entry.owningJobFullName;
                nameWrap.appendChild(ownerDiv);
            }
            tdName.appendChild(nameWrap);
            tr.appendChild(tdName);

            // Category cell
            var tdCat = document.createElement("td");
            var catBadge = document.createElement("span");
            catBadge.className = "cde-badge cde-badge--cat";
            catBadge.textContent = entry.categoryDisplayName || entry.category;
            tdCat.appendChild(catBadge);
            tr.appendChild(tdCat);

            // Size cell
            var tdSize = document.createElement("td");
            tdSize.className = "cde-col-num";
            var sizeWrap = document.createElement("div");
            sizeWrap.className = "cde-size-cell";
            var sizeText = document.createElement("span");
            sizeText.textContent = formatBytes(entry.sizeBytes);
            sizeWrap.appendChild(sizeText);
            var barTrack = document.createElement("div");
            barTrack.className = "cde-size-bar-track";
            var barFill = document.createElement("div");
            barFill.className = "cde-size-bar-fill";
            barFill.style.width = Math.max(2, Math.round(((Number(entry.sizeBytes) || 0) / maxBytes) * 100)) + "%";
            barTrack.appendChild(barFill);
            sizeWrap.appendChild(barTrack);
            tdSize.appendChild(sizeWrap);
            tr.appendChild(tdSize);

            // Files cell
            var tdFiles = document.createElement("td");
            tdFiles.className = "cde-col-num";
            tdFiles.textContent = formatNumber(entry.fileCount);
            tr.appendChild(tdFiles);

            // Last Modified cell
            var tdMod = document.createElement("td");
            tdMod.textContent = formatRelativeAge(entry.lastModifiedMillis) || "-";
            tdMod.title = formatDate(entry.lastModifiedMillis);
            tr.appendChild(tdMod);

            // Status cell
            var tdStatus = document.createElement("td");
            var statusList = document.createElement("div");
            statusList.className = "cde-status-list";
            if (entry.orphaned) {
                var orphBadge = document.createElement("span");
                orphBadge.className = "cde-badge cde-badge--orphaned";
                orphBadge.textContent = "Orphaned";
                statusList.appendChild(orphBadge);
            }
            if (entry.inUse) {
                var useBadge = document.createElement("span");
                useBadge.className = "cde-badge cde-badge--inuse";
                useBadge.textContent = "In Use";
                statusList.appendChild(useBadge);
            }
            if (!entry.orphaned && !entry.inUse) {
                var okBadge = document.createElement("span");
                okBadge.className = "cde-badge cde-badge--ok";
                okBadge.textContent = "Managed";
                statusList.appendChild(okBadge);
            }
            tdStatus.appendChild(statusList);
            tr.appendChild(tdStatus);

            // Actions cell
            var tdAct = document.createElement("td");
            tdAct.className = "cde-col-actions";
            var actWrap = document.createElement("div");
            actWrap.className = "cde-row-actions";

            if (entry.hasChildren) {
                var openBtn = document.createElement("button");
                openBtn.type = "button";
                openBtn.className = "jenkins-button jenkins-button--secondary cde-btn-inline";
                openBtn.appendChild(createSvgIcon("chevron"));
                var openLabel = document.createElement("span");
                openLabel.textContent = "Open";
                openBtn.appendChild(openLabel);
                openBtn.addEventListener("click", function () {
                    state.mode = "tree";
                    updateModeButtons();
                    fetchChildren(entry.path);
                });
                actWrap.appendChild(openBtn);
            }

            if (state.canAdminister) {
                if (entry.category === "JOB" && entry.owningJobFullName && !entry.inUse) {
                    var rotBtn = document.createElement("button");
                    rotBtn.type = "button";
                    rotBtn.className = "jenkins-button jenkins-button--secondary cde-btn-inline";
                    rotBtn.title = "Run configured Discard Old Builds (logRotate) policy";
                    var rotLabel = document.createElement("span");
                    rotLabel.textContent = "Retention";
                    rotBtn.appendChild(rotLabel);
                    rotBtn.addEventListener("click", function () {
                        openLogRotateModal(entry);
                    });
                    actWrap.appendChild(rotBtn);
                }

                var delBtn = document.createElement("button");
                delBtn.type = "button";
                delBtn.className = "jenkins-button jenkins-button--danger cde-btn-inline";
                delBtn.disabled = !canDelete;
                if (!canDelete) {
                    delBtn.title = getDeleteDisabledReason(entry);
                }
                delBtn.appendChild(createSvgIcon("trash"));
                var delLabel = document.createElement("span");
                delLabel.textContent = "Delete";
                delBtn.appendChild(delLabel);
                delBtn.addEventListener("click", function () {
                    openDeleteModal([entry]);
                });
                actWrap.appendChild(delBtn);
            }

            tdAct.appendChild(actWrap);
            tr.appendChild(tdAct);
            els.tableBody.appendChild(tr);
        });

        els.selectAll.disabled = eligibleCount === 0;
        els.selectAll.checked = eligibleCount > 0 && eligibleSelectedCount === eligibleCount;
        updateBulkButton(entries);
    }

    function updateModeButtons() {
        els.modeCulprits.classList.toggle("is-active", state.mode === "culprits");
        els.modeTree.classList.toggle("is-active", state.mode === "tree");
    }

    function renderAll() {
        updateModeButtons();
        renderProgressAndControls();
        renderSummaryCards();
        renderBreadcrumbs();
        renderTable();
    }

    // Event bindings
    els.btnScan.addEventListener("click", triggerScan);
    els.btnCancel.addEventListener("click", cancelScan);

    els.modeCulprits.addEventListener("click", function () {
        if (state.mode !== "culprits") {
            state.mode = "culprits";
            state.selectedPaths = {};
            renderAll();
        }
    });

    els.modeTree.addEventListener("click", function () {
        if (state.mode !== "tree") {
            state.mode = "tree";
            state.selectedPaths = {};
            fetchChildren(state.currentPath || "");
        }
    });

    els.search.addEventListener("input", function () {
        state.search = els.search.value || "";
        renderTable();
    });

    els.filterSize.addEventListener("change", function () {
        state.minSizeBytes = Number(els.filterSize.value) || 0;
        renderTable();
    });

    els.filterAge.addEventListener("change", function () {
        state.minAgeDays = Number(els.filterAge.value) || 0;
        renderTable();
    });

    els.toggleOrphaned.addEventListener("change", function () {
        state.orphanedOnly = Boolean(els.toggleOrphaned.checked);
        renderTable();
    });

    els.categoryPills.addEventListener("click", function (evt) {
        var btn = evt.target.closest(".cde-pill");
        if (!btn) {
            return;
        }
        state.category = btn.getAttribute("data-category") || "ALL";
        els.categoryPills.querySelectorAll(".cde-pill").forEach(function (pill) {
            pill.classList.toggle("is-active", pill === btn);
        });
        renderTable();
    });

    document.querySelectorAll(".cde-sortable").forEach(function (th) {
        th.addEventListener("click", function () {
            var key = th.getAttribute("data-sort");
            if (!key) {
                return;
            }
            if (state.sortKey === key) {
                state.sortDir = state.sortDir === "asc" ? "desc" : "asc";
            } else {
                state.sortKey = key;
                state.sortDir = key === "path" || key === "category" ? "asc" : "desc";
            }
            renderTable();
        });
    });

    els.selectAll.addEventListener("change", function () {
        var entries = getFilteredSortedEntries();
        var checked = Boolean(els.selectAll.checked);
        entries.forEach(function (entry) {
            if (isDeletable(entry)) {
                if (checked) {
                    state.selectedPaths[entry.path] = true;
                } else {
                    delete state.selectedPaths[entry.path];
                }
            }
        });
        renderTable();
    });

    els.btnBulkClean.addEventListener("click", function () {
        var entries = getFilteredSortedEntries();
        var selected = entries.filter(function (entry) {
            return isDeletable(entry) && state.selectedPaths[entry.path];
        });
        openDeleteModal(selected);
    });

    els.modalCancel.addEventListener("click", closeDeleteModal);
    els.modalConfirm.addEventListener("click", executePendingDelete);
    els.modalBackdrop.addEventListener("click", function (evt) {
        if (evt.target === els.modalBackdrop) {
            closeDeleteModal();
        }
    });
    document.addEventListener("keydown", function (evt) {
        if (evt.key === "Escape" && !els.modalBackdrop.classList.contains("cde-hidden")) {
            closeDeleteModal();
        }
    });

    // Initial load
    fetchSnapshot();
})();
