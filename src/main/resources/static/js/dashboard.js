/*
 * HR Dashboard widgets: draggable gridstack layout (saved per user), Chart.js charts,
 * and live updates fed from app.js websocket events.
 *
 * Loaded inside the dashboard fragment (see dashboard.html) AFTER chart.js + gridstack, and
 * BEFORE app.js. It only defines window.HrDashboard; app.js calls HrDashboard.init(app) from
 * initDashboard(). A self-start fallback covers the case where app already exists.
 */
(function () {
    'use strict';

    var PALETTE = {
        present: '#43a047',
        late: '#e53935',
        absent: '#fbc02d',
        onLeave: '#7e57c2',
        overtime: '#7e57c2',
        remaining: '#e3e6ea'
    };
    var LEAVE_COLORS = ['#7e57c2', '#1e88e5', '#43a047', '#fb8c00', '#e53935', '#26a69a', '#ec407a', '#8d6e63'];

    // Group row colours, picked by colorIndex % 8. MUST stay identical to the palette used by the
    // reports page so a group has the same colour on the dashboard and in its report.
    var GROUP_PALETTE = [
        { bg: '#EEF4FF', accent: '#3B6FD8' },
        { bg: '#ECF8F1', accent: '#2E9E5B' },
        { bg: '#FFF6E8', accent: '#D98A1C' },
        { bg: '#F5EEFF', accent: '#7E57C2' },
        { bg: '#E9F8F8', accent: '#1F9E9A' },
        { bg: '#FFEFF1', accent: '#D2455A' },
        { bg: '#F1F3F6', accent: '#56657A' },
        { bg: '#FBF7E6', accent: '#A88914' }
    ];

    // Status tiles shown in every group row (order, icon, colour class). Keys match
    // /api/dashboard/groups kpis and /api/dashboard/status/{key}.
    var STATUS_TILES = [
        { key: 'total',      icon: 'fa-users',                       cls: 'kpi--green' },
        { key: 'present',    icon: 'fa-user-check',                  cls: 'kpi--blue' },
        { key: 'inwork',     icon: 'fa-person-walking-arrow-right',  cls: 'kpi--teal' },
        { key: 'checkedout', icon: 'fa-right-from-bracket',          cls: 'kpi--slate' },
        { key: 'late',       icon: 'fa-clock',                       cls: 'kpi--red' },
        { key: 'absent',     icon: 'fa-user-times',                  cls: 'kpi--amber' },
        { key: 'onleave',    icon: 'fa-calendar-day',                cls: 'kpi--purple' }
    ];

    var HrDashboard = {
        app: null,
        t: {},
        grid: null,
        charts: {},
        overview: null,
        _started: false,
        _saveTimer: null,
        _pollTimer: null,
        _deptFilled: false,

        init: function (app) {
            if (this._started) return;
            this._started = true;
            this.app = app || window.app || null;
            this.t = (this.app && this.app.t) || window.i18n || {};

            if (window.Chart) {
                Chart.defaults.font.family = "'Cairo','Segoe UI',Tahoma,sans-serif";
                Chart.defaults.color = '#6c757d';
                Chart.defaults.plugins.legend.labels.boxWidth = 12;
                Chart.defaults.plugins.legend.labels.usePointStyle = true;
            }

            this.buildGrid();
            this.bindFilters();
            this.bindLive();
            var self = this;
            this.loadGroups(); // the group tiles don't depend on the widget layout: show them right away
            this.loadLayout().then(function () { self.refreshAll(); }, function () { self.refreshAll(); });
            this._pollTimer = setInterval(function () { self.refreshAll(); }, 20000);
        },

        // -------------------------------------------------------------- helpers
        tr: function (key, fallback) { return (this.t && this.t[key]) || fallback || key; },
        isRTL: function () { return !!(this.t && this.t.isRTL); },
        set: function (id, val) { var el = document.getElementById(id); if (el) el.textContent = (val == null ? 0 : val); },
        esc: function (s) {
            if (this.app && this.app.escapeHtml) return this.app.escapeHtml(s == null ? '' : String(s));
            var d = document.createElement('div'); d.textContent = (s == null ? '' : String(s)); return d.innerHTML;
        },
        lname: function (en, ku) {
            if (this.app && this.app.localizedName) return this.app.localizedName(en, ku, '-');
            return (this.isRTL() && ku) ? ku : (en || ku || '-');
        },
        ftime: function (dt) {
            if (this.app && this.app.formatTime) return this.app.formatTime(dt);
            if (!dt) return '';
            try { return new Date(dt).toTimeString().slice(0, 8); } catch (e) { return ''; }
        },
        getJson: function (url) {
            return fetch(url).then(function (r) { return r.json(); })
                .then(function (j) { return (j && j.success) ? j.data : null; })
                .catch(function () { return null; });
        },

        // -------------------------------------------------------------- grid + layout
        buildGrid: function () {
            if (!window.GridStack) return;
            this.grid = GridStack.init(
                { column: 12, cellHeight: 70, margin: 8, float: true, handle: '.drag-handle', resizable: { handles: 'e, se, s' } },
                '#dash-grid'
            );
            var self = this;
            this.grid.on('change', function () { self.scheduleSave(); });
            this.grid.on('resizestop', function () { self.resizeCharts(); });
        },

        loadLayout: function () {
            var self = this;
            return fetch('/api/dashboard/layout').then(function (r) { return r.json(); })
                .then(function (j) {
                    if (j && j.success && j.data && j.data.layout && self.grid) {
                        self.grid.load(j.data.layout, false); // reposition existing widgets only
                    }
                }).catch(function () { /* default layout */ });
        },

        scheduleSave: function () {
            if (!this.grid) return;
            var self = this;
            clearTimeout(this._saveTimer);
            this._saveTimer = setTimeout(function () {
                var layout = self.grid.save(false);
                fetch('/api/dashboard/layout', {
                    method: 'PUT',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ layout: layout })
                }).catch(function () {});
            }, 700);
        },

        resetLayout: function () {
            var self = this;
            fetch('/api/dashboard/layout', {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ layout: null })
            }).then(function () {
                if (self.app && self.app.showToast) self.app.showToast(self.tr('dashLayoutReset', 'Layout reset to default'), 'success');
                setTimeout(function () { window.location.reload(); }, 400);
            }).catch(function () {});
        },

        resizeCharts: function () {
            Object.keys(this.charts).forEach(function (k) { try { this.charts[k].resize(); } catch (e) {} }, this);
        },

        // -------------------------------------------------------------- filters
        bindFilters: function () {
            var self = this;
            var bind = function (id, fn) { var el = document.getElementById(id); if (el) el.addEventListener('change', fn); };
            bind('dash-series-period', function () { self.loadSeries(); });
            bind('dash-ot-dept', function () { self.loadOvertime(); });
            bind('dash-ot-period', function () { self.loadOvertime(); });
            bind('dash-leave-period', function () { self.loadLeave(); });
        },

        // -------------------------------------------------------------- live updates
        bindLive: function () {
            var self = this;
            document.addEventListener('attendance:stats', function (e) { self.onLiveStats(e.detail); });
            document.addEventListener('attendance:detection', function (e) { self.onLiveDetection(e.detail); });
        },

        onLiveStats: function (s) {
            if (!s) return;
            var onLeave = (this.overview && this.overview.realtimeStatus) ? this.overview.realtimeStatus.onLeave : 0;
            this.updateStatusDonut(s.totalPresent || 0, s.totalLate || 0, s.totalAbsent || 0, onLeave);
            // The per-group tiles are computed server-side; reload them (throttled) instead of
            // patching numbers from the org-wide live stats.
            this.scheduleGroups();
        },

        onLiveDetection: function (d) {
            if (!d) return;
            this.prependMonitor(d);
            // A check-in / check-out changes "In Work Now" and "Checked Out": refresh them shortly
            // after the event (once for a burst) instead of waiting for the next periodic reload.
            var self = this;
            clearTimeout(this._presenceTimer);
            this._presenceTimer = setTimeout(function () { self.loadOverview(); }, 1500);
            this.scheduleGroups();
        },

        // Throttle: live events can arrive every couple of seconds; reload the group rows at most
        // once per window (a pending reload is not pushed back by further events).
        scheduleGroups: function () {
            if (this._groupsTimer) return;
            var self = this;
            this._groupsTimer = setTimeout(function () {
                self._groupsTimer = null;
                self.loadGroups();
            }, 1500);
        },

        prependMonitor: function (d) {
            var list = document.getElementById('rt-monitor-list');
            if (!list) return;
            var empty = list.querySelector('.dash-empty');
            if (empty) empty.remove();
            var row = document.createElement('div');
            row.className = 'dash-person-row';
            var name = this.esc(this.lname(d.employeeName, d.employeeNameKurdish));
            var dept = this.esc(d.direction === 'OUT' ? this.tr('cameraRoleOut', 'Check-out')
                : (d.direction === 'IN' ? this.tr('cameraRoleIn', 'Check-in') : ''));
            var when = this.esc(this.ftime(d.timestamp));
            row.innerHTML =
                '<div class="avatar">' + (d.employeePhotoUrl ? '<img src="' + this.esc(d.employeePhotoUrl) + '" alt="">' : '<i class="fas fa-user"></i>') + '</div>' +
                '<div class="meta"><div class="name">' + name + '</div><div class="sub">' + this.esc(d.employeeId || '') + (dept ? ' · ' + dept : '') + '</div></div>' +
                '<div class="when" style="color:var(--hk-success);">' + when + '</div>';
            list.insertBefore(row, list.firstChild);
            while (list.children.length > 20) list.removeChild(list.lastChild);
        },

        // -------------------------------------------------------------- loaders
        refreshAll: function () {
            this.loadGroups();
            this.loadOverview();
            this.loadSeries();
            this.loadOvertime();
            this.loadLeave();
        },

        loadOverview: function () {
            var self = this;
            this.getJson('/api/dashboard/overview').then(function (d) {
                if (!d) return;
                self.overview = d;
                self.renderStatus(d.realtimeStatus || {});
                self.renderDepartment(d.departmentAttendance || []);
                self.renderShift(d.attendanceByShift || []);
                self.renderTopLate(d.topLateArrivals || []);
                self.renderDocExpiry(d.documentExpiry || {});
                self.renderList('upcoming-birthdays', d.upcomingBirthdays || []);
                self.renderList('ai-insights', d.aiInsights || []);
            });
        },

        // -------------------------------------------------------------- groups (status tile rows)
        gl: function (key, fallback) {
            var g = window.dashGroupI18n || {};
            return (g[key] != null && g[key] !== '') ? g[key] : fallback;
        },

        statusLabel: function (key) {
            var labels = (window.dashGroupI18n && window.dashGroupI18n.labels) || {};
            return labels[key] || key;
        },

        reportUrl: function (groupKey, statusKey) {
            return '/reports?group=' + encodeURIComponent(groupKey) +
                '&status=' + encodeURIComponent(statusKey) + '&auto=1';
        },

        loadGroups: function () {
            var self = this;
            // A request is already in flight: remember to reload once it finishes, so a live event
            // that arrives mid-request is not lost until the next 20s poll.
            if (this._groupsLoading) { this._groupsPending = true; return; }
            this._groupsLoading = true;
            this._groupsPending = false;
            this.getJson('/api/dashboard/groups').then(function (d) {
                self._groupsLoading = false;
                if (self._groupsPending) { self._groupsPending = false; self.scheduleGroups(); }
                if (d) {
                    self.renderGroups(d);
                } else if (!self._groupsRendered) {
                    self.renderGroupsMessage('fa-circle-exclamation', self.gl('noData', 'No data'));
                }
            }, function () { self._groupsLoading = false; });
        },

        renderGroupsMessage: function (icon, text) {
            var box = document.getElementById('dash-group-rows');
            if (!box) return;
            box.innerHTML = '<div class="dg-placeholder"><i class="fas ' + icon + '"></i><span>' +
                this.esc(text) + '</span></div>';
        },

        renderGroups: function (d) {
            var box = document.getElementById('dash-group-rows');
            if (!box) return;
            this._groupsRendered = true;

            var dateEl = document.getElementById('dash-groups-date');
            if (dateEl) dateEl.textContent = d.date ? String(d.date) : '';

            var groups = d.groups || [];
            if (!groups.length) {
                this.renderGroupsMessage('fa-layer-group', this.gl('noData', 'No data'));
                return;
            }
            var self = this;
            var html = groups.map(function (g) { return self.groupRowHtml(g, false); }).join('');
            if (d.totals) {
                html += this.groupRowHtml({ key: 'all', name: this.gl('allGroups', 'All groups'), kpis: d.totals }, true);
            }
            box.innerHTML = html;
            this.bindGroupTiles(box);
        },

        groupRowHtml: function (g, isAll) {
            var k = g.kpis || {};
            var key = (g.key != null && g.key !== '') ? String(g.key) : (g.groupId != null ? String(g.groupId) : 'none');
            var name = isAll ? g.name : (g.name || this.gl('noGroup', 'No group'));
            var style = '';
            if (!isAll) {
                var c = GROUP_PALETTE[((g.colorIndex || 0) % GROUP_PALETTE.length + GROUP_PALETTE.length) % GROUP_PALETTE.length];
                style = ' style="--dg-bg:' + c.bg + ';--dg-accent:' + c.accent + ';"';
            }
            var total = k.total || 0;

            var head =
                '<div class="dg-head">' +
                    '<span class="dg-name"><i class="fas ' + (isAll ? 'fa-sitemap' : 'fa-people-group') + '"></i>' +
                        '<span>' + this.esc(name) + '</span></span>' +
                    '<span class="dg-chip"><i class="fas fa-users"></i>' + this.esc(total + ' ' + this.gl('employeesShort', 'employees')) + '</span>' +
                    (!isAll && g.shiftName
                        ? '<span class="dg-chip"><i class="fas fa-business-time"></i>' + this.esc(this.gl('shift', 'Shift') + ': ' + g.shiftName) + '</span>'
                        : '') +
                    '<a class="dg-report-link" href="' + this.esc(this.reportUrl(key, 'total')) + '">' +
                        '<i class="fas fa-file-lines"></i><span>' + this.esc(this.gl('groupReport', 'Group report')) + '</span></a>' +
                '</div>';

            var self = this;
            var tiles = STATUS_TILES.map(function (t) {
                var count = k[t.key] || 0;
                var pct = k[t.key + 'Pct'] || 0;
                var label = self.statusLabel(t.key);
                var sub = t.key === 'total' ? '&nbsp;' : self.esc(pct + '% ' + self.gl('ofTotal', 'of total'));
                return '<a class="kpi-card kpi-sm ' + t.cls + ' kpi-clickable" role="button"' +
                    ' href="' + self.esc(self.reportUrl(key, t.key)) + '"' +
                    ' data-status="' + t.key + '" data-group="' + self.esc(key) + '"' +
                    ' title="' + self.esc(name + ' - ' + label) + '"' +
                    ' aria-label="' + self.esc(name + ' - ' + label + ': ' + count) + '">' +
                    '<div class="kpi-icon"><i class="fas ' + t.icon + '"></i></div>' +
                    '<div class="kpi-body">' +
                        '<p class="kpi-label">' + self.esc(label) + '</p>' +
                        '<h3 class="kpi-number">' + self.esc(count) + '</h3>' +
                        '<div class="kpi-sub">' + sub + '</div>' +
                    '</div></a>';
            }).join('');

            return '<div class="dg-row' + (isAll ? ' dg-row--all' : '') + '" data-group="' + this.esc(key) + '"' + style + '>' +
                head + '<div class="dg-tiles">' + tiles + '</div></div>';
        },

        // Tiles are real links (click / Enter navigate natively); role=button users also expect Space.
        bindGroupTiles: function (box) {
            if (box._dgBound) return;
            box._dgBound = true;
            box.addEventListener('keydown', function (e) {
                var tile = e.target && e.target.closest ? e.target.closest('a.kpi-sm') : null;
                if (!tile) return;
                if (e.key === ' ' || e.key === 'Spacebar') {
                    e.preventDefault();
                    window.location.href = tile.getAttribute('href');
                }
            });
        },

        renderStatus: function (rs) {
            this.updateStatusDonut(rs.present || 0, rs.late || 0, rs.absent || 0, rs.onLeave || 0);
            var total = (this.overview && this.overview.kpis) ? this.overview.kpis.totalEmployees : 0;
            var attendedPct = total > 0 ? Math.round(((rs.present || 0) + (rs.late || 0)) / total * 100) : 0;
            var att = document.getElementById('dash-attention');
            var txt = document.getElementById('dash-attention-text');
            if (att && txt) {
                if (total === 0 || attendedPct < 50) {
                    att.style.display = 'flex';
                    txt.textContent = this.tr('dashAttentionAttendance', 'Attention: Your organization has {0}% attendance today.').replace('{0}', attendedPct);
                } else {
                    att.style.display = 'none';
                }
            }
        },

        updateStatusDonut: function (present, late, absent, onLeave) {
            var total = (present || 0) + (late || 0) + (absent || 0) + (onLeave || 0);
            var placeholder = total === 0;
            var labels = placeholder ? ['—'] : [this.tr('dashPresent', 'Present'), this.tr('dashAbsent', 'Absent'), this.tr('dashLate', 'Late'), this.tr('dashOnLeave', 'On Leave')];
            var data = placeholder ? [1] : [present, absent, late, onLeave];
            var colors = placeholder ? ['#e9ecef'] : [PALETTE.present, PALETTE.absent, PALETTE.late, PALETTE.onLeave];

            // Update in place when possible — live stats arrive every couple of seconds, so a
            // destroy/recreate on each tick would flicker.
            var ch = this.charts['chart-realtime-status'];
            if (ch) {
                ch.data.labels = labels;
                ch.data.datasets[0].data = data;
                ch.data.datasets[0].backgroundColor = colors;
                if (ch.options.plugins && ch.options.plugins.tooltip) ch.options.plugins.tooltip.enabled = !placeholder;
                ch.update();
                return;
            }
            this.makeChart('chart-realtime-status', {
                type: 'doughnut',
                data: { labels: labels, datasets: [{ data: data, backgroundColor: colors, borderWidth: 0 }] },
                options: {
                    cutout: '62%',
                    plugins: { legend: { position: 'right' }, tooltip: { enabled: !placeholder } }
                }
            });
        },

        loadSeries: function () {
            var self = this;
            var sel = document.getElementById('dash-series-period');
            var period = (sel && sel.value) || 'week';
            this.getJson('/api/dashboard/attendance-series?period=' + period).then(function (d) {
                if (!d) return;
                self.makeChart('chart-attendance-overview', {
                    type: 'line',
                    data: {
                        labels: d.labels,
                        datasets: [
                            self.lineDs(self.tr('dashPresent', 'Present'), d.present, PALETTE.present),
                            self.lineDs(self.tr('dashAbsent', 'Absent'), d.absent, PALETTE.absent),
                            self.lineDs(self.tr('dashLate', 'Late'), d.late, PALETTE.late)
                        ]
                    },
                    options: {
                        interaction: { mode: 'index', intersect: false },
                        plugins: { legend: { position: 'bottom' } },
                        scales: { y: { beginAtZero: true, ticks: { precision: 0 } } }
                    }
                });
            });
        },

        lineDs: function (label, data, color) {
            return { label: label, data: data, borderColor: color, backgroundColor: color, tension: 0.35, pointRadius: 3, pointBackgroundColor: '#fff', pointBorderColor: color, borderWidth: 2, fill: false };
        },

        loadOvertime: function () {
            var self = this;
            var deptSel = document.getElementById('dash-ot-dept');
            var dept = (deptSel && deptSel.value) || 'all';
            this.getJson('/api/dashboard/overtime?period=week&department=' + encodeURIComponent(dept)).then(function (d) {
                if (!d) return;
                self.fillDeptDropdown(d.departments || []);
                self.makeChart('chart-overtime', {
                    type: 'bar',
                    data: { labels: d.labels, datasets: [{ label: self.tr('dashHrs', 'Hrs'), data: d.hours, backgroundColor: PALETTE.overtime, borderRadius: 4, maxBarThickness: 32 }] },
                    options: {
                        plugins: { legend: { display: false } },
                        scales: { y: { beginAtZero: true, title: { display: true, text: self.tr('dashHrs', 'Hrs') } } }
                    }
                });
            });
        },

        fillDeptDropdown: function (departments) {
            if (this._deptFilled) return;
            var sel = document.getElementById('dash-ot-dept');
            if (!sel) return;
            departments.forEach(function (name) {
                var opt = document.createElement('option');
                opt.value = name; opt.textContent = name;
                sel.appendChild(opt);
            });
            this._deptFilled = true;
        },

        loadLeave: function () {
            var self = this;
            var sel = document.getElementById('dash-leave-period');
            var period = (sel && sel.value) || 'week';
            this.getJson('/api/dashboard/leave-overview?period=' + period).then(function (d) {
                var types = (d && d.types) || [];
                var empty = document.getElementById('leave-empty');
                var canvas = document.getElementById('chart-leave');
                var wrap = canvas ? canvas.closest('.chart-wrap') : null;
                if (!types.length) {
                    if (self.charts['chart-leave']) { try { self.charts['chart-leave'].destroy(); } catch (e) {} delete self.charts['chart-leave']; }
                    if (wrap) wrap.style.display = 'none';
                    if (empty) empty.style.display = 'flex';
                    return;
                }
                if (wrap) wrap.style.display = '';
                if (empty) empty.style.display = 'none';
                self.makeChart('chart-leave', {
                    type: 'pie',
                    data: {
                        labels: types.map(function (x) { return x.name; }),
                        datasets: [{ data: types.map(function (x) { return x.count; }), backgroundColor: types.map(function (x, i) { return LEAVE_COLORS[i % LEAVE_COLORS.length]; }), borderWidth: 0 }]
                    },
                    options: { plugins: { legend: { position: 'right' } } }
                });
            });
        },

        renderDepartment: function (list) {
            this.stackedBar('chart-department', list, function (x) { return x.department; });
        },

        renderShift: function (list) {
            this.stackedBar('chart-shift', list, function (x) { return x.shift; });
        },

        stackedBar: function (canvasId, list, labelFn) {
            if (!list.length) {
                if (this.charts[canvasId]) { try { this.charts[canvasId].destroy(); } catch (e) {} delete this.charts[canvasId]; }
                return;
            }
            var present = list.map(function (x) { return x.present; });
            var remaining = list.map(function (x) { return Math.max(0, (x.total || 0) - (x.present || 0)); });
            this.makeChart(canvasId, {
                type: 'bar',
                data: {
                    labels: list.map(labelFn),
                    datasets: [
                        { label: this.tr('dashPresent', 'Present'), data: present, backgroundColor: PALETTE.present, stack: 's', borderRadius: 3 },
                        { label: this.tr('dashAbsent', 'Absent'), data: remaining, backgroundColor: PALETTE.remaining, stack: 's', borderRadius: 3 }
                    ]
                },
                options: {
                    indexAxis: 'y',
                    plugins: { legend: { position: 'bottom' } },
                    scales: { x: { stacked: true, beginAtZero: true, ticks: { precision: 0 } }, y: { stacked: true } }
                }
            });
        },

        renderTopLate: function (list) {
            var container = document.getElementById('top-late-list');
            if (!container) return;
            if (!list.length) {
                container.innerHTML = '<div class="dash-empty success"><i class="fas fa-circle-check"></i><span>' +
                    this.esc(this.tr('dashNoLateArrivals', 'No late arrivals today!')) + '</span></div>';
                return;
            }
            var self = this;
            container.innerHTML = list.map(function (p) {
                var name = self.esc(self.lname(p.name, p.nameKurdish));
                var sub = self.esc([p.employeeId, p.department].filter(Boolean).join(' · '));
                var when = self.esc(self.ftime(p.checkIn));
                var avatar = p.photoUrl ? '<img src="' + self.esc(p.photoUrl) + '" alt="">' : '<i class="fas fa-user"></i>';
                return '<div class="dash-person-row"><div class="avatar">' + avatar + '</div>' +
                    '<div class="meta"><div class="name">' + name + '</div><div class="sub">' + sub + '</div></div>' +
                    '<div class="when">' + when + '</div></div>';
            }).join('');
        },

        renderDocExpiry: function (doc) {
            this.set('doc-expiry-today', doc.today || 0);
            this.set('doc-expiry-week', doc.week || 0);
            this.set('doc-expiry-month', doc.month || 0);
        },

        // Placeholder widgets: only replace the empty state when real data arrives.
        renderList: function (containerId, list) {
            if (!list || !list.length) return;
            var container = document.getElementById(containerId);
            if (!container) return;
            var self = this;
            container.innerHTML = list.map(function (item) {
                return '<div class="dash-person-row"><div class="meta"><div class="name">' +
                    self.esc(item.name || item.title || '') + '</div><div class="sub">' +
                    self.esc(item.detail || item.date || '') + '</div></div></div>';
            }).join('');
        },

        makeChart: function (canvasId, config) {
            var canvas = document.getElementById(canvasId);
            if (!canvas || !window.Chart) return null;
            if (this.charts[canvasId]) { try { this.charts[canvasId].destroy(); } catch (e) {} }
            config.options = Object.assign({ responsive: true, maintainAspectRatio: false }, config.options || {});
            this.charts[canvasId] = new Chart(canvas, config);
            return this.charts[canvasId];
        }
    };

    window.HrDashboard = HrDashboard;

    // Fallback: if app.js has already constructed the global app by the time this loads.
    if (window.app && (location.pathname === '/' || location.pathname === '/dashboard')) {
        try { HrDashboard.init(window.app); } catch (e) {}
    }
})();
