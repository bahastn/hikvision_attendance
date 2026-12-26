// Hikvision Attendance Admin - Main JavaScript

class AttendanceApp {
    constructor() {
        this.stompClient = null;
        this.connected = false;
        this.reconnectAttempts = 0;
        this.maxReconnectAttempts = 5;
        this.currentPage = window.location.pathname;
        this.t = window.i18n || {}; // Translation strings injected from Thymeleaf
        this.init();
    }

    /** Escape text before putting it into innerHTML. */
    escapeHtml(value) {
        return String(value ?? '')
            .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
    }

    /** UI hint only (hide buttons); the server checks every request. */
    can(module, action) {
        const user = window.currentUser || {};
        if (user.superAdmin) return true;
        return !!(user.permissions && user.permissions[module] && user.permissions[module][action]);
    }

    // Helper to get translation
    translate(key, fallback) {
        return this.t[key] || fallback || key;
    }

    /** Display a name in the current UI language, falling back to the other language. */
    localizedName(englishName, kurdishName, fallback = '-') {
        const english = englishName && String(englishName).trim() ? englishName : '';
        const kurdish = kurdishName && String(kurdishName).trim() ? kurdishName : '';
        const primary = this.t.isRTL ? kurdish : english;
        const secondary = this.t.isRTL ? english : kurdish;
        return primary || secondary || fallback || '-';
    }

    /** Display name for employee and attendance-shaped objects. */
    displayName(emp) {
        if (!emp) return '-';
        return this.localizedName(
            emp.fullName || emp.employeeName || emp.name,
            emp.fullNameKurdish || emp.employeeNameKurdish || emp.nameKurdish
        );
    }

    /** Search both languages regardless of which one is currently displayed. */
    employeeSearchText(emp) {
        if (!emp) return '';
        return [
            emp.employeeId, emp.fullName, emp.fullNameKurdish,
            emp.employeeName, emp.employeeNameKurdish, emp.name, emp.nameKurdish
        ].filter(value => value && String(value).trim()).join(' ').toLocaleLowerCase();
    }

    init() {
        this.connectWebSocket();
        this.initNavigation();
        this.initTooltips();
        this.startSyncIndicator();
        this.initSidebar();

        // Page-specific initialization
        if (this.currentPage === '/' || this.currentPage === '/dashboard') {
            this.initDashboard();
        } else if (this.currentPage === '/attendance') {
            this.initAttendancePage();
        } else if (this.currentPage === '/employees') {
            this.initEmployeesPage();
        } else if (this.currentPage === '/settings') {
            this.initSettingsPage();
        } else if (this.currentPage === '/face-library') {
            this.initFaceLibraryPage();
        } else if (this.currentPage === '/camera-photos' || this.currentPage === '/camera-sync') {
            this.initCameraPhotosPage();
        } else if (this.currentPage === '/cameras') {
            this.initCamerasPage();
        } else if (this.currentPage === '/live-view') {
            this.initLiveViewPage();
        } else if (this.currentPage === '/leaves') {
            this.initLeavesPage();
        } else if (this.currentPage === '/leave-types') {
            this.initLeaveTypesPage();
        } else if (this.currentPage === '/groups') {
            this.initGroupsPage();
        } else if (this.currentPage === '/shifts') {
            this.initShiftsPage();
        } else if (this.currentPage === '/shift-rules') {
            this.initShiftRulesPage();
        } else if (this.currentPage === '/shift-schedule') {
            this.initShiftSchedulePage();
        }
    }

    // ==================== SIDEBAR TOGGLE ====================
    initSidebar() {
        // Restore sidebar state from localStorage
        const collapsed = localStorage.getItem('sidebarCollapsed') === 'true';
        const sidebar = document.getElementById('sidebar');
        const mainContent = document.getElementById('main-content');
        if (collapsed && sidebar) {
            sidebar.classList.add('collapsed');
            if (mainContent) {
                const isRTL = document.documentElement.getAttribute('dir') === 'rtl';
                if (isRTL) {
                    mainContent.style.marginRight = '60px';
                } else {
                    mainContent.style.marginLeft = '60px';
                }
            }
        }
    }

    toggleSidebar() {
        const sidebar = document.getElementById('sidebar');
        const mainContent = document.getElementById('main-content');
        if (sidebar) {
            sidebar.classList.toggle('collapsed');
            const isCollapsed = sidebar.classList.contains('collapsed');
            localStorage.setItem('sidebarCollapsed', isCollapsed);
            // Also toggle main-content margin directly for reliability
            if (mainContent) {
                const isRTL = document.documentElement.getAttribute('dir') === 'rtl';
                if (isCollapsed) {
                    if (isRTL) {
                        mainContent.style.marginRight = '60px';
                        mainContent.style.marginLeft = '';
                    } else {
                        mainContent.style.marginLeft = '60px';
                        mainContent.style.marginRight = '';
                    }
                } else {
                    mainContent.style.marginLeft = '';
                    mainContent.style.marginRight = '';
                }
            }
        }
    }

    // ==================== WEBSOCKET ====================
    connectWebSocket() {
        const socket = new SockJS('/ws-attendance');
        this.stompClient = Stomp.over(socket);

        this.stompClient.connect({},
            (frame) => {
                console.log('WebSocket Connected: ' + frame);
                this.connected = true;
                this.reconnectAttempts = 0;
                this.updateConnectionStatus(true);

                // Subscribe to topics
                // Per-user queues: the server only sends events for employee groups this user may see.
                this.stompClient.subscribe('/user/queue/stats', (message) => {
                    this.handleStatsUpdate(JSON.parse(message.body));
                });

                this.stompClient.subscribe('/user/queue/detection', (message) => {
                    this.handleNewDetection(JSON.parse(message.body));
                });

                this.stompClient.subscribe('/user/queue/camera', (message) => {
                    this.handleCameraStatus(JSON.parse(message.body));
                });
            },
            (error) => {
                console.error('WebSocket Error: ', error);
                this.connected = false;
                this.updateConnectionStatus(false);
                this.reconnectWebSocket();
            }
        );
    }

    reconnectWebSocket() {
        if (this.reconnectAttempts < this.maxReconnectAttempts) {
            this.reconnectAttempts++;
            console.log(`Reconnecting... Attempt ${this.reconnectAttempts}`);
            setTimeout(() => this.connectWebSocket(), 3000);
        }
    }

    updateConnectionStatus(connected) {
        const dotEl = document.getElementById('status-dot');
        const textEl = document.getElementById('connection-text');
        if (dotEl) {
            dotEl.className = connected ? 'status-dot' : 'status-dot offline';
        }
        if (textEl) {
            textEl.textContent = connected
                ? this.translate('connected', 'Connected')
                : this.translate('disconnected', 'Disconnected');
        }
    }

    handleAttendanceUpdate(message) {
        console.log('Attendance update:', message);
        this.showToast(`${this.displayName(message)} - ${message.status}`, 'info');
        this.refreshCurrentData();
    }

    handleStatsUpdate(stats) {
        console.log('Stats update:', stats);
        this.updateStatsDisplay(stats);
        document.dispatchEvent(new CustomEvent('attendance:stats', { detail: stats }));
    }

    handleNewDetection(detection) {
        console.log('New detection:', detection);
        this.showToast(
            `${this.translate('detected', 'Detected')}: ${this.displayName(detection)} (${this.directionLabel(this.directionOf(detection))})`,
            'success'
        );
        this.addDetectionToTable(detection);
        this.addLiveDetection(detection);
        this.addRealtimeAttendance(detection);
        document.dispatchEvent(new CustomEvent('attendance:detection', { detail: detection }));
    }

    handleCameraStatus(status) {
        console.log('Camera status:', status);
        this.showToast(`${this.translate('cameraStatus', 'Camera')} ${status.deviceId}: ${status.status}`, 'info');
    }

    // ==================== AJAX HELPERS ====================
    async ajaxGet(url) {
        try {
            const response = await fetch(url, {
                method: 'GET',
                headers: { 'Content-Type': 'application/json' }
            });
            return await response.json();
        } catch (error) {
            console.error('GET Error:', error);
            throw error;
        }
    }

    async ajaxPost(url, data) {
        try {
            const response = await fetch(url, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(data)
            });
            return await response.json();
        } catch (error) {
            console.error('POST Error:', error);
            throw error;
        }
    }

    async ajaxPut(url, data) {
        try {
            const response = await fetch(url, {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(data)
            });
            return await response.json();
        } catch (error) {
            console.error('PUT Error:', error);
            throw error;
        }
    }

    async ajaxDelete(url) {
        try {
            const response = await fetch(url, { method: 'DELETE' });
            return await response.json();
        } catch (error) {
            console.error('DELETE Error:', error);
            throw error;
        }
    }

    /** Multipart POST (file uploads). Let the browser set the Content-Type boundary. */
    async ajaxUpload(url, formData) {
        try {
            const response = await fetch(url, {
                method: 'POST',
                body: formData
            });
            return await response.json();
        } catch (error) {
            console.error('UPLOAD Error:', error);
            throw error;
        }
    }

    // ==================== DASHBOARD ====================
    // The HR dashboard is a self-contained module (static/js/dashboard.js, loaded inside the
    // dashboard fragment). It owns its own widgets, charts, draggable layout and polling, and
    // listens for the 'attendance:stats' / 'attendance:detection' events dispatched below.
    initDashboard() {
        if (window.HrDashboard) {
            window.HrDashboard.init(this);
        }
    }

    // ==================== SYNC WIDGETS ====================
    loadSyncWidgets() {
        // Load face match statistics
        fetch('/api/face-matches/stats')
            .then(response => response.json())
            .then(data => {
                if (data.success) {
                    document.getElementById('widget-new-matches').textContent = data.data.totalNew || 0;
                    document.getElementById('widget-24h-matches').textContent = data.data.last24Hours || 0;
                }
            })
            .catch(err => console.error('Error loading match stats:', err));

        // Load sync status
        fetch('/api/dashboard/sync-status')
            .then(response => response.json())
            .then(data => {
                if (data.success) {
                    document.getElementById('widget-pending-sync').textContent = data.data.pendingSyncCount || 0;
                    // Calculate synced count (total employees - pending)
                    const totalEmployees = parseInt(document.getElementById('stat-total-employees').textContent) || 0;
                    const pending = data.data.pendingSyncCount || 0;
                    document.getElementById('widget-synced').textContent = Math.max(0, totalEmployees - pending);
                    
                    // Update recent sync batches
                    if (data.data.recentBatches && data.data.recentBatches.length > 0) {
                        const container = document.getElementById('recent-sync-batches');
                        container.innerHTML = data.data.recentBatches.slice(0, 3).map(batch => 
                            `<div style="padding:5px;border-bottom:1px solid #eee;font-size:11px;">
                                <i class="fas fa-check-circle" style="color:var(--hk-success);"></i> ${batch}
                            </div>`
                        ).join('');
                    }
                }
            })
            .catch(err => console.error('Error loading sync status:', err));
    }

    // ==================== REAL-TIME ATTENDANCE PANEL ====================
    realtimeStatusClass(status) {
        const s = (status || '').toUpperCase();
        if (s === 'PRESENT') return 'ontime';
        if (s === 'LATE' || s === 'EARLY_LEAVE') return 'late';
        return 'neutral';
    }

    realtimeBadgeLabel(status) {
        const s = (status || '').toUpperCase();
        if (s === 'PRESENT') return this.translate('rtStatusOnTime', 'ON TIME');
        if (s === 'LATE') return this.translate('rtStatusLate', 'LATE');
        return this.getStatusLabel(s);
    }

    rtItemHtml(rec) {
        const cls = this.realtimeStatusClass(rec.status);
        const photo = rec.employeePhotoUrl
            ? `<img src="${rec.employeePhotoUrl}" class="rt-photo" alt="employee">`
            : `<div class="rt-photo rt-photo-empty"><i class="fas fa-user"></i></div>`;
        const capture = rec.faceImageUrl
            ? `<img src="${rec.faceImageUrl}" class="rt-photo" alt="capture">`
            : `<div class="rt-photo rt-photo-empty"><i class="fas fa-camera"></i></div>`;
        return `
            <div class="rt-photos">
                <div class="rt-photo-cap">${photo}<span>${this.translate('rtEmployee', 'Employee')}</span></div>
                <div class="rt-photo-cap">${capture}<span>${this.translate('rtCapture', 'Capture')}</span></div>
            </div>
            <div class="rt-info">
                <div class="rt-name">${this.escapeHtml(this.displayName(rec))}</div>
                <div class="rt-meta">${rec.employeeId} &bull; ${this.formatTime(this.eventTimeOf(rec))} &bull; ${this.directionBadge(this.directionOf(rec))} &bull; ${rec.similarityScore ? rec.similarityScore.toFixed(0) + '%' : '-'}</div>
            </div>
            <div class="rt-badge rt-${cls}">${this.realtimeBadgeLabel(rec.status)}</div>`;
    }

    async loadRealtimeAttendance() {
        try {
            const response = await this.ajaxGet('/api/attendance/today');
            if (response.success) {
                this.renderRealtimeAttendance(response.data);
            }
        } catch (e) {
            console.error('Failed to load real-time attendance:', e);
        }
    }

    renderRealtimeAttendance(records) {
        const container = document.getElementById('realtime-attendance');
        if (!container) return;
        if (!records || records.length === 0) {
            container.innerHTML = `<div style="padding:20px;text-align:center;color:var(--hk-text-muted);">${this.translate('waitingDetections', 'Waiting for detections...')}</div>`;
            return;
        }
        const sorted = [...records].sort((a, b) => new Date(b.checkIn) - new Date(a.checkIn));
        container.innerHTML = sorted
            .map(r => `<div class="rt-item rt-${this.realtimeStatusClass(r.status)}">${this.rtItemHtml(r)}</div>`)
            .join('');
    }

    addRealtimeAttendance(detection) {
        const container = document.getElementById('realtime-attendance');
        if (!container) return;
        const placeholder = container.querySelector('div[style*="text-align:center"]');
        if (placeholder) container.innerHTML = '';
        const item = document.createElement('div');
        item.className = `rt-item rt-new rt-${this.realtimeStatusClass(detection.status)}`;
        item.innerHTML = this.rtItemHtml({
            employeePhotoUrl: detection.employeePhotoUrl,
            faceImageUrl: detection.faceImageUrl,
            employeeName: detection.employeeName,
            employeeNameKurdish: detection.employeeNameKurdish,
            employeeId: detection.employeeId,
            checkIn: detection.checkIn || detection.timestamp,
            checkOut: detection.checkOut,
            eventTime: detection.timestamp,
            direction: detection.direction,
            similarityScore: detection.similarityScore,
            status: detection.status
        });
        container.prepend(item);
        while (container.children.length > 30) {
            container.removeChild(container.lastChild);
        }
    }

    async loadOnLeaveEmployees() {
        try {
            const response = await this.ajaxGet('/api/leaves/active-today');
            if (response.success) {
                this.renderOnLeaveList(response.data);
            }
        } catch (e) {
            console.error('Failed to load on-leave employees:', e);
        }
    }

    renderOnLeaveList(leaves) {
        const container = document.getElementById('on-leave-list');
        if (!container) return;

        if (leaves.length === 0) {
            container.innerHTML = `<div style="padding:20px;text-align:center;color:var(--hk-text-muted);">${this.translate('noOneOnLeave', 'No employees on leave')}</div>`;
            return;
        }

        const today = new Date();
        today.setHours(0, 0, 0, 0);

        container.innerHTML = leaves.map(leave => {
            const endDate = new Date(leave.endDate);
            endDate.setHours(0, 0, 0, 0);
            const diffTime = endDate - today;
            const daysRemaining = Math.ceil(diffTime / (1000 * 60 * 60 * 24));
            const typeLabel = this.escapeHtml(leave.leaveTypeName || leave.leaveTypeCode || '-');

            let remainingText;
            let remainingColor = 'var(--hk-info)';
            if (daysRemaining <= 0) {
                remainingText = this.translate('leaveLastDay', 'Last day');
                remainingColor = 'var(--hk-warning)';
            } else {
                remainingText = daysRemaining + ' ' + (daysRemaining > 1 ? this.translate('leaveDays', 'days') : this.translate('leaveDay', 'day'));
            }

            return `
            <div class="live-detection-item" style="padding:15px 20px;">
                <div class="face-thumb face-thumb-empty" style="width:42px;height:42px;">
                    <i class="fas fa-user"></i>
                </div>
                <div class="detection-info">
                    <div class="detection-name">${this.escapeHtml(this.displayName(leave))}</div>
                    <div class="detection-meta">
                        ${leave.employeeId} &bull; ${typeLabel}
                    </div>
                    <div class="detection-meta" style="margin-top:4px;">
                        <i class="fas fa-calendar"></i> ${this.formatDate(leave.startDate)} - ${this.formatDate(leave.endDate)}
                    </div>
                </div>
                <div style="text-align:center;flex-shrink:0;">
                    <div style="font-size:16px;font-weight:700;color:${remainingColor};">${remainingText}</div>
                    <div style="font-size:10px;color:var(--hk-text-muted);">${this.translate('leaveDaysRemaining', 'remaining')}</div>
                </div>
            </div>
        `;
        }).join('');
    }

    async loadDashboardStats() {
        try {
            // Load employee count
            const statsResponse = await this.ajaxGet('/api/attendance/stats');
            if (statsResponse.success) {
                const stats = statsResponse.data;
                document.getElementById('stat-total-employees').textContent = stats.totalEmployees || 0;
            }

            // Load today's attendance for detailed stats
            const attendanceResponse = await this.ajaxGet('/api/attendance/today');
            if (attendanceResponse.success) {
                this.calculateAndRenderAttendanceStats(attendanceResponse.data);
            }
        } catch (e) {
            console.error('Failed to load stats:', e);
        }
    }

    calculateAndRenderAttendanceStats(records) {
        const totalEmployees = parseInt(document.getElementById('stat-total-employees').textContent) || 0;
        const totalRecords = records.length;

        let present = 0, late = 0, checkedOut = 0, onTime = 0;
        let totalWorkSeconds = 0;
        let workHoursCount = 0;

        records.forEach(r => {
            const status = (r.status || '').toUpperCase();
            if (status === 'PRESENT') present++;
            if (status === 'LATE') late++;
            if (r.checkOut) checkedOut++;
            if (r.checkIn) {
                const checkInHour = new Date(r.checkIn).getHours();
                if (checkInHour < 9) onTime++;
            }
            if (r.workHours) {
                totalWorkSeconds += r.workHours * 3600;
                workHoursCount++;
            }
        });

        const absent = Math.max(0, totalEmployees - totalRecords);
        const attendanceRate = totalEmployees > 0 ? Math.round((totalRecords / totalEmployees) * 100) : 0;
        const presentPct = totalEmployees > 0 ? Math.round((present / totalEmployees) * 100) : 0;
        const latePct = totalEmployees > 0 ? Math.round((late / totalEmployees) * 100) : 0;
        const absentPct = totalEmployees > 0 ? Math.round((absent / totalEmployees) * 100) : 0;
        const avgHours = workHoursCount > 0 ? (totalWorkSeconds / workHoursCount / 3600).toFixed(1) : '-';

        // Update stat cards
        this.setText('stat-present', totalRecords);
        this.setText('stat-late', late);
        this.setText('stat-absent', absent);

        // Update summary numbers
        this.setText('summary-total', totalRecords);
        this.setText('summary-present-pct', presentPct + '%');
        this.setText('summary-late-pct', latePct + '%');
        this.setText('summary-absent-pct', absentPct + '%');

        // Update legend counts
        this.setText('legend-present-count', present);
        this.setText('legend-late-count', late);
        this.setText('legend-absent-count', absent);

        // Update summary bar widths
        this.setWidth('bar-present', presentPct);
        this.setWidth('bar-late', latePct);
        this.setWidth('bar-absent', absentPct);

        // Update mini stats
        this.setText('stat-checked-in', totalRecords);
        this.setText('stat-checked-out', checkedOut);
        this.setText('stat-on-time', onTime);
        this.setText('stat-avg-hours', avgHours !== '-' ? avgHours + 'h' : '-');

        // Update progress ring
        const circumference = 2 * Math.PI * 52; // r=52
        const ring = document.getElementById('attendance-ring');
        if (ring) {
            const offset = circumference - (attendanceRate / 100) * circumference;
            ring.style.strokeDashoffset = offset;
            const ringColor = attendanceRate >= 80 ? 'var(--hk-success)' : attendanceRate >= 50 ? 'var(--hk-warning)' : 'var(--hk-accent)';
            ring.style.stroke = ringColor;
        }
        this.setText('attendance-rate-text', attendanceRate + '%');
    }

    setText(id, value) {
        const el = document.getElementById(id);
        if (el) el.textContent = value;
    }

    setWidth(id, pct) {
        const el = document.getElementById(id);
        if (el) el.style.width = pct + '%';
    }

    async loadRecentDetections() {
        try {
            const response = await this.ajaxGet('/api/attendance/today');
            if (response.success) {
                this.renderDetectionList(response.data);
            }
        } catch (e) {
            console.error('Failed to load detections:', e);
        }
    }

    renderDetectionList(records) {
        const tbody = document.getElementById('recent-detections-body');
        if (!tbody) return;

        if (records.length === 0) {
            tbody.innerHTML = `<tr><td colspan="8" style="text-align:center;color:var(--hk-text-muted)">${this.translate('noAttendance', 'No attendance records yet')}</td></tr>`;
            return;
        }

        tbody.innerHTML = records.slice(0, 10).map(record => `
            <tr class="${record.direction === 'IN' ? 'new-record' : ''}">
                <td>${record.faceImageUrl
                    ? `<img src="${record.faceImageUrl}" class="face-thumb" alt="face">`
                    : '<div class="face-thumb face-thumb-empty"><i class="fas fa-user"></i></div>'}</td>
                <td>${record.employeeId}</td>
                <td>${this.escapeHtml(this.displayName(record))}</td>
                <td>${record.department || '-'}</td>
                <td>${this.formatTime(record.checkIn)}</td>
                <td>${record.checkOut ? this.formatTime(record.checkOut) : '-'}</td>
                <td><span class="badge badge-${record.status.toLowerCase()}">${this.getStatusLabel(record.status)}</span></td>
                <td>${record.similarityScore ? record.similarityScore.toFixed(1) + '%' : '-'}</td>
            </tr>
        `).join('');
    }

    getStatusLabel(status) {
        const key = 'status' + status.charAt(0).toUpperCase() + status.slice(1).toLowerCase();
        return this.translate(key, status);
    }

    /** Derived presence state for a record: IN_PROGRESS ("In work"), CHECKED_OUT ("Left work"), NONE. */
    workStateOf(record) {
        if (record && record.workState) return record.workState;
        if (record && record.checkOut) return 'CHECKED_OUT';
        if (record && record.checkIn) return 'IN_PROGRESS';
        return 'NONE';
    }

    workStateBadge(record) {
        const state = this.workStateOf(record);
        if (state === 'IN_PROGRESS') {
            return `<span class="badge badge-present"><i class="fas fa-person-walking-arrow-right"></i> ${this.translate('workStateInWork', 'In work')}</span>`;
        }
        if (state === 'CHECKED_OUT') {
            return `<span class="badge badge-leave"><i class="fas fa-right-from-bracket"></i> ${this.translate('workStateLeftWork', 'Left work')}</span>`;
        }
        return `<span class="badge badge-absent">${this.translate('workStateNone', '—')}</span>`;
    }

    /**
     * Badge naming who recognized a record: "Camera 87%", "InsightFace 72%", "Manual", "Review".
     * A missing source means an older row from the plain camera path, shown as Camera.
     */
    recognizerBadge(source, score) {
        const map = {
            CAMERA:      { cls: 'rec-camera',      key: 'badge.recognizer.camera',      label: 'Camera',      score: true },
            INSIGHTFACE: { cls: 'rec-insightface', key: 'badge.recognizer.insightface', label: 'InsightFace', score: true },
            MANUAL:      { cls: 'rec-manual',      key: 'badge.recognizer.manual',      label: 'Manual',      score: false },
            REVIEW:      { cls: 'rec-review',      key: 'badge.recognizer.review',      label: 'Review',      score: true }
        };
        const m = map[source] || map.CAMERA;
        let text = this.translate(m.key, m.label);
        if (m.score && typeof score === 'number') text += ' ' + Math.round(score) + '%';
        return `<span class="cp-rec ${m.cls}">${this.escapeHtml(text)}</span>`;
    }

    /** Direction of the latest camera event on a record / live detection: 'IN' or 'OUT'. */
    directionOf(record) {
        if (record && (record.direction === 'IN' || record.direction === 'OUT')) return record.direction;
        return record && record.checkOut ? 'OUT' : 'IN';
    }

    directionLabel(direction) {
        return direction === 'OUT'
            ? this.translate('cameraRoleOut', 'Check-out')
            : this.translate('cameraRoleIn', 'Check-in');
    }

    /** Translated Check-in / Check-out badge for a camera event. */
    directionBadge(direction) {
        return direction === 'OUT'
            ? `<span class="badge badge-late"><i class="fas fa-right-from-bracket"></i> ${this.directionLabel('OUT')}</span>`
            : `<span class="badge badge-present"><i class="fas fa-right-to-bracket"></i> ${this.directionLabel('IN')}</span>`;
    }

    /** When the latest event of a record happened: the check-out for an OUT, otherwise the check-in. */
    eventTimeOf(record) {
        if (!record) return null;
        if (this.directionOf(record) === 'OUT' && record.checkOut) return record.checkOut;
        return record.eventTime || record.checkIn;
    }

    /**
     * What a stored camera event (face match / capture) did to attendance: a Check-in or Check-out
     * badge, or why it changed nothing. Empty for events recorded before this link existed.
     */
    attendanceActionBadge(action) {
        switch (action) {
            case 'CHECK_IN': return this.directionBadge('IN');
            case 'CHECK_OUT': return this.directionBadge('OUT');
            case 'DUPLICATE': return `<span class="badge badge-leave">${this.translate('eventActionDuplicate', 'Repeat sighting')}</span>`;
            case 'PENDING_REVIEW': return `<span class="badge badge-leave">${this.translate('eventActionPendingReview', 'Awaiting review')}</span>`;
            case 'LOW_SIMILARITY': return `<span class="badge badge-absent">${this.translate('eventActionLowSimilarity', 'Low similarity')}</span>`;
            case 'NOT_RECOGNIZED': return `<span class="badge badge-absent">${this.translate('eventActionNotRecognized', 'Not recognized')}</span>`;
            case 'REJECTED': return `<span class="badge badge-absent">${this.translate('eventActionRejected', 'Rejected')}</span>`;
            default: return '';
        }
    }

    updateStatsDisplay(stats) {
        const presentEl = document.getElementById('stat-present');
        const absentEl = document.getElementById('stat-absent');
        const lateEl = document.getElementById('stat-late');

        if (presentEl) presentEl.textContent = stats.totalPresent || 0;
        if (absentEl) absentEl.textContent = stats.totalAbsent || 0;
        if (lateEl) lateEl.textContent = stats.totalLate || 0;
    }

    // ==================== ATTENDANCE PAGE ====================
    initAttendancePage() {
        this.loadAttendanceRecords();

        // Search handler
        const searchInput = document.getElementById('attendance-search');
        if (searchInput) {
            searchInput.addEventListener('input', () => this.applyAttendanceFilters());
        }

        // In work / Left work filter
        const stateFilter = document.getElementById('work-state-filter');
        if (stateFilter) {
            stateFilter.addEventListener('change', () => this.applyAttendanceFilters());
        }

        // Date filter
        const dateFilter = document.getElementById('date-filter');
        if (dateFilter) {
            dateFilter.addEventListener('change', (e) => {
                this.loadAttendanceByDate(e.target.value);
            });
        }

        // Auto-refresh
        setInterval(() => this.loadAttendanceRecords(), 2000);
    }

    async loadAttendanceRecords() {
        // Respect the date filter if the user picked a date
        const dateFilter = document.getElementById('date-filter');
        const selectedDate = dateFilter && dateFilter.value ? dateFilter.value : null;
        if (selectedDate) {
            await this.loadAttendanceByDate(selectedDate);
            return;
        }
        try {
            const response = await this.ajaxGet('/api/attendance/today');
            if (response.success) {
                this.renderAttendanceTable(response.data);
            }
        } catch (e) {
            console.error('Failed to load attendance:', e);
        }
    }

    async loadAttendanceByDate(date) {
        try {
            const response = await this.ajaxGet(`/api/attendance/date/${date}`);
            if (response.success) {
                this.renderAttendanceTable(response.data);
            }
        } catch (e) {
            console.error('Failed to load attendance by date:', e);
        }
    }

    renderAttendanceTable(records) {
        const tbody = document.getElementById('attendance-table-body');
        if (!tbody) return;

        if (records.length === 0) {
            tbody.innerHTML = `<tr><td colspan="11" style="text-align:center;color:var(--hk-text-muted)">${this.translate('noRecords', 'No records found')}</td></tr>`;
            this.renderWorkStateCounts(records);
            return;
        }

        tbody.innerHTML = records.map(record => {
            const name = this.displayName(record);
            const searchText = this.employeeSearchText(record);
            const status = record.status || 'PRESENT';
            return `
            <tr data-employee-id="${record.employeeId}" data-name="${this.escapeHtml(searchText)}"
                data-work-state="${this.workStateOf(record)}"${record.notes ? ` title="${this.escapeHtml(record.notes)}"` : ''}>
                <td>${record.employeeId}</td>
                <td>${this.escapeHtml(name)}</td>
                <td>${record.department || '-'}</td>
                <td>${record.attendanceDate}</td>
                <td>${this.formatTime(record.checkIn)}</td>
                <td>${record.checkOut ? this.formatTime(record.checkOut) : '-'}</td>
                <td>${record.workHours ? record.workHours.toFixed(2) + 'h' : '-'}</td>
                <td><span class="badge badge-${status.toLowerCase()}">${this.getStatusLabel(status)}</span></td>
                <td>${this.workStateBadge(record)}</td>
                <td>${this.recognizerBadge(record.recognitionSource, record.similarityScore)}</td>
                <td>
                    <button class="btn btn-sm btn-secondary btn-icon" onclick="app.manualCheckout(${record.id})"
                        ${record.checkOut ? 'disabled' : ''} title="${this.translate('checkOutAction', 'Check Out')}">
                        <i class="fas fa-sign-out-alt"></i>
                    </button>
                </td>
            </tr>
        `;
        }).join('');
        this.renderWorkStateCounts(records);
        // The table is redrawn on every refresh: put the search and the in work / left work filter back.
        this.applyAttendanceFilters();
    }

    /** "In work: N · Left work: M" summary next to the attendance filters. */
    renderWorkStateCounts(records) {
        const el = document.getElementById('work-state-counts');
        if (!el) return;
        const inWork = records.filter(r => this.workStateOf(r) === 'IN_PROGRESS').length;
        const left = records.filter(r => this.workStateOf(r) === 'CHECKED_OUT').length;
        el.innerHTML =
            `<span class="badge badge-present">${this.translate('workStateInWork', 'In work')}: ${inWork}</span> ` +
            `<span class="badge badge-leave">${this.translate('workStateLeftWork', 'Left work')}: ${left}</span>`;
    }

    /** Show only the attendance rows matching the search box and the in work / left work filter. */
    applyAttendanceFilters() {
        const searchInput = document.getElementById('attendance-search');
        const stateFilter = document.getElementById('work-state-filter');
        const lowerQuery = (searchInput && searchInput.value ? searchInput.value : '').toLowerCase();
        const state = stateFilter ? stateFilter.value : '';
        document.querySelectorAll('#attendance-table-body tr[data-employee-id]').forEach(row => {
            const empId = (row.getAttribute('data-employee-id') || '').toLowerCase();
            const name = row.getAttribute('data-name') || '';
            const matchesQuery = !lowerQuery || empId.includes(lowerQuery) || name.includes(lowerQuery);
            const matchesState = !state || row.getAttribute('data-work-state') === state;
            row.style.display = (matchesQuery && matchesState) ? '' : 'none';
        });
    }

    filterAttendanceTable() {
        this.applyAttendanceFilters();
    }

    async manualCheckout(recordId) {
        try {
            const response = await this.ajaxPost(`/api/attendance/manual-checkout/${recordId}`);
            if (response.success) {
                this.showToast(this.translate('checkOutSuccess', 'Check-out successful'), 'success');
                this.loadAttendanceRecords();
            } else {
                this.showToast(response.message, 'error');
            }
        } catch (e) {
            this.showToast(this.translate('checkOutFailed', 'Check-out failed'), 'error');
        }
    }

    /**
     * Sync attendance records from cameras for the selected date range.
     * Downloads all face-comparison matches from cameras and creates missing records.
     */
    async syncAttendanceFromCameras() {
        const dateFilter = document.getElementById('date-filter');
        const selectedDate = dateFilter && dateFilter.value ? dateFilter.value : new Date().toISOString().split('T')[0];
        
        // Show loading state
        const btn = document.querySelector('button[onclick*="syncAttendanceFromCameras"]');
        const originalText = btn ? btn.innerHTML : '';
        if (btn) {
            btn.disabled = true;
            btn.innerHTML = '<i class="fas fa-spinner fa-spin"></i> ' + this.translate('syncing', 'Syncing...');
        }

        try {
            // Sync for the selected date (or today if no date selected)
            const response = await this.ajaxPost(`/api/attendance/sync?startDate=${selectedDate}&endDate=${selectedDate}`);
            
            if (response.success) {
                const result = response.data;
                let message = this.translate('syncComplete', 'Sync completed');
                if (result.imported > 0) {
                    message += `: ${result.imported} ${this.translate('recordsImported', 'records imported')}`;
                }
                if (result.duplicates > 0) {
                    message += `, ${result.duplicates} ${this.translate('duplicatesSkipped', 'duplicates skipped')}`;
                }
                this.showToast(message, 'success');
                
                // Reload the attendance table
                this.loadAttendanceRecords();
            } else {
                this.showToast(response.message || this.translate('syncFailed', 'Sync failed'), 'error');
            }
        } catch (e) {
            console.error('Sync failed:', e);
            this.showToast(this.translate('syncFailed', 'Sync failed'), 'error');
        } finally {
            // Restore button state
            if (btn) {
                btn.disabled = false;
                btn.innerHTML = originalText;
            }
        }
    }

    addDetectionToTable(detection) {
        // Refresh the table to show new detection
        if (this.currentPage === '/attendance') {
            this.loadAttendanceRecords();
        } else if (this.currentPage === '/' || this.currentPage === '/dashboard') {
            this.loadRecentDetections();
        }
    }

    // ==================== LIVE VIEW PAGE ====================
    initLiveViewPage() {
        this.initLiveSnapshot();
        this.initLiveViewControls();
        this.loadTodayDetectionsForLiveView();
        // Poll for today's detections to populate the live list
        setInterval(() => this.loadTodayDetectionsForLiveView(), 2000);
    }

    // Refresh JPEG snapshots from the server — browsers can't play RTSP directly.
    initLiveSnapshot() {
        setInterval(() => {
            document.querySelectorAll('img.live-snapshot').forEach(img => {
                const base = img.dataset.src;
                if (!base) return;
                img.src = base + (base.includes('?') ? '&' : '?') + 't=' + Date.now();
            });
        }, 700);
    }

    // Tile resize slider + fullscreen camera viewer with camera switching.
    initLiveViewControls() {
        const tiles = Array.from(document.querySelectorAll('.camera-tile'));
        this.fsOverlay = document.getElementById('camera-fullscreen');
        if (!tiles.length || !this.fsOverlay) return;

        this.liveCameras = tiles.map(tile => ({
            name: tile.querySelector('.camera-tile-label span')?.textContent?.trim() || 'Camera',
            src: tile.querySelector('img.live-snapshot')?.dataset.src || ''
        }));
        this.fsIndex = 0;
        this.fsImg = document.getElementById('fullscreen-img');
        this.fsSelect = document.getElementById('fs-camera-select');

        // --- Resizable tiles ---
        const slider = document.getElementById('tile-size-slider');
        const applyTileSize = (value) => tiles.forEach(t => t.style.height = value + 'px');
        if (slider) {
            const saved = localStorage.getItem('liveViewTileSize');
            if (saved) {
                slider.value = saved;
                applyTileSize(saved);
            }
            slider.addEventListener('input', () => {
                applyTileSize(slider.value);
                localStorage.setItem('liveViewTileSize', slider.value);
            });
        }

        // --- Fullscreen viewer ---
        if (this.fsSelect) {
            this.fsSelect.innerHTML = this.liveCameras
                .map((cam, i) => `<option value="${i}">${cam.name}</option>`)
                .join('');
            this.fsSelect.addEventListener('change', () => this.showCameraFullscreen(parseInt(this.fsSelect.value, 10)));
        }

        tiles.forEach((tile, i) => {
            tile.querySelector('.tile-fullscreen-btn')?.addEventListener('click', (e) => {
                e.stopPropagation();
                this.openCameraFullscreen(i);
            });
        });

        document.getElementById('fs-close')?.addEventListener('click', () => this.closeCameraFullscreen());
        document.getElementById('fs-prev')?.addEventListener('click', () => this.stepCameraFullscreen(-1));
        document.getElementById('fs-next')?.addEventListener('click', () => this.stepCameraFullscreen(1));

        document.addEventListener('keydown', (e) => {
            if (this.fsOverlay.style.display === 'none') return;
            if (e.key === 'Escape') this.closeCameraFullscreen();
            else if (e.key === 'ArrowLeft') this.stepCameraFullscreen(-1);
            else if (e.key === 'ArrowRight') this.stepCameraFullscreen(1);
        });

        // Close the overlay when the user exits browser fullscreen (e.g. Esc)
        document.addEventListener('fullscreenchange', () => {
            if (!document.fullscreenElement && this.fsOverlay.style.display !== 'none') {
                this.fsOverlay.style.display = 'none';
            }
        });
    }

    openCameraFullscreen(index) {
        this.fsOverlay.style.display = 'flex';
        this.showCameraFullscreen(index);
        if (this.fsOverlay.requestFullscreen) {
            this.fsOverlay.requestFullscreen().catch(() => {});
        }
    }

    showCameraFullscreen(index) {
        if (!this.liveCameras.length) return;
        this.fsIndex = (index + this.liveCameras.length) % this.liveCameras.length;
        const cam = this.liveCameras[this.fsIndex];
        this.fsImg.dataset.src = cam.src;
        this.fsImg.src = cam.src + (cam.src.includes('?') ? '&' : '?') + 't=' + Date.now();
        const title = document.getElementById('fs-title');
        if (title) title.textContent = cam.name;
        if (this.fsSelect) this.fsSelect.value = this.fsIndex;
    }

    stepCameraFullscreen(step) {
        this.showCameraFullscreen(this.fsIndex + step);
    }

    closeCameraFullscreen() {
        if (document.fullscreenElement) {
            document.exitFullscreen().catch(() => {});
        }
        this.fsOverlay.style.display = 'none';
    }

    async loadTodayDetectionsForLiveView() {
        try {
            const response = await this.ajaxGet('/api/attendance/today');
            if (response.success) {
                this.renderLiveDetections(response.data.slice(0, 20));
            }
        } catch (e) {
            console.error('Failed to load live detections:', e);
        }
    }

    renderLiveDetections(records) {
        const container = document.getElementById('live-detections');
        if (!container) return;

        if (records.length === 0) {
            container.innerHTML = `<div style="padding:20px;text-align:center;color:var(--hk-text-muted);">${this.translate('waitingDetections', 'Waiting for detections...')}</div>`;
            return;
        }

        container.innerHTML = records.map(record => `
            <div class="live-detection-item">
                ${record.faceImageUrl
                    ? `<img src="${record.faceImageUrl}" class="face-thumb" alt="face">`
                    : '<div class="face-thumb face-thumb-empty"><i class="fas fa-user"></i></div>'}
                <div class="detection-info">
                    <div class="detection-name">${this.escapeHtml(this.displayName(record))}</div>
                    <div class="detection-meta">
                        ${record.employeeId} &bull; ${this.formatTime(this.eventTimeOf(record))} &bull; ${this.directionBadge(this.directionOf(record))}
                    </div>
                </div>
                <div class="detection-similarity">${record.similarityScore ? record.similarityScore.toFixed(0) + '%' : '-'}</div>
            </div>
        `).join('');
    }

    addLiveDetection(detection) {
        const container = document.getElementById('live-detections');
        if (!container) return;

        const placeholder = container.querySelector('div[style*="text-align:center"]');
        if (placeholder) container.innerHTML = '';

        const item = document.createElement('div');
        item.className = 'live-detection-item';
        item.innerHTML = `
            ${detection.faceImageUrl
                ? `<img src="${detection.faceImageUrl}" class="face-thumb" alt="face">`
                : '<div class="face-thumb face-thumb-empty"><i class="fas fa-user"></i></div>'}
            <div class="detection-info">
                <div class="detection-name">${this.escapeHtml(this.displayName(detection))}</div>
                <div class="detection-meta">
                    ${detection.employeeId} &bull; ${this.formatTime(detection.timestamp)} &bull; ${this.directionBadge(this.directionOf(detection))}
                </div>
            </div>
            <div class="detection-similarity">${detection.similarityScore ? detection.similarityScore.toFixed(0) + '%' : '-'}</div>
        `;
        container.prepend(item);

        // Keep only the newest 20
        while (container.children.length > 20) {
            container.removeChild(container.lastChild);
        }
    }

    // ==================== SETTINGS PAGE ====================
    /** Load and save the live face-similarity threshold (the other fields are display-only). */
    async initSettingsPage() {
        const input = document.getElementById('setting-similarity-threshold');
        if (!input) return;
        try {
            const response = await this.ajaxGet('/api/settings/recognition');
            if (response.success && response.data) {
                input.value = Math.round(Number(response.data.similarityThreshold));
            }
        } catch (e) {
            console.error('Failed to load settings:', e);
        }
        document.getElementById('btn-save-settings')?.addEventListener('click', async () => {
            const value = Number(input.value);
            if (!Number.isFinite(value) || value < 50 || value > 100) {
                this.showToast(this.translate('settingsThresholdRange', 'Similarity threshold must be between 50 and 100'), 'error');
                input.focus();
                return;
            }
            try {
                const response = await this.ajaxPut('/api/settings/recognition', { similarityThreshold: value });
                this.showToast(response.success
                    ? this.translate('settingsSaved', 'Settings saved')
                    : (response.message || this.translate('operationFailed', 'Operation failed')),
                    response.success ? 'success' : 'error');
            } catch (e) {
                this.showToast(this.translate('operationFailed', 'Operation failed'), 'error');
            }
        });
    }

    // ==================== EMPLOYEES PAGE ====================
    initEmployeesPage() {
        this.loadEmployees();

        document.getElementById('btn-add-employee')?.addEventListener('click', () => {
            this.openEmployeeModal();
        });

        document.getElementById('employee-form')?.addEventListener('submit', (e) => {
            e.preventDefault();
            this.saveEmployee();
        });

        // Warn while typing if the Employee ID is already used (debounced; add mode only).
        document.getElementById('emp-id')?.addEventListener('input', () => {
            clearTimeout(this.empIdCheckTimer);
            this.setEmployeeIdError(null);
            this.empIdCheckTimer = setTimeout(() => this.checkEmployeeIdAvailable(), 400);
        });

        document.getElementById('emp-photo')?.addEventListener('change', (e) => {
            this.previewEmployeePhoto(e.target.files[0]);
        });

        document.getElementById('employee-search')?.addEventListener('input', (e) => {
            this.filterEmployeesTable(e.target.value);
        });
    }

    async loadEmployees() {
        try {
            const response = await this.ajaxGet('/api/employees');
            if (response.success) {
                this.renderEmployeesTable(response.data);
            }
        } catch (e) {
            console.error('Failed to load employees:', e);
        }
    }

    renderEmployeesTable(employees) {
        const tbody = document.getElementById('employees-table-body');
        if (!tbody) return;

        tbody.innerHTML = employees.map(emp => `
            <tr data-name="${this.escapeHtml(this.employeeSearchText(emp))}">
                <td>${emp.employeeId}</td>
                <td>
                    ${emp.faceImageUrl
                        ? `<img src="${emp.faceImageUrl}" class="face-thumb" alt="face">`
                        : '<div class="face-thumb face-thumb-empty"><i class="fas fa-user"></i></div>'}
                </td>
                <td>${this.escapeHtml(this.displayName(emp))}</td>
                <td>${emp.groupName ? `<span class="badge badge-leave">${this.escapeHtml(emp.groupName)}</span>` : '-'}</td>
                <td><span class="badge badge-leave">${this.escapeHtml(this.translate('employeeCategory' + (emp.category || 'EMPLOYEE'), emp.category || 'EMPLOYEE'))}</span></td>
                <td>${emp.department || '-'}</td>
                <td>${emp.position || '-'}</td>
                <td>${emp.email || '-'}</td>
                <td>
                    <span class="badge ${emp.isActive ? 'badge-present' : 'badge-absent'}">
                        ${emp.isActive ? this.translate('active', 'Active') : this.translate('inactive', 'Inactive')}
                    </span>
                </td>
                <td>
                    ${emp.faceCameras && emp.faceCameras.length
                        ? emp.faceCameras.map(name => `<span class="badge badge-leave">${name}</span>`).join(' ')
                        : '-'}
                </td>
                <td>
                    <button class="btn btn-sm btn-secondary btn-icon" onclick="app.openCameraTargetsModal(${emp.id}, this.dataset.name)" data-name="${this.escapeHtml(this.displayName(emp))}" title="${this.translate('employees.manageCameras', 'Cameras')}">
                        <i class="fas fa-camera"></i>
                    </button>
                    <button class="btn btn-sm btn-secondary btn-icon" onclick="app.openFaceSamplesModal(${emp.id}, this.dataset.name)" data-name="${this.escapeHtml(this.displayName(emp))}" title="${this.translate('faceSamples.title', 'Face photos')}">
                        <i class="fas fa-images"></i>
                    </button>
                    <button class="btn btn-sm btn-secondary btn-icon" onclick="app.editEmployee(${emp.id})" title="${this.translate('editEmployee', 'Edit')}">
                        <i class="fas fa-edit"></i>
                    </button>
                    ${emp.isActive
                        ? `<button class="btn btn-sm btn-warning btn-icon" onclick="app.deactivateEmployee(${emp.id})" title="${this.translate('employees.deactivate', 'Deactivate')}">
                            <i class="fas fa-user-slash"></i>
                        </button>`
                        : `<button class="btn btn-sm btn-success btn-icon" onclick="app.activateEmployee(${emp.id})" title="${this.translate('employees.activate', 'Activate')}">
                            <i class="fas fa-user-check"></i>
                        </button>`}
                    <button class="btn btn-sm btn-secondary btn-icon" onclick="app.deleteEmployee(${emp.id})" title="${this.translate('deleteFailed', 'Delete')}">
                        <i class="fas fa-trash"></i>
                    </button>
                </td>
            </tr>
        `).join('');
    }

    filterEmployeesTable(query) {
        const lowerQuery = query.toLocaleLowerCase();
        document.querySelectorAll('#employees-table-body tr').forEach(row => {
            const searchText = row.getAttribute('data-name') || '';
            row.style.display = searchText.includes(lowerQuery) ? '' : 'none';
        });
    }

    async openEmployeeModal(employee = null) {
        const modal = document.getElementById('employee-modal');
        const title = document.getElementById('modal-title');
        const form = document.getElementById('employee-form');

        title.textContent = employee
            ? this.translate('editEmployee', 'Edit Employee')
            : this.translate('addEmployee', 'Add Employee');
        document.getElementById('employee-id-hidden').value = employee?.id || '';
        const empIdInput = document.getElementById('emp-id');
        empIdInput.value = employee?.employeeId || '';
        // The Employee ID is fixed once created (update ignores it), so lock it when editing.
        empIdInput.readOnly = !!employee;
        clearTimeout(this.empIdCheckTimer);
        this.setEmployeeIdError(null);
        document.getElementById('emp-name').value = employee?.fullName || '';
        document.getElementById('emp-name-kurdish').value = employee?.fullNameKurdish || '';
        document.getElementById('emp-dept').value = employee?.department || '';
        document.getElementById('emp-position').value = employee?.position || '';
        document.getElementById('emp-category').value = employee?.category || 'EMPLOYEE';
        document.getElementById('emp-email').value = employee?.email || '';
        document.getElementById('emp-phone').value = employee?.phone || '';
        await this.loadEmployeeGroupOptions(employee?.groupId || '');

        const photoInput = document.getElementById('emp-photo');
        if (photoInput) photoInput.value = '';
        const extraPhotosInput = document.getElementById('emp-extra-photos');
        if (extraPhotosInput) extraPhotosInput.value = '';
        this.setEmployeePhotoPreview(employee?.faceImageUrl || null);
        if (employee) {
            // When editing, pre-check only the cameras that already have the face,
            // so saving with a new photo does not push it to every camera.
            this.loadCameraCheckboxes('emp-cameras', await this.getEnrolledCameraIds(employee.id));
        } else {
            this.loadCameraCheckboxes('emp-cameras');
        }

        modal.classList.add('active');
    }

    /** Fill the Group select with the groups the user may see (server-filtered). */
    async loadEmployeeGroupOptions(selectedId) {
        const select = document.getElementById('emp-group');
        if (!select) return;
        if (!this.employeeGroupOptions) {
            try {
                const response = await this.ajaxGet('/api/groups/active');
                this.employeeGroupOptions = response.success ? response.data : [];
            } catch (e) {
                this.employeeGroupOptions = [];
            }
        }
        const placeholder = select.querySelector('option[value=""]');
        select.innerHTML = '';
        if (placeholder) select.appendChild(placeholder);
        this.employeeGroupOptions.forEach(g => {
            const opt = document.createElement('option');
            opt.value = g.id;
            opt.textContent = g.name;
            select.appendChild(opt);
        });
        select.value = selectedId ? String(selectedId) : '';
    }

    /** Show (message) or hide (null) the error under the Employee ID field. */
    setEmployeeIdError(message) {
        const input = document.getElementById('emp-id');
        const error = document.getElementById('emp-id-error');
        if (error) {
            if (message) error.textContent = message;
            error.style.display = message ? 'block' : 'none';
        }
        if (input) input.style.borderColor = message ? '#dc3545' : '';
    }

    /**
     * Ask the server whether the typed Employee ID is already used (any group, active or not,
     * case-insensitive). Returns true when it is free. Only checked when adding.
     */
    async checkEmployeeIdAvailable() {
        if (document.getElementById('employee-id-hidden').value) return true;
        const value = document.getElementById('emp-id').value.trim();
        if (!value) return true;
        try {
            const response = await this.ajaxGet(`/api/employees/exists?employeeId=${encodeURIComponent(value)}`);
            // Ignore a stale answer if the user kept typing.
            if (document.getElementById('emp-id').value.trim() !== value) return true;
            if (response.success && response.data === true) {
                this.setEmployeeIdError(this.translate('employeeIdExists', 'This Employee ID already exists'));
                return false;
            }
        } catch (e) {
            // Network problem: let the server-side check on save decide.
        }
        return true;
    }

    async saveEmployee() {
        const id = document.getElementById('employee-id-hidden').value;
        if (!id) {
            const empId = document.getElementById('emp-id').value.trim();
            if (!empId) {
                this.setEmployeeIdError(this.translate('employeeIdRequired', 'Employee ID is required'));
                return;
            }
            clearTimeout(this.empIdCheckTimer);
            if (!(await this.checkEmployeeIdAvailable())) {
                document.getElementById('emp-id').focus();
                return;
            }
        }
        const data = {
            employeeId: document.getElementById('emp-id').value.trim(),
            fullName: document.getElementById('emp-name').value,
            fullNameKurdish: document.getElementById('emp-name-kurdish').value,
            department: document.getElementById('emp-dept').value,
            position: document.getElementById('emp-position').value,
            category: document.getElementById('emp-category').value,
            email: document.getElementById('emp-email').value,
            phone: document.getElementById('emp-phone').value,
            groupId: document.getElementById('emp-group')?.value ? Number(document.getElementById('emp-group').value) : null
        };

        const photoInput = document.getElementById('emp-photo');
        const photoFile = photoInput && photoInput.files.length > 0 ? photoInput.files[0] : null;
        const cameraIds = this.getSelectedCameraIds('emp-cameras');

        try {
            let response;
            if (photoFile) {
                response = await this.saveEmployeeWithPhoto(id, data, photoFile, cameraIds);
            } else {
                response = id
                    ? await this.ajaxPut(`/api/employees/${id}`, data)
                    : await this.ajaxPost('/api/employees', data);
            }

            if (response.success) {
                this.showToast(
                    response.message
                        || (id ? this.translate('employeeUpdated', 'Employee updated') : this.translate('employeeCreated', 'Employee created')),
                    'success'
                );
                // Take the extra reference photos (sides, up/down, ...) before closing, so reopening the
                // form for the next employee while they upload cannot mix up the selections.
                const extraInput = document.getElementById('emp-extra-photos');
                const extraFiles = extraInput ? Array.from(extraInput.files || []) : [];
                if (extraInput) extraInput.value = '';
                const savedId = id || response.data?.id;
                this.closeModal('employee-modal');
                this.loadEmployees();
                if (extraFiles.length > 0 && savedId) {
                    const outcome = await this.uploadFaceSampleFiles(savedId, extraFiles, 'AUTO', false);
                    this.showToast(`${outcome.added} / ${extraFiles.length} ${this.translate('faceSamples.addedCount', 'photo(s) added')}`
                        + (outcome.failures.length ? ` — ${outcome.failures.join('; ')}` : ''),
                        outcome.added === extraFiles.length ? 'success' : 'error');
                }
            } else {
                this.showToast(response.message, 'error');
            }
        } catch (e) {
            this.showToast(this.translate('operationFailed', 'Operation failed'), 'error');
        }
    }

    /**
     * Save with a photo: create goes to /api/employees/with-face in one request;
     * update saves the fields first, then pushes the photo to the selected cameras.
     */
    async saveEmployeeWithPhoto(id, data, photoFile, cameraIds) {
        if (id) {
            const updateResponse = await this.ajaxPut(`/api/employees/${id}`, data);
            if (!updateResponse.success) {
                return updateResponse;
            }
        }
        const formData = new FormData();
        Object.entries(data).forEach(([key, value]) => formData.append(key, value ?? ''));
        formData.append('photo', photoFile);
        if (cameraIds.length > 0) {
            formData.append('cameraIds', cameraIds.join(','));
        }
        return await this.ajaxUpload(id ? `/api/employees/${id}/face` : '/api/employees/with-face', formData);
    }

    /** Show a local preview of the chosen employee photo file. */
    previewEmployeePhoto(file) {
        if (!file) {
            const input = document.getElementById('emp-photo');
            this.setEmployeePhotoPreview(input?.dataset?.currentUrl || null);
            return;
        }
        const reader = new FileReader();
        reader.onload = (e) => this.setEmployeePhotoPreview(e.target.result);
        reader.readAsDataURL(file);
    }

    /** Toggle between the employee photo image and the empty placeholder. */
    setEmployeePhotoPreview(url) {
        const preview = document.getElementById('emp-photo-preview');
        const placeholder = document.getElementById('emp-photo-placeholder');
        if (!preview || !placeholder) return;
        if (url) {
            preview.src = url;
            preview.style.display = '';
            placeholder.style.display = 'none';
        } else {
            preview.src = '';
            preview.style.display = 'none';
            placeholder.style.display = '';
        }
    }

    /** Camera ids where the employee's face is already enrolled (null when unknown). */
    async getEnrolledCameraIds(employeeId) {
        try {
            const response = await this.ajaxGet(`/api/employees/${employeeId}/camera-targets`);
            if (response.success) {
                return (response.data || []).filter(t => t.enrolled).map(t => String(t.cameraId));
            }
        } catch (e) {
            console.warn('Could not load enrolled cameras:', e);
        }
        return null;
    }

    /** Render active cameras as checkboxes into a container (by id). All checked by default;
     *  pass checkedIds (array of string ids) to control which ones start checked. */
    async loadCameraCheckboxes(containerId, checkedIds = null) {
        const container = document.getElementById(containerId);
        if (!container) return;
        try {
            const response = await this.ajaxGet('/api/cameras/active');
            const cameras = response.success ? (response.data || []) : [];
            const isChecked = (cam) => checkedIds === null || checkedIds.includes(String(cam.id));
            container.innerHTML = cameras.length > 0
                ? cameras.map(cam => `
                    <label class="camera-check-item">
                        <input type="checkbox" value="${cam.id}" ${isChecked(cam) ? 'checked' : ''}>
                        <span>${cam.cameraName}</span>
                    </label>
                `).join('')
                : `<div class="camera-check-empty">${this.translate('faceLibraryNoCameras', 'No active cameras')}</div>`;
        } catch (e) {
            container.innerHTML = `<div class="camera-check-empty">${this.translate('faceLibraryNoCameras', 'No active cameras')}</div>`;
        }
    }

    /** Ids of the checked cameras in a checkbox container (by id). */
    getSelectedCameraIds(containerId) {
        const container = document.getElementById(containerId);
        if (!container) return [];
        return Array.from(container.querySelectorAll('input[type="checkbox"]:checked'))
            .map(cb => cb.value);
    }

    // ==================== INSIGHTFACE STATUS & CALIBRATION ====================
    async loadInsightFaceStatus() {
        const card = document.getElementById('insightface-card');
        const el = document.getElementById('insightface-status');
        if (!card || !el) return;
        try {
            const response = await this.ajaxGet('/api/insightface/status');
            const s = response.success ? response.data : null;
            if (!s || !s.enabled) {
                card.style.display = 'none';
                return;
            }
            card.style.display = '';
            const c = s.config || {};
            const yes = this.translate('calibration.on', 'on');
            const no = this.translate('calibration.off', 'off');
            el.innerHTML = `
                <span class="badge ${s.available ? 'badge-present' : 'badge-absent'}">
                    ${s.available ? this.translate('calibration.serviceUp', 'Service running') : this.translate('calibration.serviceDown', 'Service not reachable')}
                </span>
                <span>${this.translate('calibration.employees', 'Employees')}: <b>${s.gallerySize}</b></span>
                <span>${this.translate('calibration.photos', 'Photos')}: <b>${s.sampleCount}</b></span>
                <span>${this.translate('calibration.high', 'High')}: <b>${c.highThreshold}</b></span>
                <span>${this.translate('calibration.low', 'Low')}: <b>${c.lowThreshold}</b></span>
                <span>${this.translate('calibration.margin', 'Margin')}: <b>${c.minMargin}</b></span>
                <span>${this.translate('calibration.learnReviews', 'Learn from reviews')}: <b>${c.learnFromReviews ? yes : no}</b></span>
                <span>${this.translate('calibration.autoLearn', 'Auto-learn')}: <b>${c.autoLearn ? yes : no}</b></span>
                <span>${this.translate('calibration.verify', 'Check camera matches')}: <b>${c.verifyCameraMatches ? yes : no}</b></span>`;
            this.setupRebuildButton();
        } catch (e) {
            card.style.display = 'none';
        }
    }

    /** Show and wire the "Rebuild InsightFace photos" button (FACE_RECOGNITION MODIFY), once. */
    setupRebuildButton() {
        const btn = document.getElementById('btn-rebuild-photos');
        if (!btn || !this.can || !this.can('FACE_RECOGNITION', 'MODIFY')) return;
        btn.style.display = '';
        if (!btn.dataset.wired) {
            btn.dataset.wired = '1';
            btn.addEventListener('click', () => this.rebuildInsightFacePhotos());
        }
        this.pollRebuildStatus(); // reflect a run already in progress (e.g. the startup backfill)
    }

    /** Start the rebuild and poll its progress/summary. */
    async rebuildInsightFacePhotos() {
        const btn = document.getElementById('btn-rebuild-photos');
        try {
            const resp = await this.ajaxPost('/api/insightface/backfill', {});
            if (!resp.success) {
                this.showToast(resp.message || 'Could not start the rebuild', 'error');
                return;
            }
            if (btn) btn.disabled = true;
            this.renderRebuildStatus(resp.data);
            this.pollRebuildStatus();
        } catch (e) {
            this.showToast('Could not start the rebuild: ' + e.message, 'error');
        }
    }

    pollRebuildStatus() {
        if (this._rebuildTimer) clearTimeout(this._rebuildTimer);
        const tick = async () => {
            let p = null;
            try {
                const resp = await this.ajaxGet('/api/insightface/backfill/status');
                p = resp.success ? resp.data : null;
            } catch (e) { /* ignore */ }
            this.renderRebuildStatus(p);
            if (p && p.running) {
                this._rebuildTimer = setTimeout(tick, 1500);
            } else {
                const btn = document.getElementById('btn-rebuild-photos');
                if (btn) btn.disabled = false;
                if (p) this.loadInsightFaceStatus(); // refresh the Employees/Photos counters
            }
        };
        tick();
    }

    renderRebuildStatus(p) {
        const box = document.getElementById('rebuild-status');
        if (!box) return;
        if (!p || (!p.running && !p.summary)) { box.style.display = 'none'; return; }
        box.style.display = '';
        const t = (k, f) => this.translate(k, f);
        if (p.running) {
            box.innerHTML = `<i class="fas fa-spinner fa-spin"></i> ${t('calibration.rebuilding', 'Rebuilding photos')} ${p.done || 0}/${p.total || 0}`;
            return;
        }
        const s = p.summary;
        const names = (list) => (list && list.length) ? ' — ' + this.escapeHtml(list.slice(0, 20).join(', ')) : '';
        let html = `<div><i class="fas fa-check" style="color:var(--hk-success)"></i> `
            + `${t('calibration.rebuildDone', 'Rebuild finished')}: `
            + `<b>${s.built}</b> ${t('calibration.rebuiltBuilt', 'built')}, `
            + `<b>${s.alreadyHad}</b> ${t('calibration.rebuiltHad', 'already had a photo')}</div>`;
        if (s.noPhoto) html += `<div style="color:var(--hk-text-muted)">${t('calibration.rebuiltNoPhoto', 'No photo anywhere')}: <b>${s.noPhoto}</b>${names(s.noPhotoNames)}</div>`;
        if (s.noFace) html += `<div style="color:var(--hk-text-muted)">${t('calibration.rebuiltNoFace', 'No face found')}: <b>${s.noFace}</b>${names(s.noFaceNames)}</div>`;
        if (s.failed) html += `<div style="color:var(--hk-danger)">${t('calibration.rebuiltFailed', 'Failed')}: <b>${s.failed}</b>${names(s.failedNames)}</div>`;
        box.innerHTML = html;
    }

    async runCalibration() {
        const out = document.getElementById('calibration-result');
        if (!out) return;
        out.innerHTML = `<div class="camera-check-empty">${this.translate('loading', 'Loading...')}</div>`;
        try {
            const response = await this.ajaxGet('/api/insightface/calibration');
            if (!response.success) throw new Error(response.message || 'Failed');
            this.renderCalibration(response.data);
        } catch (e) {
            out.innerHTML = `<div class="alert alert-warning">${(e.message || '').replace(/[<>&]/g, '')}</div>`;
        }
    }

    renderCalibration(r) {
        const out = document.getElementById('calibration-result');
        const pct = (v) => (v == null ? '-' : (Number(v) * 100).toFixed(Number(v) < 0.01 && Number(v) > 0 ? 2 : 1) + '%');
        const num = (v) => (v == null ? '-' : Number(v).toFixed(2));
        const maxBin = Math.max(1, ...r.histogram.map(b => Math.max(b.genuine, b.impostor)));
        const confidenceClass = r.confidence === 'HIGH' ? 'badge-present' : (r.confidence === 'MEDIUM' ? 'badge-late' : 'badge-absent');
        out.innerHTML = `
            <div class="calibration-summary">
                <div class="calibration-box">
                    <div class="calibration-label">${this.translate('calibration.recHigh', 'Recommended high threshold')}</div>
                    <div class="calibration-value">${num(r.recommendedHigh)}</div>
                    <div class="calibration-sub">${this.translate('calibration.current', 'current')} ${num(r.currentHigh)}</div>
                </div>
                <div class="calibration-box">
                    <div class="calibration-label">${this.translate('calibration.recLow', 'Recommended low threshold')}</div>
                    <div class="calibration-value">${num(r.recommendedLow)}</div>
                    <div class="calibration-sub">${this.translate('calibration.current', 'current')} ${num(r.currentLow)}</div>
                </div>
                <div class="calibration-box">
                    <div class="calibration-label">${this.translate('calibration.currentFar', 'Wrong person accepted at current high')}</div>
                    <div class="calibration-value">${pct(r.currentFar)}</div>
                    <div class="calibration-sub">${this.translate('calibration.currentFrr', 'Right person not auto-recorded')} ${pct(r.currentFrr)}</div>
                </div>
                <div class="calibration-box">
                    <div class="calibration-label">${this.translate('calibration.confidence', 'Confidence')}</div>
                    <div class="calibration-value"><span class="badge ${confidenceClass}">${r.confidence}</span></div>
                    <div class="calibration-sub">${r.genuine.count} ${this.translate('calibration.same', 'same-person')} / ${r.impostor.count} ${this.translate('calibration.different', 'different-person')}
                        &bull; ${r.reviewConfirmed + r.reviewRejected} ${this.translate('calibration.reviews', 'reviews')}</div>
                </div>
            </div>
            ${(r.notes || []).map(n => `<div class="alert alert-info calibration-note"><i class="fas fa-lightbulb"></i> ${String(n).replace(/[<>&]/g, '')}</div>`).join('')}
            <div class="calibration-legend">
                <span><i class="calibration-swatch genuine"></i> ${this.translate('calibration.same', 'same-person')}</span>
                <span><i class="calibration-swatch impostor"></i> ${this.translate('calibration.different', 'different-person')}</span>
            </div>
            <div class="calibration-histogram">
                ${r.histogram.map(b => `
                    <div class="calibration-bin" title="${num(b.from)}–${num(b.to)}: ${b.genuine} / ${b.impostor}">
                        <div class="calibration-bars">
                            <div class="calibration-bar impostor" style="height:${(b.impostor / maxBin) * 100}%"></div>
                            <div class="calibration-bar genuine" style="height:${(b.genuine / maxBin) * 100}%"></div>
                        </div>
                        <div class="calibration-tick">${(b.from * 100) % 10 === 0 ? num(b.from) : ''}</div>
                    </div>`).join('')}
            </div>
            <div class="table-container" style="margin-top:15px;">
                <table class="table">
                    <thead><tr>
                        <th>${this.translate('calibration.threshold', 'Threshold')}</th>
                        <th>${this.translate('calibration.far', 'Wrong person accepted')}</th>
                        <th>${this.translate('calibration.frr', 'Right person missed')}</th>
                        <th>${this.translate('calibration.rejectedAbove', 'Rejected reviews above')}</th>
                        <th>${this.translate('calibration.confirmedAbove', 'Confirmed reviews above')}</th>
                    </tr></thead>
                    <tbody>
                        ${r.table.map(row => `<tr class="${Math.abs(row.threshold - r.currentHigh) < 0.001 ? 'calibration-current' : ''}">
                            <td>${num(row.threshold)}</td><td>${pct(row.far)}</td><td>${pct(row.frr)}</td>
                            <td>${row.reviewsRejectedAbove}</td><td>${row.reviewsConfirmedAbove}</td></tr>`).join('')}
                    </tbody>
                </table>
            </div>`;
    }

    // ==================== EMPLOYEE FACE PHOTOS (InsightFace samples) ====================
    openFaceSamplesModal(employeeId, employeeName) {
        this.faceSamplesEmployeeId = employeeId;
        const nameEl = document.getElementById('face-samples-employee');
        if (nameEl) nameEl.textContent = employeeName || '';
        const input = document.getElementById('face-samples-input');
        if (input) input.value = '';
        const force = document.getElementById('face-samples-force');
        if (force) force.checked = false;
        const results = document.getElementById('face-samples-results');
        if (results) results.innerHTML = '';
        document.getElementById('face-samples-modal')?.classList.add('active');
        this.loadFaceSamples();
    }

    faceSampleSourceLabel(source) {
        const labels = {
            ENROLLED: this.translate('faceSamples.source.ENROLLED', 'Camera photo'),
            UPLOADED: this.translate('faceSamples.source.UPLOADED', 'Uploaded'),
            REVIEW_CONFIRMED: this.translate('faceSamples.source.REVIEW_CONFIRMED', 'Confirmed capture'),
            AUTO_LEARNED: this.translate('faceSamples.source.AUTO_LEARNED', 'Learned capture')
        };
        return labels[source] || source || '-';
    }

    async loadFaceSamples() {
        const grid = document.getElementById('face-samples-grid');
        const id = this.faceSamplesEmployeeId;
        if (!grid || !id) return;
        grid.innerHTML = `<div class="camera-check-empty">${this.translate('loading', 'Loading...')}</div>`;
        try {
            const response = await this.ajaxGet(`/api/employees/${id}/face-samples`);
            if (!response.success) throw new Error(response.message || 'Failed');
            const data = response.data || {};
            const enabled = !!data.enabled;
            const disabledEl = document.getElementById('face-samples-disabled');
            if (disabledEl) disabledEl.style.display = enabled ? 'none' : '';
            const uploadEl = document.getElementById('face-samples-upload');
            if (uploadEl) uploadEl.style.display = enabled ? '' : 'none';
            const samples = data.samples || [];
            this._faceSamples = samples;
            this.renderFacePoseSlots(samples);
            grid.innerHTML = samples.length > 0
                ? samples.map((s, i) => `
                    <div class="face-sample-card ${s.primary ? 'face-sample-primary' : ''}">
                        <img src="${s.imageUrl}" alt="" loading="lazy">
                        <div class="face-sample-body">
                            <span class="badge ${s.primary ? 'badge-present' : (s.source === 'UPLOADED' ? 'badge-leave' : 'badge-late')}">${this.faceSampleSourceLabel(s.source)}</span>
                            ${s.pose ? `<span class="badge face-sample-pose">${this.escapeHtml(this.facePoseLabel(s.pose))}</span>` : ''}
                            <div class="face-sample-meta">
                                ${s.qualityScore != null ? `${this.translate('faceSamples.quality', 'Quality')} ${Math.round(Number(s.qualityScore) * 100)}%` : ''}
                                ${s.matchScore != null ? ` &bull; ${this.translate('faceSamples.match', 'Match')} ${Math.round(Number(s.matchScore) * 100)}%` : ''}
                            </div>
                            <div class="face-sample-meta">${s.createdAt ? this.formatDate(s.createdAt) : ''}</div>
                        </div>
                        ${s.primary ? '' : `<button class="btn btn-sm btn-secondary face-sample-delete" onclick="app.deleteFaceSample(${i})" title="${this.translate('faceSamples.delete', 'Delete')}"><i class="fas fa-trash"></i></button>`}
                    </div>
                `).join('')
                : `<div class="camera-check-empty">${this.translate('faceSamples.none', 'No face photos yet')}</div>`;
        } catch (e) {
            grid.innerHTML = `<div class="camera-check-empty">${e.message || this.translate('operationFailed', 'Operation failed')}</div>`;
        }
    }

    faceSampleIssueText(result) {
        const key = `faceSamples.issue.${result.code}`;
        return this.t[key] ? `${this.t[key]} (${result.message})` : (result.message || result.code);
    }

    /**
     * Upload photos for an employee one per request, so each gets its own accept/reject answer.
     * pose: FRONT, LEFT, RIGHT, UP, DOWN, OTHER or AUTO. Shows per-file results in the Face photos
     * dialog when it is open. Returns { added, failures: ["file: reason", ...] }.
     */
    async uploadFaceSampleFiles(employeeId, files, pose = 'OTHER', force = false) {
        const resultsEl = document.getElementById('face-samples-results');
        // Show per-file results only in the Face photos dialog of this same employee (it may be
        // closed or reopened for someone else while the photos upload).
        const dialogShowsThisEmployee = () => resultsEl
            && document.getElementById('face-samples-modal')?.classList.contains('active')
            && String(this.faceSamplesEmployeeId) === String(employeeId);
        const lines = [];
        const failures = [];
        let added = 0;
        for (const file of files) {
            const formData = new FormData();
            formData.append('photos', file);
            formData.append('pose', pose);
            if (force) formData.append('force', 'true');
            let result;
            try {
                const response = await this.ajaxUpload(`/api/employees/${employeeId}/face-samples`, formData);
                result = (response.data && response.data[0]) || { accepted: false, code: 'ERROR', message: response.message };
            } catch (e) {
                result = { accepted: false, code: 'ERROR', message: e.message };
            }
            const name = file.name || '';
            if (result.accepted) {
                added++;
            } else {
                failures.push(`${name}: ${this.faceSampleIssueText(result)}`);
            }
            if (dialogShowsThisEmployee()) {
                const safeName = name.replace(/[<>&"]/g, '');
                const text = result.accepted
                    ? this.translate('faceSamples.added', 'Added')
                    : this.faceSampleIssueText(result).replace(/[<>&]/g, '');
                lines.push(`<div class="face-samples-result ${result.accepted ? 'ok' : 'fail'}">
                    <i class="fas ${result.accepted ? 'fa-check' : 'fa-xmark'}"></i> <b>${safeName}</b>: ${text}</div>`);
                resultsEl.innerHTML = lines.join('');
            }
        }
        return { added, failures };
    }

    /** "Other photos" upload in the Face photos dialog. */
    async uploadFaceSamples() {
        const input = document.getElementById('face-samples-input');
        const files = input ? Array.from(input.files || []) : [];
        await this.uploadFaceSamplesWithPose(files, 'OTHER', document.getElementById('face-samples-upload-btn'));
        if (input) input.value = '';
    }

    async uploadFaceSamplesWithPose(files, pose, button) {
        const id = this.faceSamplesEmployeeId;
        if (!id || files.length === 0) {
            this.showToast(this.translate('faceSamples.chooseFiles', 'Choose one or more photos first'), 'error');
            return;
        }
        // One upload at a time: the server's photo-limit and near-duplicate checks assume it.
        if (this._faceSampleUploadBusy) return;
        this._faceSampleUploadBusy = true;
        this.setFaceSampleUploadBusy(true, button);
        const force = document.getElementById('face-samples-force')?.checked;
        try {
            const { added } = await this.uploadFaceSampleFiles(id, files, pose, force);
            this.showToast(`${added} / ${files.length} ${this.translate('faceSamples.addedCount', 'photo(s) added')}`,
                added > 0 ? 'success' : 'error');
        } finally {
            this._faceSampleUploadBusy = false;
            this.setFaceSampleUploadBusy(false, button);
        }
        if (String(this.faceSamplesEmployeeId) === String(id)) this.loadFaceSamples();
    }

    /** Disable the angle slots and the upload button while photos are uploading. */
    setFaceSampleUploadBusy(busy, button) {
        if (button) button.disabled = busy;
        const uploadBtn = document.getElementById('face-samples-upload-btn');
        if (uploadBtn) uploadBtn.disabled = busy;
        document.querySelectorAll('#face-pose-slots .face-pose-slot').forEach(b => { b.disabled = busy; });
    }

    /** The angle slots shown in the Face photos dialog, in display order. */
    facePoseSlots() {
        return [
            { pose: 'FRONT', icon: 'fa-user', label: this.translate('faceSamples.pose.FRONT', 'Front') },
            { pose: 'LEFT', icon: 'fa-arrow-left', label: this.translate('faceSamples.pose.LEFT', 'Turned left') },
            { pose: 'RIGHT', icon: 'fa-arrow-right', label: this.translate('faceSamples.pose.RIGHT', 'Turned right') },
            { pose: 'UP', icon: 'fa-arrow-up', label: this.translate('faceSamples.pose.UP', 'Looking up') },
            { pose: 'DOWN', icon: 'fa-arrow-down', label: this.translate('faceSamples.pose.DOWN', 'Looking down') }
        ];
    }

    facePoseLabel(pose) {
        if (!pose) return '';
        const slot = this.facePoseSlots().find(s => s.pose === pose);
        return slot ? slot.label : this.translate('faceSamples.pose.OTHER', 'Other');
    }

    /** One card per angle: the newest photo of that angle (or an empty "add" card) and a count. */
    renderFacePoseSlots(samples) {
        const container = document.getElementById('face-pose-slots');
        if (!container) return;
        container.innerHTML = this.facePoseSlots().map(slot => {
            const ofPose = samples.filter(s => s.pose === slot.pose);
            const latest = ofPose[ofPose.length - 1];
            return `
                <button type="button" class="face-pose-slot ${latest ? 'filled' : ''}" onclick="app.pickFacePosePhoto('${slot.pose}')"
                        title="${this.escapeHtml(slot.label)}">
                    ${latest
                        ? `<img src="${latest.imageUrl}" alt="" loading="lazy">`
                        : `<span class="face-pose-icon"><i class="fas ${slot.icon}"></i></span>`}
                    <span class="face-pose-label">${this.escapeHtml(slot.label)}</span>
                    <span class="face-pose-count">${ofPose.length > 0
                        ? `<i class="fas fa-check"></i> ${ofPose.length}`
                        : `<i class="fas fa-plus"></i> ${this.escapeHtml(this.translate('faceSamples.pose.add', 'Add'))}`}</span>
                </button>`;
        }).join('');
    }

    /** Open the file chooser for one angle slot; the chosen photos upload right away with that pose. */
    pickFacePosePhoto(pose) {
        const input = document.getElementById('face-pose-input');
        if (!input || this._faceSampleUploadBusy) return;
        input.value = '';
        input.onchange = async () => {
            const files = Array.from(input.files || []);
            input.value = '';
            if (files.length > 0) await this.uploadFaceSamplesWithPose(files, pose, null);
        };
        input.click();
    }

    async deleteFaceSample(index) {
        const sample = (this._faceSamples || [])[index];
        const id = this.faceSamplesEmployeeId;
        if (!sample || !id) return;
        if (!confirm(this.translate('faceSamples.deleteConfirm', 'Delete this photo?'))) return;
        try {
            const response = await this.ajaxDelete(`/api/employees/${id}/face-samples/${sample.id}`);
            this.showToast(response.message || '', response.success ? 'success' : 'error');
            if (response.success) this.loadFaceSamples();
        } catch (e) {
            this.showToast(this.translate('operationFailed', 'Operation failed'), 'error');
        }
    }

    // ==================== EMPLOYEE CAMERA TARGETS ====================
    openCameraTargetsModal(employeeId, employeeName) {
        this.cameraTargetsEmployeeId = employeeId;
        this._cameraTargets = [];
        const nameEl = document.getElementById('camera-targets-employee');
        if (nameEl) nameEl.textContent = employeeName || '';
        document.getElementById('camera-targets-modal')?.classList.add('active');
        this.loadCameraTargets();
    }

    async loadCameraTargets() {
        const container = document.getElementById('camera-targets-list');
        const id = this.cameraTargetsEmployeeId;
        if (!container || !id) return;
        container.innerHTML = `<div class="camera-check-empty">${this.translate('employees.loading', 'Loading...')}</div>`;
        try {
            const response = await this.ajaxGet(`/api/employees/${id}/camera-targets`);
            if (!response.success) {
                throw new Error(response.message || 'Failed to load cameras');
            }
            const targets = response.data || [];
            this._cameraTargets = targets;
            container.innerHTML = targets.length > 0
                ? targets.map((t, i) => `
                    <div class="camera-target-row">
                        <div class="camera-target-info">
                            <div class="camera-target-name">${t.cameraName}</div>
                            <div class="camera-target-meta">
                                ${t.location ? t.location + ' &bull; ' : ''}${t.enrolledAt || ''}
                            </div>
                        </div>
                        <span class="badge ${t.enrolled ? 'badge-present' : 'badge-absent'}">
                            ${t.enrolled
                                ? this.translate('employees.enrolled', 'Enrolled')
                                : this.translate('employees.notEnrolled', 'Not enrolled')}
                        </span>
                        <div class="camera-target-actions">
                            ${t.enrolled
                                ? `<button class="btn btn-sm btn-secondary" onclick="app.removeEmployeeFromCamera(${i})">${this.translate('employees.removeFromCamera', 'Remove')}</button>`
                                : `<button class="btn btn-sm btn-primary" onclick="app.sendEmployeeToCamera(${i})">${this.translate('employees.sendToCamera', 'Send')}</button>`}
                        </div>
                    </div>
                `).join('')
                : `<div class="camera-check-empty">${this.translate('faceLibraryNoCameras', 'No active cameras')}</div>`;
        } catch (e) {
            container.innerHTML = `<div class="camera-check-empty">${e.message || this.translate('employees.loadFailed', 'Failed to load cameras')}</div>`;
        }
    }

    async sendEmployeeToCamera(index) {
        const target = this._cameraTargets[index];
        const id = this.cameraTargetsEmployeeId;
        if (!target || !id) return;
        try {
            const response = await this.ajaxPost(`/api/employees/${id}/camera-targets/${target.cameraId}`, {});
            this.showToast(response.message || this.translate('employees.sentToCamera', 'Face sent to camera'),
                response.success ? 'success' : 'error');
            if (response.success) {
                this.loadCameraTargets();
                this.loadEmployees();
            }
        } catch (e) {
            this.showToast(this.translate('employees.sendFailed', 'Send failed'), 'error');
        }
    }

    async removeEmployeeFromCamera(index) {
        const target = this._cameraTargets[index];
        const id = this.cameraTargetsEmployeeId;
        if (!target || !id) return;
        const confirmMsg = `${this.translate('employees.removeFromCameraConfirm', "Remove this employee's face from")} ${target.cameraName}?`;
        if (!confirm(confirmMsg)) return;
        try {
            const response = await this.ajaxDelete(`/api/employees/${id}/camera-targets/${target.cameraId}`);
            this.showToast(response.message || this.translate('employees.removedFromCamera', 'Face removed from camera'),
                response.success ? 'success' : 'error');
            if (response.success) {
                this.loadCameraTargets();
                this.loadEmployees();
            }
        } catch (e) {
            this.showToast(this.translate('employees.removeFailed', 'Remove failed'), 'error');
        }
    }

    async editEmployee(id) {
        try {
            const response = await this.ajaxGet(`/api/employees/${id}`);
            if (response.success) {
                this.openEmployeeModal(response.data);
            }
        } catch (e) {
            this.showToast(this.translate('loadEmployeeFailed', 'Failed to load employee'), 'error');
        }
    }

    async deleteEmployee(id) {
        const usePermanent = confirm(this.translate('employees.deletePermanentConfirm', 'Do you want to PERMANENTLY delete this employee?\n\nClick OK for permanent delete (cannot be undone)\nClick Cancel to just deactivate'));
        
        if (usePermanent) {
            if (!confirm(this.translate('employees.deletePermanentWarning', 'WARNING: This will permanently delete the employee, remove their face from all cameras, and delete all attendance records. This action CANNOT be undone!\n\nAre you absolutely sure?'))) {
                return;
            }
            try {
                const response = await this.ajaxDelete(`/api/employees/${id}/permanent`);
                if (response.success) {
                    this.showToast(this.translate('employees.permanentlyDeleted', 'Employee permanently deleted'), 'success');
                    this.loadEmployees();
                } else {
                    this.showToast(response.message || this.translate('deleteFailed', 'Delete failed'), 'error');
                }
            } catch (e) {
                this.showToast(this.translate('deleteFailed', 'Delete failed'), 'error');
            }
        } else {
            if (!confirm(this.translate('deleteEmployeeConfirm', 'Are you sure?'))) return;
            try {
                const response = await this.ajaxDelete(`/api/employees/${id}`);
                if (response.success) {
                    this.showToast(this.translate('employeeDeleted', 'Employee deleted'), 'success');
                    this.loadEmployees();
                }
            } catch (e) {
                this.showToast(this.translate('deleteFailed', 'Delete failed'), 'error');
            }
        }
    }

    async activateEmployee(id) {
        try {
            const response = await this.ajaxPost(`/api/employees/${id}/activate`, {});
            if (response.success) {
                this.showToast(response.message || this.translate('employees.activated', 'Employee activated'), 'success');
                this.loadEmployees();
            } else {
                this.showToast(response.message || this.translate('employees.activateFailed', 'Activation failed'), 'error');
            }
        } catch (e) {
            this.showToast(this.translate('employees.activateFailed', 'Activation failed'), 'error');
        }
    }

    async deactivateEmployee(id) {
        if (!confirm(this.translate('employees.deactivateConfirm', 'Deactivate this employee? Their face will be removed from all cameras.'))) return;
        try {
            const response = await this.ajaxPost(`/api/employees/${id}/deactivate`, {});
            if (response.success) {
                this.showToast(response.message || this.translate('employees.deactivated', 'Employee deactivated'), 'success');
                this.loadEmployees();
            } else {
                this.showToast(response.message || this.translate('employees.deactivateFailed', 'Deactivation failed'), 'error');
            }
        } catch (e) {
            this.showToast(this.translate('employees.deactivateFailed', 'Deactivation failed'), 'error');
        }
    }

    // ==================== FACE CAPTURE LIBRARY PAGE ====================
    initFaceLibraryPage() {
        this.faceCaptures = [];
        this.pendingReviews = [];
        this.loadFaceLibraryCameras();
        this.loadFaceCaptures();
        this.loadPendingReviews();
        this.loadInsightFaceStatus();
        document.getElementById('btn-run-calibration')?.addEventListener('click', () => this.runCalibration());

        document.getElementById('btn-refresh-captures')?.addEventListener('click', () => {
            this.loadFaceCaptures();
            this.loadPendingReviews();
        });
        document.getElementById('face-camera-filter')?.addEventListener('change', () => this.loadFaceCaptures());
        document.getElementById('capture-enroll-form')?.addEventListener('submit', (e) => {
            e.preventDefault();
            this.saveCaptureEnroll();
        });

        // Refresh the grids periodically while the page is open
        this.captureRefreshTimer = setInterval(() => {
            this.loadFaceCaptures();
            this.loadPendingReviews();
        }, 10000);
    }

    /**
     * Camera Photos page (the photo grid itself lives in camera-photos.html): the parts that came
     * from the old Face Library page - captures awaiting verification and the InsightFace report.
     */
    initCameraPhotosPage() {
        this.faceCaptures = [];
        this.pendingReviews = [];
        this.loadPendingReviews();
        this.loadInsightFaceStatus();
        document.getElementById('btn-run-calibration')?.addEventListener('click', () => this.runCalibration());
        this.captureRefreshTimer = setInterval(() => this.loadPendingReviews(), 10000);
    }

    /** Load uncertain InsightFace suggestions awaiting review. */
    async loadPendingReviews() {
        try {
            const response = await this.ajaxGet('/api/face-captures/pending-review');
            if (response.success) {
                this.pendingReviews = response.data || [];
                this.renderPendingReviews(this.pendingReviews);
            }
        } catch (e) {
            console.error('Failed to load pending reviews:', e);
        }
    }

    localizedMatchNote(capture) {
        let note = capture.matchNote || '';
        [
            [capture.candidateEmployeeName,
                this.localizedName(capture.candidateEmployeeName, capture.candidateEmployeeNameKurdish, '')],
            [capture.alternativeEmployeeName,
                this.localizedName(capture.alternativeEmployeeName, capture.alternativeEmployeeNameKurdish, '')]
        ].forEach(([english, localized]) => {
            if (english && localized && english !== localized) {
                note = note.split(english).join(localized);
            }
        });
        return note;
    }

    renderPendingReviews(items) {
        const card = document.getElementById('pending-review-card');
        const grid = document.getElementById('pending-review-grid');
        const count = document.getElementById('pending-review-count');
        if (!card || !grid) return;
        if (!items || items.length === 0) {
            card.style.display = 'none';
            return;
        }
        card.style.display = '';
        if (count) count.textContent = items.length;
        grid.innerHTML = items.map(c => `
            <div class="capture-card">
                <img class="capture-photo" src="${c.imageUrl}" alt="capture" loading="lazy">
                <div class="capture-body">
                    <span class="badge badge-late" style="align-self:flex-start;">
                        ${c.recognitionSource === 'CAMERA_VERIFY'
                            ? this.translate('faceLibrary.cameraCheck', 'Camera match check')
                            : this.translate('faceLibrary.insightFace', 'InsightFace')}${c.candidateScore != null ? ' &bull; ' + Math.round(Number(c.candidateScore) * 100) + '%' : ''}
                    </span>
                    <div class="capture-name">${this.escapeHtml(this.localizedName(c.candidateEmployeeName, c.candidateEmployeeNameKurdish, this.translate('faceLibraryUnknown', 'Unknown')))}</div>
                    <div class="capture-meta">
                        <i class="fas fa-id-badge"></i> ${c.candidateEmployeeId || '-'}
                    </div>
                    <div class="capture-meta">
                        <i class="fas fa-video"></i> ${c.cameraName || '-'}
                    </div>
                    <div class="capture-meta"><i class="far fa-clock"></i> ${this.formatTime(c.capturedAt)}</div>
                    ${c.matchNote ? `<div class="capture-meta capture-note"><i class="fas fa-circle-info"></i> ${this.escapeHtml(this.localizedMatchNote(c))}</div>` : ''}
                </div>
                <div class="capture-actions">
                    <button class="btn btn-primary" onclick="app.confirmPendingReview(${c.id})">
                        <i class="fas fa-check"></i> ${this.translate('faceLibrary.confirm', 'Confirm')}
                    </button>
                    ${c.alternativeEmployeeId ? `
                    <button class="btn btn-secondary" onclick="app.confirmPendingReview(${c.id}, this.dataset.emp)" data-emp="${String(c.alternativeEmployeeId).replace(/"/g, '')}"
                            title="${this.translate('faceLibrary.confirmAlternative', 'Record attendance for this person instead')}">
                        <i class="fas fa-user-check"></i> ${this.escapeHtml(this.localizedName(c.alternativeEmployeeName, c.alternativeEmployeeNameKurdish, c.alternativeEmployeeId))}${c.alternativeScore != null ? ' (' + Math.round(Number(c.alternativeScore) * 100) + '%)' : ''}
                    </button>` : ''}
                    <button class="btn btn-secondary" onclick="app.rejectPendingReview(${c.id})">
                        <i class="fas fa-xmark"></i> ${this.translate('faceLibrary.reject', 'Reject')}
                    </button>
                </div>
            </div>
        `).join('');
    }

    async confirmPendingReview(captureId, employeeId = null) {
        try {
            const query = employeeId ? `?employeeId=${encodeURIComponent(employeeId)}` : '';
            const response = await this.ajaxPost(`/api/face-captures/${captureId}/confirm${query}`, {});
            if (response.success) {
                this.showToast(response.message || this.translate('faceLibrary.confirmed', 'Attendance recorded'), 'success');
                this.loadPendingReviews();
                this.loadFaceCaptures();
            } else {
                this.showToast(response.message || this.translate('faceLibrary.confirmFailed', 'Could not confirm'), 'error');
            }
        } catch (e) {
            this.showToast(this.translate('faceLibrary.confirmFailed', 'Could not confirm'), 'error');
        }
    }

    async rejectPendingReview(captureId) {
        if (!confirm(this.translate('faceLibrary.rejectConfirm', 'Reject this suggestion? No attendance will be recorded.'))) return;
        try {
            const response = await this.ajaxPost(`/api/face-captures/${captureId}/reject`, {});
            if (response.success) {
                this.showToast(this.translate('faceLibrary.rejected', 'Rejected'), 'success');
                this.loadPendingReviews();
            } else {
                this.showToast(response.message || this.translate('faceLibrary.rejectFailed', 'Could not reject'), 'error');
            }
        } catch (e) {
            this.showToast(this.translate('faceLibrary.rejectFailed', 'Could not reject'), 'error');
        }
    }

    /** Cameras for the filter dropdown. The "all cameras" label is read from the page. */
    async loadFaceLibraryCameras() {
        const filter = document.getElementById('face-camera-filter');
        if (!filter) return;
        const allLabel = filter.querySelector('option[value=""]')?.textContent
            || this.translate('faceLibraryFilterAllCameras', 'All Cameras');
        try {
            const response = await this.ajaxGet('/api/cameras');
            if (!response.success) return;
            const cameras = response.data || [];
            filter.innerHTML = `<option value="">${allLabel}</option>` + cameras
                .map(cam => `<option value="${cam.id}">${cam.cameraName}</option>`)
                .join('');
        } catch (e) {
            console.error('Failed to load cameras:', e);
        }
    }

    async loadFaceCaptures() {
        // Only the old Face Library page has this grid (pending reviews are shown on Camera Photos too).
        if (!document.getElementById('face-capture-grid')) return;
        const filter = document.getElementById('face-camera-filter');
        const cameraId = filter && filter.value ? filter.value : '';
        try {
            const response = await this.ajaxGet('/api/face-captures' + (cameraId ? `?cameraId=${cameraId}` : ''));
            if (response.success) {
                this.faceCaptures = response.data || [];
                this.renderFaceCaptures(this.faceCaptures);
            }
        } catch (e) {
            console.error('Failed to load face captures:', e);
        }
    }

    renderFaceCaptures(captures) {
        const grid = document.getElementById('face-capture-grid');
        if (!grid) return;
        if (!captures || captures.length === 0) {
            grid.innerHTML = `<div style="grid-column:1/-1;text-align:center;color:var(--hk-text-muted);padding:30px;">${this.translate('faceLibraryNoCaptures', 'No face captures yet')}</div>`;
            return;
        }
        grid.innerHTML = captures.map(c => `
            <div class="capture-card">
                <img class="capture-photo" src="${c.imageUrl}" alt="capture" loading="lazy">
                <div class="capture-body">
                    <span class="badge ${c.matched ? 'badge-present' : 'badge-absent'}" style="align-self:flex-start;">
                        ${c.matched ? this.translate('faceLibraryMatched', 'Matched') : this.translate('faceLibraryUnknown', 'Unknown')}
                    </span>
                    <div class="capture-name">${this.escapeHtml(this.localizedName(c.matchedEmployeeName || c.personName, c.matchedEmployeeNameKurdish, this.translate('faceLibraryUnknown', 'Unknown')))}</div>
                    <div class="capture-meta">
                        <i class="fas fa-video"></i> ${c.cameraName || '-'}
                        ${c.similarity != null ? ` &bull; ${Number(c.similarity).toFixed(0)}%` : ''}
                    </div>
                    ${c.attendanceAction ? `<div class="capture-meta">${this.attendanceActionBadge(c.attendanceAction)}</div>` : ''}
                    <div class="capture-meta"><i class="far fa-clock"></i> ${this.formatTime(c.capturedAt)}</div>
                </div>
                <div class="capture-actions">
                    <button class="btn btn-primary" onclick="app.openCaptureEnrollModal(${c.id})">
                        <i class="fas fa-user-plus"></i> ${this.translate('faceLibraryAddToEmployee', 'Add to Employee')}
                    </button>
                    <button class="btn btn-secondary" onclick="app.deleteCapture(${c.id})" title="Delete">
                        <i class="fas fa-trash"></i>
                    </button>
                </div>
            </div>
        `).join('');
    }

    /** Open the "Add to Employee" modal for one capture. */
    openCaptureEnrollModal(captureId) {
        const capture = (this.faceCaptures || []).find(c => c.id === captureId);
        if (!capture) return;

        document.getElementById('capture-id-hidden').value = captureId;
        const preview = document.getElementById('capture-preview');
        if (preview) preview.src = capture.imageUrl;

        document.getElementById('cap-emp-id').value = '';
        document.getElementById('cap-emp-name').value = capture.matchedEmployeeName || capture.personName || '';
        document.getElementById('cap-emp-name-kurdish').value = capture.matchedEmployeeNameKurdish || '';
        document.getElementById('cap-emp-dept').value = '';
        document.getElementById('cap-emp-position').value = '';
        document.getElementById('cap-emp-category').value = 'EMPLOYEE';
        document.getElementById('cap-emp-email').value = '';
        document.getElementById('cap-emp-phone').value = '';

        this.loadCameraCheckboxes('capture-cameras');
        document.getElementById('capture-enroll-modal')?.classList.add('active');
    }

    /** Create the employee from a capture and push the photo to the selected cameras. */
    async saveCaptureEnroll() {
        const captureId = document.getElementById('capture-id-hidden').value;
        const formData = new FormData();
        formData.append('employeeId', document.getElementById('cap-emp-id').value);
        formData.append('fullName', document.getElementById('cap-emp-name').value);
        formData.append('fullNameKurdish', document.getElementById('cap-emp-name-kurdish').value);
        formData.append('department', document.getElementById('cap-emp-dept').value);
        formData.append('position', document.getElementById('cap-emp-position').value);
        formData.append('category', document.getElementById('cap-emp-category').value);
        formData.append('email', document.getElementById('cap-emp-email').value);
        formData.append('phone', document.getElementById('cap-emp-phone').value);
        const cameraIds = this.getSelectedCameraIds('capture-cameras');
        if (cameraIds.length > 0) {
            formData.append('cameraIds', cameraIds.join(','));
        }

        try {
            const response = await this.ajaxUpload(`/api/face-captures/${captureId}/enroll`, formData);
            if (response.success) {
                this.showToast(response.message || this.translate('faceLibraryEnrolled', 'Employee added and face sent to camera'), 'success');
                this.closeModal('capture-enroll-modal');
                this.loadFaceCaptures();
            } else {
                this.showToast(response.message || this.translate('faceLibraryEnrollFailed', 'Could not add employee'), 'error');
            }
        } catch (e) {
            this.showToast(this.translate('faceLibraryEnrollFailed', 'Could not add employee'), 'error');
        }
    }

    async deleteCapture(captureId) {
        if (!confirm(this.translate('faceLibraryDeleteConfirm', 'Delete this captured photo?'))) return;
        try {
            const response = await this.ajaxDelete(`/api/face-captures/${captureId}`);
            if (response.success) {
                this.showToast(this.translate('faceLibraryDeleted', 'Capture deleted'), 'success');
                this.loadFaceCaptures();
            }
        } catch (e) {
            console.error('Failed to delete capture:', e);
        }
    }

    // ==================== ATTENDANCE SYNC PAGE ====================
    
    /**
     * Sync attendance for a specific date range.
     */
    async syncAttendanceRange() {
        const startDate = document.getElementById('sync-start-date')?.value;
        const endDate = document.getElementById('sync-end-date')?.value;
        
        if (!startDate || !endDate) {
            this.showToast(this.translate('selectDates', 'Please select start and end dates'), 'error');
            return;
        }
        
        await this.performAttendanceSync(startDate, endDate);
    }
    
    /**
     * Sync attendance for today only.
     */
    async syncTodayAttendance() {
        const today = new Date().toISOString().split('T')[0];
        await this.performAttendanceSync(today, today);
    }
    
    /**
     * Sync attendance for the last N days.
     */
    async syncLastDays(days) {
        const endDate = new Date().toISOString().split('T')[0];
        const startDate = new Date(Date.now() - days * 24 * 60 * 60 * 1000).toISOString().split('T')[0];
        
        // Update the date inputs
        const startInput = document.getElementById('sync-start-date');
        const endInput = document.getElementById('sync-end-date');
        if (startInput) startInput.value = startDate;
        if (endInput) endInput.value = endDate;
        
        await this.performAttendanceSync(startDate, endDate);
    }
    
    /**
     * Perform the actual attendance sync.
     */
    async performAttendanceSync(startDate, endDate) {
        const progressPanel = document.getElementById('sync-progress');
        const resultPanel = document.getElementById('sync-result-panel');
        const btnSync = document.getElementById('btn-sync-attendance');
        const btnToday = document.getElementById('btn-sync-today');
        
        // Show progress
        if (progressPanel) progressPanel.style.display = 'block';
        if (resultPanel) resultPanel.style.display = 'none';
        if (btnSync) btnSync.disabled = true;
        if (btnToday) btnToday.disabled = true;
        
        try {
            const response = await this.ajaxPost(`/api/attendance/sync?startDate=${startDate}&endDate=${endDate}`);
            
            if (response.success && response.data) {
                const result = response.data;
                this.showAttendanceSyncResult(result);
                this.showToast(this.translate('syncComplete', 'Sync completed'), 'success');
                
                // Refresh attendance table if on attendance page
                if (this.currentPage === '/attendance') {
                    this.loadAttendanceRecords();
                }
            } else {
                this.showToast(response.message || this.translate('syncFailed', 'Sync failed'), 'error');
            }
        } catch (e) {
            console.error('Attendance sync failed:', e);
            this.showToast(this.translate('syncFailed', 'Sync failed'), 'error');
        } finally {
            if (progressPanel) progressPanel.style.display = 'none';
            if (btnSync) btnSync.disabled = false;
            if (btnToday) btnToday.disabled = false;
        }
    }
    
    /**
     * Show the attendance sync result.
     */
    showAttendanceSyncResult(result) {
        const panel = document.getElementById('sync-result-panel');
        if (!panel) return;
        
        const messages = (result.messages || []).slice(0, 20); // Limit to first 20 messages
        const hasMore = (result.messages || []).length > 20;
        
        let html = `<div class="alert alert-success" style="margin-bottom:0;">
            <h6 style="margin-bottom:10px;"><i class="fas fa-check-circle"></i> ${this.translate('syncResults', 'Sync Results')}</h6>
            <div style="display:flex;gap:20px;flex-wrap:wrap;margin-bottom:10px;">
                <span><strong>${result.totalFound || 0}</strong> ${this.translate('foundOnCamera', 'found on camera')}</span>
                <span style="color:var(--hk-success,#28a745);"><strong>${result.imported || 0}</strong> ${this.translate('imported', 'imported')}</span>
                <span style="color:var(--hk-warning,#ffc107);"><strong>${result.duplicates || 0}</strong> ${this.translate('duplicates', 'duplicates')}</span>
                <span style="color:var(--hk-text-muted);"><strong>${result.skipped || 0}</strong> ${this.translate('skipped', 'skipped')}</span>
            </div>`;
        
        if (messages.length > 0) {
            html += `<details style="margin-top:10px;">
                <summary style="cursor:pointer;color:var(--hk-text-muted);">${this.translate('viewDetails', 'View details')}</summary>
                <ul style="margin-top:10px;margin-bottom:0;padding-left:20px;max-height:200px;overflow-y:auto;">
                    ${messages.map(m => `<li style="font-size:0.85em;">${m}</li>`).join('')}
                    ${hasMore ? `<li style="font-size:0.85em;color:var(--hk-text-muted);">... ${this.translate('andMore', 'and more')}</li>` : ''}
                </ul>
            </details>`;
        }
        
        html += '</div>';
        panel.innerHTML = html;
        panel.style.display = 'block';
    }

    // ==================== CAMERAS PAGE ====================
    initCamerasPage() {
        this.loadCameras();
        this.initCameraTabs();

        document.getElementById('btn-add-camera')?.addEventListener('click', () => {
            this.openCameraModal();
        });

        document.getElementById('camera-form')?.addEventListener('submit', (e) => {
            e.preventDefault();
            this.saveCamera();
        });
    }

    initCameraTabs() {
        const tabs = document.querySelectorAll('.tab-item');
        tabs.forEach(tab => {
            tab.addEventListener('click', () => {
                tabs.forEach(t => t.classList.remove('active'));
                tab.classList.add('active');

                const target = tab.getAttribute('data-tab');
                document.querySelectorAll('.tab-content').forEach(content => {
                    content.classList.remove('active');
                });
                document.getElementById(target)?.classList.add('active');
            });
        });
    }

    async loadCameras() {
        try {
            const response = await this.ajaxGet('/api/cameras');
            if (response.success) {
                this.renderCamerasTable(response.data);
                this.renderCameraCards(response.data);
            }
        } catch (e) {
            console.error('Failed to load cameras:', e);
        }
    }

    renderCamerasTable(cameras) {
        const tbody = document.getElementById('cameras-table-body');
        if (!tbody) return;

        tbody.innerHTML = cameras.map(cam => `
            <tr>
                <td>${cam.cameraName}</td>
                <td>${cam.ipAddress}:${cam.port}</td>
                <td>${cam.location || '-'}</td>
                <td>${this.cameraRoleBadge(cam.directionRole)}</td>
                <td>
                    <span class="badge ${cam.isConnected ? 'badge-present' : 'badge-absent'}">
                        ${cam.isConnected ? this.translate('online', 'Online') : this.translate('offline', 'Offline')}
                    </span>
                </td>
                <td>
                    <span class="badge ${cam.isActive ? 'badge-present' : 'badge-absent'}">
                        ${cam.isActive ? this.translate('active', 'Active') : this.translate('inactive', 'Inactive')}
                    </span>
                </td>
                <td>${cam.lastSync || this.translate('never', 'Never')}</td>
                <td>
                    <button class="btn btn-sm btn-secondary btn-icon" onclick="app.testCamera(${cam.id})" title="${this.translate('cameraTestFailed', 'Test')}">
                        <i class="fas fa-plug"></i>
                    </button>
                    <button class="btn btn-sm btn-secondary btn-icon" onclick="app.editCamera(${cam.id})" title="${this.translate('editCamera', 'Edit')}">
                        <i class="fas fa-edit"></i>
                    </button>
                    <button class="btn btn-sm btn-secondary btn-icon" onclick="app.deleteCamera(${cam.id})" title="${this.translate('cameraDeleteFailed', 'Delete')}">
                        <i class="fas fa-trash"></i>
                    </button>
                </td>
            </tr>
        `).join('');
    }

    renderCameraCards(cameras) {
        const container = document.getElementById('camera-cards');
        if (!container) return;

        container.innerHTML = cameras.map(cam => `
            <div class="camera-config-card">
                <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:15px;">
                    <h4 style="font-size:15px;">${cam.cameraName}</h4>
                    <span class="badge ${cam.isConnected ? 'badge-present' : 'badge-absent'}">
                        ${cam.isConnected ? this.translate('online', 'Online') : this.translate('offline', 'Offline')}
                    </span>
                </div>
                <div class="config-row">
                    <span class="config-label">${this.translate('cameras.ipAddress', 'IP Address')}</span>
                    <span class="config-value">${cam.ipAddress}</span>
                </div>
                <div class="config-row">
                    <span class="config-label">HTTP Port</span>
                    <span class="config-value">${cam.port}</span>
                </div>
                <div class="config-row">
                    <span class="config-label">SDK Port</span>
                    <span class="config-value">${cam.sdkPort}</span>
                </div>
                <div class="config-row">
                    <span class="config-label">WebSocket Port</span>
                    <span class="config-value">${cam.websocketPort}</span>
                </div>
                <div class="config-row">
                    <span class="config-label">RTSP Port</span>
                    <span class="config-value">${cam.rtspPort}</span>
                </div>
                <div class="config-row">
                    <span class="config-label">${this.translate('cameras.protocol', 'Protocol')}</span>
                    <span class="config-value">${cam.protocol.toUpperCase()}</span>
                </div>
                <div class="config-row">
                    <span class="config-label">${this.translate('table.location', 'Location')}</span>
                    <span class="config-value">${cam.location || '-'}</span>
                </div>
            </div>
        `).join('');
    }

    cameraRoleLabel(role) {
        if (role === 'CHECK_IN') return this.translate('cameraRoleIn', 'Check-in');
        if (role === 'CHECK_OUT') return this.translate('cameraRoleOut', 'Check-out');
        return this.translate('cameraRoleAuto', 'Auto');
    }

    cameraRoleBadge(role) {
        const cls = role === 'CHECK_IN' ? 'badge-present' : (role === 'CHECK_OUT' ? 'badge-late' : 'badge-leave');
        return `<span class="badge ${cls}">${this.cameraRoleLabel(role)}</span>`;
    }

    async testCamera(id) {
        try {
            const response = await this.ajaxPost(`/api/cameras/${id}/test`);
            this.showToast(response.message, response.success ? 'success' : 'error');
            this.loadCameras();
        } catch (e) {
            this.showToast(this.translate('cameraTestFailed', 'Test failed'), 'error');
        }
    }

    openCameraModal(camera = null) {
        const modal = document.getElementById('camera-modal');
        const title = document.getElementById('camera-modal-title');

        title.textContent = camera
            ? this.translate('editCamera', 'Edit Camera')
            : this.translate('addCamera', 'Add Camera');
        document.getElementById('camera-id-hidden').value = camera?.id || '';
        document.getElementById('cam-name').value = camera?.cameraName || '';
        document.getElementById('cam-ip').value = camera?.ipAddress || '';
        document.getElementById('cam-port').value = camera?.port || 80;
        document.getElementById('cam-username').value = camera?.username || '';
        document.getElementById('cam-password').value = '';
        document.getElementById('cam-protocol').value = camera?.protocol || 'http';
        document.getElementById('cam-sdk-port').value = camera?.sdkPort || 8000;
        document.getElementById('cam-ws-port').value = camera?.websocketPort || 7681;
        document.getElementById('cam-rtsp-port').value = camera?.rtspPort || 554;
        document.getElementById('cam-location').value = camera?.location || '';
        document.getElementById('cam-direction-role').value = camera?.directionRole || 'AUTO';

        modal.classList.add('active');
    }

    async saveCamera() {
        const id = document.getElementById('camera-id-hidden').value;
        const password = document.getElementById('cam-password').value;
        const data = {
            cameraName: document.getElementById('cam-name').value,
            ipAddress: document.getElementById('cam-ip').value,
            port: parseInt(document.getElementById('cam-port').value),
            username: document.getElementById('cam-username').value,
            password: password || undefined,
            protocol: document.getElementById('cam-protocol').value,
            sdkPort: parseInt(document.getElementById('cam-sdk-port').value),
            websocketPort: parseInt(document.getElementById('cam-ws-port').value),
            rtspPort: parseInt(document.getElementById('cam-rtsp-port').value),
            location: document.getElementById('cam-location').value,
            directionRole: document.getElementById('cam-direction-role').value,
            isActive: true
        };

        try {
            const response = id
                ? await this.ajaxPut(`/api/cameras/${id}`, data)
                : await this.ajaxPost('/api/cameras', data);

            if (response.success) {
                this.showToast(
                    id ? this.translate('cameraUpdated', 'Camera updated') : this.translate('cameraAdded', 'Camera added'),
                    'success'
                );
                this.closeModal('camera-modal');
                this.loadCameras();
            } else {
                this.showToast(response.message, 'error');
            }
        } catch (e) {
            this.showToast(this.translate('operationFailed', 'Operation failed'), 'error');
        }
    }

    async editCamera(id) {
        try {
            const response = await this.ajaxGet('/api/cameras');
            if (response.success) {
                const camera = response.data.find(c => c.id === id);
                if (camera) this.openCameraModal(camera);
            }
        } catch (e) {
            this.showToast(this.translate('loadCameraFailed', 'Failed to load camera'), 'error');
        }
    }

    async deleteCamera(id) {
        if (!confirm(this.translate('deleteCameraConfirm', 'Are you sure?'))) return;

        try {
            const response = await this.ajaxDelete(`/api/cameras/${id}`);
            if (response.success) {
                this.showToast(this.translate('cameraDeleted', 'Camera deleted'), 'success');
                this.loadCameras();
            }
        } catch (e) {
            this.showToast(this.translate('cameraDeleteFailed', 'Delete failed'), 'error');
        }
    }

    // ==================== LEAVES PAGE ====================
    initLeavesPage() {
        this.loadLeaves();
        this.loadActiveLeaves();
        this.loadPendingLeaves();
        this.loadApprovedLeaves();
        this.loadLeaveSummary();
        this.populateEmployeeDropdown();
        this.populateLeaveTypeDropdown();
        this.initLeaveTabs();

        document.getElementById('btn-add-leave')?.addEventListener('click', () => {
            this.openLeaveModal();
        });

        document.getElementById('leave-form')?.addEventListener('submit', (e) => {
            e.preventDefault();
            this.saveLeave();
        });

        // Live day-count as the date range changes
        ['leave-start-date', 'leave-end-date'].forEach(id => {
            document.getElementById(id)?.addEventListener('change', () => this.updateLeaveDayCount());
        });

        // Search
        const searchInput = document.getElementById('leave-search');
        if (searchInput) {
            searchInput.addEventListener('input', (e) => {
                this.filterLeaveTable(e.target.value);
            });
        }
    }

    initLeaveTabs() {
        const tabs = document.querySelectorAll('.tab-item');
        tabs.forEach(tab => {
            tab.addEventListener('click', () => {
                tabs.forEach(t => t.classList.remove('active'));
                tab.classList.add('active');
                const target = tab.getAttribute('data-tab');
                document.querySelectorAll('.tab-content').forEach(c => c.classList.remove('active'));
                document.getElementById(target)?.classList.add('active');
            });
        });
    }

    async loadLeaveSummary() {
        try {
            const [activeRes, pendingRes, allRes] = await Promise.all([
                this.ajaxGet('/api/leaves/active-today'),
                this.ajaxGet('/api/leaves/pending'),
                this.ajaxGet('/api/leaves')
            ]);

            if (activeRes.success) this.setText('leave-active-count', activeRes.data.length);
            if (pendingRes.success) this.setText('leave-pending-count', pendingRes.data.length);

            if (allRes.success) {
                const now = new Date();
                const today = new Date(now.getFullYear(), now.getMonth(), now.getDate());
                const upcoming = allRes.data.filter(l => {
                    if (l.status !== 'APPROVED') return false;
                    const start = new Date(l.startDate);
                    return start > today;
                });
                this.setText('leave-upcoming-count', upcoming.length);
                this.setText('leave-total-count', allRes.data.length);
            }
        } catch (e) {
            console.error('Failed to load leave summary:', e);
        }
    }

    async loadLeaves() {
        try {
            const response = await this.ajaxGet('/api/leaves');
            if (response.success) {
                this.renderLeavesTable(response.data);
            }
        } catch (e) {
            console.error('Failed to load leaves:', e);
        }
    }

    renderLeavesTable(leaves) {
        const tbody = document.getElementById('leaves-table-body');
        if (!tbody) return;

        if (leaves.length === 0) {
            tbody.innerHTML = `<tr><td colspan="10" style="text-align:center;color:var(--hk-text-muted);padding:30px;">${this.translate('noLeaves', 'No leave records found')}</td></tr>`;
            return;
        }

        tbody.innerHTML = leaves.map(leave => {
            const statusClass = 'badge-' + leave.status.toLowerCase().replace('_', '-');
            const statusKey = 'leaveStatus' + leave.status.charAt(0) + leave.status.slice(1).toLowerCase();
            const statusLabel = this.translate(statusKey, leave.status);
            const typeLabel = this.escapeHtml(leave.leaveTypeName || leave.leaveTypeCode || '-');
            const daysText = leave.totalDays + ' ' + (leave.totalDays > 1 ? this.translate('leaveDays', 'days') : this.translate('leaveDay', 'day'));

            const editable = leave.status === 'PENDING' || leave.status === 'APPROVED';
            let actions = '';
            // View/edit button: pencil when editable (pending/approved), eye for read-only preview.
            const viewIcon = editable ? 'fa-edit' : 'fa-eye';
            const viewTitle = editable ? this.translate('leaveEditLeave', 'Edit') : this.translate('leaveDetails', 'Details');
            actions += `<button class="btn btn-sm btn-secondary btn-icon" onclick="app.openLeaveModal(${leave.id})" title="${viewTitle}"><i class="fas ${viewIcon}"></i></button>`;
            if (leave.attachmentUrl) {
                actions += `<button class="btn btn-sm btn-secondary btn-icon" onclick="app.previewLeaveAttachment(${leave.id})" title="${this.translate('leaveAttachmentPreview', 'Preview attachment')}"><i class="fas fa-paperclip"></i></button>`;
            }
            if (leave.status === 'PENDING') {
                actions += `
                    <button class="btn btn-sm btn-success btn-icon" onclick="app.approveLeave(${leave.id})" title="Approve"><i class="fas fa-check"></i></button>
                    <button class="btn btn-sm btn-secondary btn-icon" onclick="app.rejectLeave(${leave.id})" title="Reject"><i class="fas fa-times"></i></button>
                `;
            } else if (leave.status === 'APPROVED') {
                actions += `
                    <button class="btn btn-sm btn-secondary btn-icon" onclick="app.cancelLeave(${leave.id})" title="Cancel"><i class="fas fa-ban"></i></button>
                `;
            }
            actions += `<button class="btn btn-sm btn-secondary btn-icon" onclick="app.deleteLeave(${leave.id})" title="Delete"><i class="fas fa-trash"></i></button>`;

            return `
            <tr data-name="${this.escapeHtml(this.employeeSearchText(leave))}" data-type="${this.escapeHtml(((leave.leaveTypeName || '') + ' ' + (leave.leaveTypeCode || '')).toLowerCase())}">
                <td>${leave.employeeId}</td>
                <td>${this.escapeHtml(this.displayName(leave))}</td>
                <td>${leave.department || '-'}</td>
                <td>${typeLabel}</td>
                <td>${this.formatDate(leave.startDate)}</td>
                <td>${this.formatDate(leave.endDate)}</td>
                <td>${daysText}</td>
                <td style="max-width:200px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;" title="${leave.reason || ''}">${leave.reason || '-'}</td>
                <td><span class="badge ${statusClass}">${statusLabel}</span></td>
                <td>${actions}</td>
            </tr>
        `;
        }).join('');
    }

    async loadActiveLeaves() {
        try {
            const response = await this.ajaxGet('/api/leaves/active-today');
            if (response.success) {
                this.renderActiveLeaves(response.data);
            }
        } catch (e) {
            console.error('Failed to load active leaves:', e);
        }
    }

    renderActiveLeaves(leaves) {
        const tbody = document.getElementById('active-leaves-body');
        if (!tbody) return;

        if (leaves.length === 0) {
            tbody.innerHTML = `<tr><td colspan="8" style="text-align:center;color:var(--hk-text-muted);padding:30px;">${this.translate('noActive', 'No employees currently on leave')}</td></tr>`;
            return;
        }

        const today = new Date();
        today.setHours(0, 0, 0, 0);

        tbody.innerHTML = leaves.map(leave => {
            const endDate = new Date(leave.endDate);
            endDate.setHours(0, 0, 0, 0);
            const diffTime = endDate - today;
            const daysRemaining = Math.ceil(diffTime / (1000 * 60 * 60 * 24));
            const typeLabel = this.escapeHtml(leave.leaveTypeName || leave.leaveTypeCode || '-');

            let remainingText;
            if (daysRemaining <= 0) {
                remainingText = this.translate('leaveLastDay', 'Last day');
            } else {
                remainingText = daysRemaining + ' ' + (daysRemaining > 1 ? this.translate('leaveDays', 'days') : this.translate('leaveDay', 'day'));
            }

            return `
            <tr>
                <td>${leave.employeeId}</td>
                <td>${this.escapeHtml(this.displayName(leave))}</td>
                <td>${leave.department || '-'}</td>
                <td>${typeLabel}</td>
                <td>${this.formatDate(leave.startDate)}</td>
                <td>${this.formatDate(leave.endDate)}</td>
                <td><strong style="color:var(--hk-info);">${remainingText}</strong></td>
                <td style="max-width:200px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;" title="${leave.reason || ''}">${leave.reason || '-'}</td>
            </tr>
        `;
        }).join('');
    }

    async loadPendingLeaves() {
        try {
            const response = await this.ajaxGet('/api/leaves/pending');
            if (response.success) {
                this.renderPendingLeaves(response.data);
            }
        } catch (e) {
            console.error('Failed to load pending leaves:', e);
        }
    }

    renderPendingLeaves(leaves) {
        const tbody = document.getElementById('pending-leaves-body');
        if (!tbody) return;

        if (leaves.length === 0) {
            tbody.innerHTML = `<tr><td colspan="9" style="text-align:center;color:var(--hk-text-muted);padding:30px;">${this.translate('noPending', 'No pending leave requests')}</td></tr>`;
            return;
        }

        tbody.innerHTML = leaves.map(leave => {
            const typeLabel = this.escapeHtml(leave.leaveTypeName || leave.leaveTypeCode || '-');
            const daysText = leave.totalDays + ' ' + (leave.totalDays > 1 ? this.translate('leaveDays', 'days') : this.translate('leaveDay', 'day'));

            return `
            <tr>
                <td>${leave.employeeId}</td>
                <td>${this.escapeHtml(this.displayName(leave))}</td>
                <td>${leave.department || '-'}</td>
                <td>${typeLabel}</td>
                <td>${this.formatDate(leave.startDate)}</td>
                <td>${this.formatDate(leave.endDate)}</td>
                <td>${daysText}</td>
                <td style="max-width:200px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;" title="${leave.reason || ''}">${leave.reason || '-'}</td>
                <td>
                    <button class="btn btn-sm btn-secondary btn-icon" onclick="app.openLeaveModal(${leave.id})" title="${this.translate('leaveEditLeave', 'Edit')}"><i class="fas fa-edit"></i></button>
                    ${leave.attachmentUrl ? `<button class="btn btn-sm btn-secondary btn-icon" onclick="app.previewLeaveAttachment(${leave.id})" title="${this.translate('leaveAttachmentPreview', 'Preview attachment')}"><i class="fas fa-paperclip"></i></button>` : ''}
                    <button class="btn btn-sm btn-success btn-icon" onclick="app.approveLeave(${leave.id})" title="Approve"><i class="fas fa-check"></i></button>
                    <button class="btn btn-sm btn-secondary btn-icon" onclick="app.rejectLeave(${leave.id})" title="Reject"><i class="fas fa-times"></i></button>
                </td>
            </tr>
        `;
        }).join('');
    }

    async loadApprovedLeaves() {
        try {
            const response = await this.ajaxGet('/api/leaves/status/approved');
            if (response.success) {
                this.renderApprovedLeaves(response.data);
            }
        } catch (e) {
            console.error('Failed to load approved leaves:', e);
        }
    }

    renderApprovedLeaves(leaves) {
        const tbody = document.getElementById('approved-leaves-body');
        if (!tbody) return;

        if (leaves.length === 0) {
            tbody.innerHTML = `<tr><td colspan="8" style="text-align:center;color:var(--hk-text-muted);padding:30px;">${this.translate('noApproved', 'No approved leaves')}</td></tr>`;
            return;
        }

        tbody.innerHTML = leaves.map(leave => {
            const typeLabel = this.escapeHtml(leave.leaveTypeName || leave.leaveTypeCode || '-');
            const daysText = leave.totalDays + ' ' + (leave.totalDays > 1 ? this.translate('leaveDays', 'days') : this.translate('leaveDay', 'day'));

            return `
            <tr>
                <td>${leave.employeeId}</td>
                <td>${this.escapeHtml(this.displayName(leave))}</td>
                <td>${leave.department || '-'}</td>
                <td>${typeLabel}</td>
                <td>${this.formatDate(leave.startDate)}</td>
                <td>${this.formatDate(leave.endDate)}</td>
                <td>${daysText}</td>
                <td>${leave.approvedBy || '-'}</td>
            </tr>
        `;
        }).join('');
    }

    async populateEmployeeDropdown() {
        try {
            const response = await this.ajaxGet('/api/employees/active');
            if (response.success) {
                const select = document.getElementById('leave-employee');
                if (!select) return;
                // Keep the placeholder option
                const placeholder = select.querySelector('option[value=""]');
                select.innerHTML = '';
                if (placeholder) select.appendChild(placeholder);
                response.data.forEach(emp => {
                    const opt = document.createElement('option');
                    opt.value = emp.id;
                    opt.textContent = `${emp.employeeId} - ${this.displayName(emp)}`;
                    select.appendChild(opt);
                });
            }
        } catch (e) {
            console.error('Failed to load employees for dropdown:', e);
        }
    }

    async populateLeaveTypeDropdown() {
        try {
            const response = await this.ajaxGet('/api/leave-types/active');
            const select = document.getElementById('leave-type');
            if (!select || !response.success) return;
            this.leaveTypes = response.data;
            const placeholder = select.querySelector('option[value=""]');
            select.innerHTML = '';
            if (placeholder) select.appendChild(placeholder);
            response.data.forEach(type => {
                const opt = document.createElement('option');
                opt.value = type.id;
                opt.textContent = type.name || type.nameEn || type.code;
                select.appendChild(opt);
            });
        } catch (e) {
            console.error('Failed to load leave types for dropdown:', e);
        }
    }

    /** Recompute and show the inclusive number of days for the selected range. */
    updateLeaveDayCount() {
        const box = document.getElementById('leave-duration-box');
        const out = document.getElementById('leave-days-count');
        if (!box || !out) return;
        const start = document.getElementById('leave-start-date').value;
        const end = document.getElementById('leave-end-date').value;
        if (!start || !end) { box.style.display = 'none'; return; }
        const s = new Date(start), e = new Date(end);
        if (isNaN(s) || isNaN(e) || e < s) { box.style.display = 'none'; return; }
        const days = Math.round((e - s) / (1000 * 60 * 60 * 24)) + 1;
        const unit = days > 1 ? this.translate('leaveDays', 'days') : this.translate('leaveDay', 'day');
        out.textContent = days + ' ' + unit;
        box.style.display = '';
    }

    /**
     * Open the leave modal. With no id: a blank request form. With an id: load that leave and show
     * it for edit (PENDING/APPROVED) or read-only preview (REJECTED/CANCELLED).
     */
    async openLeaveModal(id) {
        const modal = document.getElementById('leave-modal');
        const title = document.getElementById('leave-modal-title');
        const submitBtn = document.getElementById('leave-submit-btn');
        const empSelect = document.getElementById('leave-employee');
        const currentBox = document.getElementById('leave-attachment-current');

        // Reset the form
        document.getElementById('leave-id-hidden').value = '';
        document.getElementById('leave-remove-attachment').value = 'false';
        empSelect.value = '';
        empSelect.disabled = false;
        document.getElementById('leave-type').value = '';
        document.getElementById('leave-start-date').value = '';
        document.getElementById('leave-end-date').value = '';
        document.getElementById('leave-reason').value = '';
        const fileInput = document.getElementById('leave-file');
        fileInput.value = '';
        currentBox.style.display = 'none';
        currentBox.innerHTML = '';
        document.getElementById('leave-duration-box').style.display = 'none';
        this.setLeaveFormReadonly(false);

        if (!id) {
            title.textContent = this.translate('leaveRequestLeave', 'Request Leave');
            submitBtn.style.display = '';
            submitBtn.textContent = this.translate('leaveSubmit', 'Submit Request');
            modal.classList.add('active');
            return;
        }

        try {
            const response = await this.ajaxGet(`/api/leaves/${id}`);
            if (!response.success) { this.showToast(response.message, 'error'); return; }
            const leave = response.data;
            const editable = leave.status === 'PENDING' || leave.status === 'APPROVED';

            document.getElementById('leave-id-hidden').value = leave.id;
            empSelect.value = leave.employeeDbId;
            empSelect.disabled = true; // employee is fixed once requested
            document.getElementById('leave-type').value = leave.leaveTypeId || '';
            document.getElementById('leave-start-date').value = leave.startDate || '';
            document.getElementById('leave-end-date').value = leave.endDate || '';
            document.getElementById('leave-reason').value = leave.reason || '';
            this.updateLeaveDayCount();
            this.renderCurrentAttachment(leave, editable);

            if (editable) {
                title.textContent = this.translate('leaveEditLeave', 'Edit Leave');
                submitBtn.style.display = '';
                submitBtn.textContent = this.translate('leaveSave', 'Save Changes');
                this.setLeaveFormReadonly(false);
                empSelect.disabled = true;
            } else {
                title.textContent = this.translate('leaveDetails', 'Leave Details');
                submitBtn.style.display = 'none';
                this.setLeaveFormReadonly(true);
            }
            modal.classList.add('active');
        } catch (e) {
            this.showToast(this.translate('operationFailed', 'Operation failed'), 'error');
        }
    }

    /** Enable/disable the editable inputs for preview-only (rejected/cancelled) leaves. */
    setLeaveFormReadonly(readonly) {
        ['leave-type', 'leave-start-date', 'leave-end-date', 'leave-reason', 'leave-file']
            .forEach(id => { const el = document.getElementById(id); if (el) el.disabled = readonly; });
    }

    /** Show the existing attachment (if any) inside the edit modal, with preview + remove controls. */
    renderCurrentAttachment(leave, editable) {
        const box = document.getElementById('leave-attachment-current');
        if (!leave.attachmentUrl) { box.style.display = 'none'; box.innerHTML = ''; return; }
        const name = this.escapeHtml(leave.attachmentFilename || 'attachment');
        const removeBtn = editable
            ? `<button type="button" class="btn btn-sm btn-secondary btn-icon" onclick="app.markLeaveAttachmentRemoved()" title="${this.translate('leaveRemoveAttachment', 'Remove attachment')}"><i class="fas fa-trash"></i></button>`
            : '';
        box.innerHTML = `
            <div style="display:flex;align-items:center;gap:8px;padding:8px 10px;background:var(--hk-bg-hover,#f1f5f9);border-radius:8px;">
                <i class="fas fa-paperclip"></i>
                <span style="flex:1;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${name}</span>
                <button type="button" class="btn btn-sm btn-secondary btn-icon" onclick="app.previewLeaveAttachment(${leave.id})" title="${this.translate('leaveAttachmentPreview', 'Preview')}"><i class="fas fa-eye"></i></button>
                ${removeBtn}
            </div>
            <small style="color:var(--hk-text-muted);">${this.translate('leaveReplaceHint', 'Choosing a new file replaces this one.')}</small>`;
        box.style.display = '';
    }

    /** Flag the current attachment for removal on save, and hide it from the modal. */
    markLeaveAttachmentRemoved() {
        document.getElementById('leave-remove-attachment').value = 'true';
        const box = document.getElementById('leave-attachment-current');
        box.style.display = 'none';
        box.innerHTML = '';
    }

    /**
     * Open the preview modal for a leave's attachment. Only the leave id is passed in (avoiding
     * untrusted filenames in markup); the content type / filename are fetched from the server.
     */
    async previewLeaveAttachment(id) {
        const url = `/api/leaves/${id}/attachment`;
        const body = document.getElementById('leave-attachment-preview-body');
        const link = document.getElementById('leave-attachment-download');
        link.href = url;
        let contentType = '', filename = '';
        try {
            const res = await this.ajaxGet(`/api/leaves/${id}`);
            if (res.success && res.data) {
                contentType = res.data.attachmentContentType || '';
                filename = res.data.attachmentFilename || '';
            }
        } catch (e) { /* fall back to a plain link below */ }

        if (contentType.startsWith('image/')) {
            body.innerHTML = `<img src="${url}" alt="${this.escapeHtml(filename)}" style="max-width:100%;max-height:70vh;border-radius:8px;">`;
        } else if (contentType === 'application/pdf') {
            body.innerHTML = `<iframe src="${url}" style="width:100%;height:70vh;border:none;" title="${this.escapeHtml(filename)}"></iframe>`;
        } else {
            body.innerHTML = `<p style="padding:20px;">${this.escapeHtml(filename || 'attachment')}</p>`;
        }
        document.getElementById('leave-attachment-modal').classList.add('active');
    }

    async saveLeave() {
        const typeValue = document.getElementById('leave-type').value;
        if (!typeValue) {
            this.showToast(this.translate('leaveSelectTypeRequired', 'Please select a leave type'), 'error');
            return;
        }
        const startDate = document.getElementById('leave-start-date').value;
        const endDate = document.getElementById('leave-end-date').value;
        if (!startDate || !endDate || new Date(endDate) < new Date(startDate)) {
            this.showToast(this.translate('leaveDateRangeInvalid', 'End date must be on or after the start date'), 'error');
            return;
        }
        const id = document.getElementById('leave-id-hidden').value;
        const fileInput = document.getElementById('leave-file');

        const form = new FormData();
        form.append('leaveTypeId', typeValue);
        form.append('startDate', startDate);
        form.append('endDate', endDate);
        form.append('reason', document.getElementById('leave-reason').value || '');
        if (fileInput.files && fileInput.files.length > 0) {
            form.append('file', fileInput.files[0]);
        }

        let url;
        if (id) {
            url = `/api/leaves/${id}/update`;
            form.append('removeAttachment', document.getElementById('leave-remove-attachment').value);
        } else {
            url = '/api/leaves';
            form.append('employeeDbId', document.getElementById('leave-employee').value);
        }

        try {
            const response = await this.ajaxUpload(url, form);
            if (response.success) {
                this.showToast(id
                    ? this.translate('leaveUpdated', 'Leave updated')
                    : this.translate('leaveCreated', 'Leave request created'), 'success');
                this.closeModal('leave-modal');
                this.refreshLeaveData();
            } else {
                this.showToast(response.message, 'error');
            }
        } catch (e) {
            this.showToast(this.translate('operationFailed', 'Operation failed'), 'error');
        }
    }

    async approveLeave(id) {
        if (!confirm(this.translate('leaveApproveConfirm', 'Approve this leave request?'))) return;
        try {
            const response = await this.ajaxPost(`/api/leaves/${id}/approve`);
            if (response.success) {
                this.showToast(this.translate('leaveApproved', 'Leave approved'), 'success');
                this.refreshLeaveData();
            }
        } catch (e) {
            this.showToast(this.translate('operationFailed', 'Operation failed'), 'error');
        }
    }

    async rejectLeave(id) {
        if (!confirm(this.translate('leaveRejectConfirm', 'Reject this leave request?'))) return;
        try {
            const response = await this.ajaxPost(`/api/leaves/${id}/reject`);
            if (response.success) {
                this.showToast(this.translate('leaveRejected', 'Leave rejected'), 'success');
                this.refreshLeaveData();
            }
        } catch (e) {
            this.showToast(this.translate('operationFailed', 'Operation failed'), 'error');
        }
    }

    async cancelLeave(id) {
        try {
            const response = await this.ajaxPost(`/api/leaves/${id}/cancel`);
            if (response.success) {
                this.showToast(this.translate('leaveCancelled', 'Leave cancelled'), 'success');
                this.refreshLeaveData();
            }
        } catch (e) {
            this.showToast(this.translate('operationFailed', 'Operation failed'), 'error');
        }
    }

    async deleteLeave(id) {
        if (!confirm(this.translate('leaveDeleteConfirm', 'Delete this leave record?'))) return;
        try {
            const response = await this.ajaxDelete(`/api/leaves/${id}`);
            if (response.success) {
                this.showToast(this.translate('leaveDeleted', 'Leave deleted'), 'success');
                this.refreshLeaveData();
            }
        } catch (e) {
            this.showToast(this.translate('operationFailed', 'Operation failed'), 'error');
        }
    }

    refreshLeaveData() {
        this.loadLeaves();
        this.loadActiveLeaves();
        this.loadPendingLeaves();
        this.loadApprovedLeaves();
        this.loadLeaveSummary();
    }

    filterLeaveTable(query) {
        const rows = document.querySelectorAll('#leaves-table-body tr');
        const lowerQuery = query.toLowerCase();
        rows.forEach(row => {
            const name = row.getAttribute('data-name') || '';
            const type = row.getAttribute('data-type') || '';
            row.style.display = (name.includes(lowerQuery) || type.includes(lowerQuery)) ? '' : 'none';
        });
    }

    // ==================== LEAVE TYPES PAGE ====================
    initLeaveTypesPage() {
        this.loadLeaveTypes();

        document.getElementById('btn-add-leave-type')?.addEventListener('click', () => {
            this.openLeaveTypeModal();
        });

        document.getElementById('leave-type-form')?.addEventListener('submit', (e) => {
            e.preventDefault();
            this.saveLeaveType();
        });

        const searchInput = document.getElementById('leave-type-search');
        if (searchInput) {
            searchInput.addEventListener('input', (e) => {
                const q = e.target.value.toLowerCase();
                document.querySelectorAll('#leave-types-table-body tr').forEach(row => {
                    const name = row.getAttribute('data-name') || '';
                    row.style.display = name.includes(q) ? '' : 'none';
                });
            });
        }
    }

    async loadLeaveTypes() {
        try {
            const response = await this.ajaxGet('/api/leave-types');
            if (response.success) {
                this.leaveTypesAll = response.data;
                this.renderLeaveTypesTable(response.data);
            }
        } catch (e) {
            console.error('Failed to load leave types:', e);
            this.showToast(this.translate('leaveTypesLoadFailed', 'Failed to load leave types'), 'error');
        }
    }

    renderLeaveTypesTable(types) {
        const tbody = document.getElementById('leave-types-table-body');
        if (!tbody) return;
        if (!types.length) {
            tbody.innerHTML = `<tr><td colspan="5" style="text-align:center;color:var(--hk-text-muted);padding:30px;">${this.translate('leaveTypesNoTypes', 'No leave types found')}</td></tr>`;
            return;
        }
        const canModify = this.can('LEAVES', 'MODIFY');
        const canDelete = this.can('LEAVES', 'DELETE');
        tbody.innerHTML = types.map(type => {
            const nameEn = this.escapeHtml(type.nameEn || type.code || '-');
            const nameKu = this.escapeHtml(type.nameKu || '-');
            const activeLabel = type.isActive
                ? this.translate('leaveTypesActive', 'Active')
                : this.translate('leaveTypesInactive', 'Inactive');
            const statusClass = type.isActive ? 'badge-approved' : 'badge-rejected';
            const usage = type.usageCount || 0;

            let actions = '';
            if (canModify) {
                actions += `<button class="btn btn-sm btn-secondary btn-icon" onclick="app.openLeaveTypeModal(${type.id})" title="${this.translate('leaveTypesEdit', 'Edit')}"><i class="fas fa-edit"></i></button>`;
            }
            if (canDelete) {
                if (type.isActive) {
                    actions += `<button class="btn btn-sm btn-secondary btn-icon" onclick="app.deactivateLeaveType(${type.id})" title="${this.translate('leaveTypesDeactivate', 'Deactivate')}"><i class="fas fa-ban"></i></button>`;
                }
                actions += `<button class="btn btn-sm btn-secondary btn-icon" onclick="app.deleteLeaveType(${type.id})" title="${this.translate('leaveTypesDelete', 'Delete')}"><i class="fas fa-trash"></i></button>`;
            }

            return `
            <tr data-name="${nameEn.toLowerCase()} ${nameKu.toLowerCase()}">
                <td>${nameEn}</td>
                <td dir="rtl">${nameKu}</td>
                <td>${usage}</td>
                <td><span class="badge ${statusClass}">${activeLabel}</span></td>
                <td>${actions || '-'}</td>
            </tr>`;
        }).join('');
    }

    openLeaveTypeModal(id) {
        const modal = document.getElementById('leave-type-modal');
        const title = document.getElementById('leave-type-modal-title');
        document.getElementById('leave-type-id-hidden').value = id || '';
        const type = id && this.leaveTypesAll ? this.leaveTypesAll.find(t => t.id === id) : null;
        document.getElementById('leave-type-name-en').value = type ? (type.nameEn || '') : '';
        document.getElementById('leave-type-name-ku').value = type ? (type.nameKu || '') : '';
        document.getElementById('leave-type-active').checked = type ? !!type.isActive : true;
        if (title) {
            title.textContent = type
                ? this.translate('leaveTypeModalEdit', 'Edit Leave Type')
                : this.translate('leaveTypeModalAdd', 'Add Leave Type');
        }
        modal.classList.add('active');
    }

    async saveLeaveType() {
        const id = document.getElementById('leave-type-id-hidden').value;
        const data = {
            nameEn: document.getElementById('leave-type-name-en').value.trim(),
            nameKu: document.getElementById('leave-type-name-ku').value.trim(),
            isActive: document.getElementById('leave-type-active').checked
        };
        if (!data.nameEn) {
            this.showToast(this.translate('leaveTypesOperationFailed', 'Operation failed'), 'error');
            return;
        }
        try {
            const response = id
                ? await this.ajaxPut(`/api/leave-types/${id}`, data)
                : await this.ajaxPost('/api/leave-types', data);
            if (response.success) {
                this.showToast(this.translate(id ? 'leaveTypeUpdated' : 'leaveTypeCreated', id ? 'Leave type updated' : 'Leave type created'), 'success');
                this.closeModal('leave-type-modal');
                this.loadLeaveTypes();
            } else {
                this.showToast(response.message || this.translate('leaveTypesOperationFailed', 'Operation failed'), 'error');
            }
        } catch (e) {
            this.showToast(this.translate('leaveTypesOperationFailed', 'Operation failed'), 'error');
        }
    }

    async deactivateLeaveType(id) {
        if (!confirm(this.translate('leaveTypesDeleteConfirm', 'Deactivate this leave type?'))) return;
        try {
            const response = await this.ajaxDelete(`/api/leave-types/${id}`);
            if (response.success) {
                this.showToast(this.translate('leaveTypeDeactivated', 'Leave type deactivated'), 'success');
                this.loadLeaveTypes();
            } else {
                this.showToast(response.message || this.translate('leaveTypesOperationFailed', 'Operation failed'), 'error');
            }
        } catch (e) {
            this.showToast(this.translate('leaveTypesOperationFailed', 'Operation failed'), 'error');
        }
    }

    async deleteLeaveType(id) {
        if (!confirm(this.translate('leaveTypesDeletePermanentConfirm', 'Permanently delete this leave type? Only possible if no leave uses it.'))) return;
        try {
            const response = await this.ajaxDelete(`/api/leave-types/${id}/permanent`);
            if (response.success) {
                this.showToast(this.translate('leaveTypeDeleted', 'Leave type deleted'), 'success');
                this.loadLeaveTypes();
            } else {
                this.showToast(response.message || this.translate('leaveTypesOperationFailed', 'Operation failed'), 'error');
            }
        } catch (e) {
            this.showToast(this.translate('leaveTypesOperationFailed', 'Operation failed'), 'error');
        }
    }

    formatDate(dateStr) {
        if (!dateStr) return '-';
        const date = new Date(dateStr);
        const locale = this.t.isRTL ? 'ku-Arab-IQ' : 'en-US';
        return date.toLocaleDateString(locale, { year: 'numeric', month: 'short', day: 'numeric' });
    }

    // ==================== GROUPS PAGE ====================
    initGroupsPage() {
        this.loadGroups();
        this.populateShiftDropdown();
        this.populateRuleDropdown();
        this.loadEmployeesForGroupModal();

        document.getElementById('btn-add-group')?.addEventListener('click', () => {
            this.openGroupModal();
        });

        document.getElementById('group-form')?.addEventListener('submit', (e) => {
            e.preventDefault();
            this.saveGroup();
        });

        const searchInput = document.getElementById('group-search');
        if (searchInput) {
            searchInput.addEventListener('input', (e) => {
                this.filterGroupTable(e.target.value);
            });
        }
    }

    async loadGroups() {
        try {
            const response = await this.ajaxGet('/api/groups');
            if (response.success) {
                this.renderGroupsTable(response.data);
            }
        } catch (e) {
            console.error('Failed to load groups:', e);
        }
    }

    renderGroupsTable(groups) {
        const tbody = document.getElementById('groups-table-body');
        if (!tbody) return;

        if (groups.length === 0) {
            tbody.innerHTML = `<tr><td colspan="8" style="text-align:center;color:var(--hk-text-muted);padding:30px;">${this.translate('groups.noGroups', 'No groups found')}</td></tr>`;
            return;
        }

        tbody.innerHTML = groups.map(g => `
            <tr data-name="${g.name.toLowerCase()}">
                <td>${g.id}</td>
                <td>${g.name}</td>
                <td>${g.description || '-'}</td>
                <td>${g.shiftName || '-'}</td>
                <td>${g.shiftRuleName || '-'}</td>
                <td>${g.employeeCount || 0}</td>
                <td>
                    <span class="badge ${g.isActive ? 'badge-present' : 'badge-absent'}">
                        ${g.isActive ? this.translate('active', 'Active') : this.translate('inactive', 'Inactive')}
                    </span>
                </td>
                <td>
                    <button class="btn btn-sm btn-secondary btn-icon" onclick="app.editGroup(${g.id})" title="${this.translate('edit', 'Edit')}">
                        <i class="fas fa-edit"></i>
                    </button>
                    <button class="btn btn-sm btn-secondary btn-icon" onclick="app.deleteGroup(${g.id})" title="${this.translate('delete', 'Delete')}">
                        <i class="fas fa-trash"></i>
                    </button>
                </td>
            </tr>
        `).join('');
    }

    async populateShiftDropdown() {
        try {
            const response = await this.ajaxGet('/api/shifts/active');
            if (response.success) {
                const select = document.getElementById('group-shift');
                if (!select) return;
                const placeholder = select.querySelector('option[value=""]');
                select.innerHTML = '';
                if (placeholder) select.appendChild(placeholder);
                response.data.forEach(shift => {
                    const opt = document.createElement('option');
                    opt.value = shift.id;
                    opt.textContent = `${shift.name} (${shift.startTime} - ${shift.endTime})`;
                    select.appendChild(opt);
                });
            }
        } catch (e) {
            console.error('Failed to load shifts for dropdown:', e);
        }
    }

    async populateRuleDropdown() {
        try {
            const response = await this.ajaxGet('/api/shift-rules/active');
            if (response.success) {
                const select = document.getElementById('group-rule');
                if (!select) return;
                const placeholder = select.querySelector('option[value=""]');
                select.innerHTML = '';
                if (placeholder) select.appendChild(placeholder);
                response.data.forEach(rule => {
                    const opt = document.createElement('option');
                    opt.value = rule.id;
                    opt.textContent = rule.name;
                    select.appendChild(opt);
                });
            }
        } catch (e) {
            console.error('Failed to load rules for dropdown:', e);
        }
    }

    async loadEmployeesForGroupModal() {
        try {
            const response = await this.ajaxGet('/api/employees/active');
            if (response.success) {
                this.groupModalEmployees = response.data;
            }
        } catch (e) {
            console.error('Failed to load employees for group modal:', e);
        }
    }

    renderGroupEmployeeCheckboxes(selectedIds = []) {
        const container = document.getElementById('group-employees-list');
        if (!container || !this.groupModalEmployees) return;

        if (this.groupModalEmployees.length === 0) {
            container.innerHTML = `<span style="color:var(--hk-text-muted);">${this.translate('groups.noEmployees', 'No employees available')}</span>`;
            return;
        }

        container.innerHTML = this.groupModalEmployees.map(emp => `
            <label style="display:flex;align-items:center;gap:8px;padding:4px 0;">
                <input type="checkbox" class="group-employee-check" value="${emp.id}" ${selectedIds.includes(emp.id) ? 'checked' : ''}>
                <span>${emp.employeeId} - ${this.escapeHtml(this.displayName(emp))}</span>
            </label>
        `).join('');
    }

    openGroupModal(group = null) {
        const modal = document.getElementById('group-modal');
        const title = document.getElementById('group-modal-title');

        title.textContent = group
            ? this.translate('groups.modal.edit', 'Edit Group')
            : this.translate('groups.modal.add', 'Add Group');

        document.getElementById('group-id-hidden').value = group?.id || '';
        document.getElementById('group-name').value = group?.name || '';
        document.getElementById('group-description').value = group?.description || '';
        document.getElementById('group-shift').value = group?.shiftId || '';
        document.getElementById('group-rule').value = group?.shiftRuleId || '';

        this.renderGroupEmployeeCheckboxes(group?.employeeIds || []);

        modal.classList.add('active');
    }

    async saveGroup() {
        const id = document.getElementById('group-id-hidden').value;
        const selectedEmployeeIds = Array.from(document.querySelectorAll('.group-employee-check:checked'))
            .map(cb => parseInt(cb.value));

        const data = {
            name: document.getElementById('group-name').value,
            description: document.getElementById('group-description').value,
            shiftId: document.getElementById('group-shift').value ? parseInt(document.getElementById('group-shift').value) : null,
            shiftRuleId: document.getElementById('group-rule').value ? parseInt(document.getElementById('group-rule').value) : null,
            employeeIds: selectedEmployeeIds,
            isActive: true
        };

        try {
            const response = id
                ? await this.ajaxPut(`/api/groups/${id}`, data)
                : await this.ajaxPost('/api/groups', data);

            if (response.success) {
                this.showToast(
                    id ? this.translate('groups.updated', 'Group updated') : this.translate('groups.created', 'Group created'),
                    'success'
                );
                this.closeModal('group-modal');
                this.loadGroups();
            } else {
                this.showToast(response.message, 'error');
            }
        } catch (e) {
            this.showToast(this.translate('operationFailed', 'Operation failed'), 'error');
        }
    }

    async editGroup(id) {
        try {
            const response = await this.ajaxGet(`/api/groups/${id}`);
            if (response.success) {
                this.openGroupModal(response.data);
            }
        } catch (e) {
            this.showToast(this.translate('groups.loadFailed', 'Failed to load group'), 'error');
        }
    }

    async deleteGroup(id) {
        const usePermanent = confirm(this.translate('groups.deletePermanentConfirm', 'Do you want to PERMANENTLY delete this group?\n\nClick OK for permanent delete (cannot be undone)\nClick Cancel to just deactivate'));
        
        if (usePermanent) {
            if (!confirm(this.translate('groups.deletePermanentWarning', 'WARNING: This will permanently delete the group and remove all employee assignments. This action CANNOT be undone!\n\nAre you absolutely sure?'))) {
                return;
            }
            try {
                const response = await this.ajaxDelete(`/api/groups/${id}/permanent`);
                if (response.success) {
                    this.showToast(this.translate('groups.permanentlyDeleted', 'Group permanently deleted'), 'success');
                    this.loadGroups();
                } else {
                    this.showToast(response.message || this.translate('groups.deleteFailed', 'Delete failed'), 'error');
                }
            } catch (e) {
                this.showToast(this.translate('groups.deleteFailed', 'Delete failed'), 'error');
            }
        } else {
            if (!confirm(this.translate('groups.deleteConfirm', 'Are you sure you want to delete this group?'))) return;
            try {
                const response = await this.ajaxDelete(`/api/groups/${id}`);
                if (response.success) {
                    this.showToast(this.translate('groups.deleted', 'Group deleted'), 'success');
                    this.loadGroups();
                }
            } catch (e) {
                this.showToast(this.translate('groups.deleteFailed', 'Delete failed'), 'error');
            }
        }
    }

    filterGroupTable(query) {
        const rows = document.querySelectorAll('#groups-table-body tr');
        const lowerQuery = query.toLowerCase();
        rows.forEach(row => {
            const name = row.getAttribute('data-name') || '';
            row.style.display = name.includes(lowerQuery) ? '' : 'none';
        });
    }

    // ==================== SHIFTS PAGE ====================
    initShiftsPage() {
        this.loadShifts();

        document.getElementById('btn-add-shift')?.addEventListener('click', () => {
            this.openShiftModal();
        });

        document.getElementById('shift-form')?.addEventListener('submit', (e) => {
            e.preventDefault();
            this.saveShift();
        });
    }

    async loadShifts() {
        try {
            const response = await this.ajaxGet('/api/shifts');
            if (response.success) {
                this.renderShiftsTable(response.data);
            }
        } catch (e) {
            console.error('Failed to load shifts:', e);
        }
    }

    renderShiftsTable(shifts) {
        const tbody = document.getElementById('shifts-table-body');
        if (!tbody) return;

        if (shifts.length === 0) {
            tbody.innerHTML = `<tr><td colspan="10" style="text-align:center;color:var(--hk-text-muted);padding:30px;">${this.translate('shifts.noShifts', 'No shifts found')}</td></tr>`;
            return;
        }

        tbody.innerHTML = shifts.map(s => {
            const days = s.workingDays ? s.workingDays.split(',').map(d => d.substring(0, 3)).join(', ') : '-';
            return `
            <tr>
                <td>${s.id}</td>
                <td>${s.name}</td>
                <td>${s.startTime || '-'}</td>
                <td>${s.endTime || '-'}</td>
                <td>${s.lateThresholdMinutes != null ? s.lateThresholdMinutes + ' min' : '-'}</td>
                <td>${s.earlyLeaveThresholdMinutes != null ? s.earlyLeaveThresholdMinutes + ' min' : '-'}</td>
                <td style="font-size:11px;">${days}</td>
                <td>${s.groupCount || 0}</td>
                <td>
                    <span class="badge ${s.isActive ? 'badge-present' : 'badge-absent'}">
                        ${s.isActive ? this.translate('active', 'Active') : this.translate('inactive', 'Inactive')}
                    </span>
                </td>
                <td>
                    <button class="btn btn-sm btn-secondary btn-icon" onclick="app.editShift(${s.id})" title="${this.translate('edit', 'Edit')}">
                        <i class="fas fa-edit"></i>
                    </button>
                    <button class="btn btn-sm btn-secondary btn-icon" onclick="app.deleteShift(${s.id})" title="${this.translate('delete', 'Delete')}">
                        <i class="fas fa-trash"></i>
                    </button>
                </td>
            </tr>
        `;
        }).join('');
    }

    openShiftModal(shift = null) {
        const modal = document.getElementById('shift-modal');
        const title = document.getElementById('shift-modal-title');

        title.textContent = shift
            ? this.translate('shifts.modal.edit', 'Edit Shift')
            : this.translate('shifts.modal.add', 'Add Shift');

        document.getElementById('shift-id-hidden').value = shift?.id || '';
        document.getElementById('shift-name').value = shift?.name || '';
        document.getElementById('shift-description').value = shift?.description || '';
        document.getElementById('shift-start-time').value = shift?.startTime || '08:00';
        document.getElementById('shift-end-time').value = shift?.endTime || '17:00';
        document.getElementById('shift-late-threshold').value = shift?.lateThresholdMinutes ?? 15;
        document.getElementById('shift-early-leave').value = shift?.earlyLeaveThresholdMinutes ?? 15;
        document.getElementById('shift-break-start').value = shift?.breakStart || '';
        document.getElementById('shift-break-end').value = shift?.breakEnd || '';

        // Set working days checkboxes
        const workingDays = shift?.workingDays ? shift.workingDays.split(',') : ['MONDAY','TUESDAY','WEDNESDAY','THURSDAY','FRIDAY'];
        document.querySelectorAll('.working-day').forEach(cb => {
            cb.checked = workingDays.includes(cb.value);
        });

        modal.classList.add('active');
    }

    async saveShift() {
        const id = document.getElementById('shift-id-hidden').value;
        const workingDays = Array.from(document.querySelectorAll('.working-day:checked'))
            .map(cb => cb.value)
            .join(',');

        const data = {
            name: document.getElementById('shift-name').value,
            description: document.getElementById('shift-description').value,
            startTime: document.getElementById('shift-start-time').value,
            endTime: document.getElementById('shift-end-time').value,
            lateThresholdMinutes: parseInt(document.getElementById('shift-late-threshold').value) || 15,
            earlyLeaveThresholdMinutes: parseInt(document.getElementById('shift-early-leave').value) || 15,
            breakStart: document.getElementById('shift-break-start').value || null,
            breakEnd: document.getElementById('shift-break-end').value || null,
            workingDays: workingDays,
            isActive: true
        };

        try {
            const response = id
                ? await this.ajaxPut(`/api/shifts/${id}`, data)
                : await this.ajaxPost('/api/shifts', data);

            if (response.success) {
                this.showToast(
                    id ? this.translate('shifts.updated', 'Shift updated') : this.translate('shifts.created', 'Shift created'),
                    'success'
                );
                this.closeModal('shift-modal');
                this.loadShifts();
            } else {
                this.showToast(response.message, 'error');
            }
        } catch (e) {
            this.showToast(this.translate('operationFailed', 'Operation failed'), 'error');
        }
    }

    async editShift(id) {
        try {
            const response = await this.ajaxGet(`/api/shifts/${id}`);
            if (response.success) {
                this.openShiftModal(response.data);
            }
        } catch (e) {
            this.showToast(this.translate('shifts.loadFailed', 'Failed to load shift'), 'error');
        }
    }

    async deleteShift(id) {
        const usePermanent = confirm(this.translate('shifts.deletePermanentConfirm', 'Do you want to PERMANENTLY delete this shift?\n\nClick OK for permanent delete (cannot be undone)\nClick Cancel to just deactivate'));
        
        if (usePermanent) {
            if (!confirm(this.translate('shifts.deletePermanentWarning', 'WARNING: This will permanently delete the shift and remove it from all groups. This action CANNOT be undone!\n\nAre you absolutely sure?'))) {
                return;
            }
            try {
                const response = await this.ajaxDelete(`/api/shifts/${id}/permanent`);
                if (response.success) {
                    this.showToast(this.translate('shifts.permanentlyDeleted', 'Shift permanently deleted'), 'success');
                    this.loadShifts();
                } else {
                    this.showToast(response.message || this.translate('shifts.deleteFailed', 'Delete failed'), 'error');
                }
            } catch (e) {
                this.showToast(this.translate('shifts.deleteFailed', 'Delete failed'), 'error');
            }
        } else {
            if (!confirm(this.translate('shifts.deleteConfirm', 'Are you sure you want to delete this shift?'))) return;
            try {
                const response = await this.ajaxDelete(`/api/shifts/${id}`);
                if (response.success) {
                    this.showToast(this.translate('shifts.deleted', 'Shift deleted'), 'success');
                    this.loadShifts();
                }
            } catch (e) {
                this.showToast(this.translate('shifts.deleteFailed', 'Delete failed'), 'error');
            }
        }
    }

    // ==================== SHIFT RULES PAGE ====================
    initShiftRulesPage() {
        this.loadShiftRules();

        document.getElementById('btn-add-rule')?.addEventListener('click', () => {
            this.openRuleModal();
        });

        document.getElementById('rule-form')?.addEventListener('submit', (e) => {
            e.preventDefault();
            this.saveRule();
        });
    }

    async loadShiftRules() {
        try {
            const response = await this.ajaxGet('/api/shift-rules');
            if (response.success) {
                this.renderRulesTable(response.data);
            }
        } catch (e) {
            console.error('Failed to load shift rules:', e);
        }
    }

    renderRulesTable(rules) {
        const tbody = document.getElementById('rules-table-body');
        if (!tbody) return;

        if (rules.length === 0) {
            tbody.innerHTML = `<tr><td colspan="10" style="text-align:center;color:var(--hk-text-muted);padding:30px;">${this.translate('shiftRules.noRules', 'No shift rules found')}</td></tr>`;
            return;
        }

        tbody.innerHTML = rules.map(r => `
            <tr>
                <td>${r.id}</td>
                <td>${r.name}</td>
                <td>${r.lateThresholdMinutes != null ? r.lateThresholdMinutes + ' min' : '-'}</td>
                <td>${r.earlyLeaveThresholdMinutes != null ? r.earlyLeaveThresholdMinutes + ' min' : '-'}</td>
                <td>${r.absentAfterMinutes != null ? r.absentAfterMinutes + ' min' : '-'}</td>
                <td>${r.gracePeriodMinutes != null ? r.gracePeriodMinutes + ' min' : '-'}</td>
                <td>${r.groupCount || 0}</td>
                <td>${r.scheduleCount || 0}</td>
                <td>
                    <span class="badge ${r.isActive ? 'badge-present' : 'badge-absent'}">
                        ${r.isActive ? this.translate('active', 'Active') : this.translate('inactive', 'Inactive')}
                    </span>
                </td>
                <td>
                    <button class="btn btn-sm btn-secondary btn-icon" onclick="app.editRule(${r.id})" title="${this.translate('edit', 'Edit')}">
                        <i class="fas fa-edit"></i>
                    </button>
                    <button class="btn btn-sm btn-secondary btn-icon" onclick="app.deleteRule(${r.id})" title="${this.translate('delete', 'Delete')}">
                        <i class="fas fa-trash"></i>
                    </button>
                </td>
            </tr>
        `).join('');
    }

    openRuleModal(rule = null) {
        const modal = document.getElementById('rule-modal');
        const title = document.getElementById('rule-modal-title');

        title.textContent = rule
            ? this.translate('shiftRules.modal.edit', 'Edit Rule')
            : this.translate('shiftRules.modal.add', 'Add Rule');

        document.getElementById('rule-id-hidden').value = rule?.id || '';
        document.getElementById('rule-name').value = rule?.name || '';
        document.getElementById('rule-description').value = rule?.description || '';
        document.getElementById('rule-late-threshold').value = rule?.lateThresholdMinutes ?? 15;
        document.getElementById('rule-early-leave').value = rule?.earlyLeaveThresholdMinutes ?? 15;
        document.getElementById('rule-absent-after').value = rule?.absentAfterMinutes ?? 240;
        document.getElementById('rule-grace-period').value = rule?.gracePeriodMinutes ?? 0;
        document.getElementById('rule-max-hours').value = rule?.maxWorkHours ?? '';
        document.getElementById('rule-require-checkin').value = rule?.requireCheckIn !== false ? 'true' : 'false';

        modal.classList.add('active');
    }

    async saveRule() {
        const id = document.getElementById('rule-id-hidden').value;
        const maxHours = document.getElementById('rule-max-hours').value;
        const data = {
            name: document.getElementById('rule-name').value,
            description: document.getElementById('rule-description').value,
            lateThresholdMinutes: parseInt(document.getElementById('rule-late-threshold').value) || 15,
            earlyLeaveThresholdMinutes: parseInt(document.getElementById('rule-early-leave').value) || 15,
            absentAfterMinutes: parseInt(document.getElementById('rule-absent-after').value) || 240,
            gracePeriodMinutes: parseInt(document.getElementById('rule-grace-period').value) || 0,
            maxWorkHours: maxHours ? parseFloat(maxHours) : null,
            requireCheckIn: document.getElementById('rule-require-checkin').value === 'true',
            requireCheckOut: true,
            isActive: true
        };

        try {
            const response = id
                ? await this.ajaxPut(`/api/shift-rules/${id}`, data)
                : await this.ajaxPost('/api/shift-rules', data);

            if (response.success) {
                this.showToast(
                    id ? this.translate('shiftRules.updated', 'Rule updated') : this.translate('shiftRules.created', 'Rule created'),
                    'success'
                );
                this.closeModal('rule-modal');
                this.loadShiftRules();
            } else {
                this.showToast(response.message, 'error');
            }
        } catch (e) {
            this.showToast(this.translate('operationFailed', 'Operation failed'), 'error');
        }
    }

    async editRule(id) {
        try {
            const response = await this.ajaxGet(`/api/shift-rules/${id}`);
            if (response.success) {
                this.openRuleModal(response.data);
            }
        } catch (e) {
            this.showToast(this.translate('shiftRules.loadFailed', 'Failed to load rule'), 'error');
        }
    }

    async deleteRule(id) {
        const usePermanent = confirm(this.translate('shiftRules.deletePermanentConfirm', 'Do you want to PERMANENTLY delete this rule?\n\nClick OK for permanent delete (cannot be undone)\nClick Cancel to just deactivate'));
        
        if (usePermanent) {
            if (!confirm(this.translate('shiftRules.deletePermanentWarning', 'WARNING: This will permanently delete the rule and remove it from all groups and schedules. This action CANNOT be undone!\n\nAre you absolutely sure?'))) {
                return;
            }
            try {
                const response = await this.ajaxDelete(`/api/shift-rules/${id}/permanent`);
                if (response.success) {
                    this.showToast(this.translate('shiftRules.permanentlyDeleted', 'Rule permanently deleted'), 'success');
                    this.loadShiftRules();
                } else {
                    this.showToast(response.message || this.translate('shiftRules.deleteFailed', 'Delete failed'), 'error');
                }
            } catch (e) {
                this.showToast(this.translate('shiftRules.deleteFailed', 'Delete failed'), 'error');
            }
        } else {
            if (!confirm(this.translate('shiftRules.deleteConfirm', 'Are you sure you want to delete this rule?'))) return;
            try {
                const response = await this.ajaxDelete(`/api/shift-rules/${id}`);
                if (response.success) {
                    this.showToast(this.translate('shiftRules.deleted', 'Rule deleted'), 'success');
                    this.loadShiftRules();
                }
            } catch (e) {
                this.showToast(this.translate('shiftRules.deleteFailed', 'Delete failed'), 'error');
            }
        }
    }

    // ==================== SHIFT SCHEDULE PAGE ====================
    initShiftSchedulePage() {
        this.loadShiftSchedules();
        this.populateScheduleDropdowns();

        document.getElementById('btn-add-schedule')?.addEventListener('click', () => {
            this.openScheduleModal();
        });

        document.getElementById('schedule-form')?.addEventListener('submit', (e) => {
            e.preventDefault();
            this.saveSchedule();
        });
    }

    async loadShiftSchedules() {
        try {
            const response = await this.ajaxGet('/api/shift-schedules');
            if (response.success) {
                this.renderSchedulesTable(response.data);
            }
        } catch (e) {
            console.error('Failed to load shift schedules:', e);
        }
    }

    renderSchedulesTable(schedules) {
        const tbody = document.getElementById('schedules-table-body');
        if (!tbody) return;

        if (schedules.length === 0) {
            tbody.innerHTML = `<tr><td colspan="10" style="text-align:center;color:var(--hk-text-muted);padding:30px;">${this.translate('shiftSchedule.noSchedules', 'No shift schedules found')}</td></tr>`;
            return;
        }

        tbody.innerHTML = schedules.map(s => `
            <tr>
                <td>${s.id}</td>
                <td>${s.groupName || '-'}</td>
                <td>${s.shiftName || '-'} (${s.shiftStartTime || ''} - ${s.shiftEndTime || ''})</td>
                <td>${s.ruleName || '-'}</td>
                <td>${this.formatDate(s.startDate)}</td>
                <td>${this.formatDate(s.endDate)}</td>
                <td>${s.employeeCount || 0}</td>
                <td>
                    ${s.currentlyActive
                        ? `<span class="badge badge-present">${this.translate('shiftSchedule.active', 'Active')}</span>`
                        : `<span class="badge badge-absent">${this.translate('shiftSchedule.inactive', 'Inactive')}</span>`}
                </td>
                <td>
                    <span class="badge ${s.isActive ? 'badge-present' : 'badge-absent'}">
                        ${s.isActive ? this.translate('active', 'Active') : this.translate('inactive', 'Inactive')}
                    </span>
                </td>
                <td>
                    <button class="btn btn-sm btn-secondary btn-icon" onclick="app.editSchedule(${s.id})" title="${this.translate('edit', 'Edit')}">
                        <i class="fas fa-edit"></i>
                    </button>
                    <button class="btn btn-sm btn-secondary btn-icon" onclick="app.deleteSchedule(${s.id})" title="${this.translate('delete', 'Delete')}">
                        <i class="fas fa-trash"></i>
                    </button>
                </td>
            </tr>
        `).join('');
    }

    async populateScheduleDropdowns() {
        try {
            const [groupsRes, shiftsRes, rulesRes] = await Promise.all([
                this.ajaxGet('/api/groups/active'),
                this.ajaxGet('/api/shifts/active'),
                this.ajaxGet('/api/shift-rules/active')
            ]);

            if (groupsRes.success) {
                const select = document.getElementById('schedule-group');
                if (select) {
                    const placeholder = select.querySelector('option[value=""]');
                    select.innerHTML = '';
                    if (placeholder) select.appendChild(placeholder);
                    groupsRes.data.forEach(g => {
                        const opt = document.createElement('option');
                        opt.value = g.id;
                        opt.textContent = g.name;
                        select.appendChild(opt);
                    });
                }
            }

            if (shiftsRes.success) {
                const select = document.getElementById('schedule-shift');
                if (select) {
                    const placeholder = select.querySelector('option[value=""]');
                    select.innerHTML = '';
                    if (placeholder) select.appendChild(placeholder);
                    shiftsRes.data.forEach(s => {
                        const opt = document.createElement('option');
                        opt.value = s.id;
                        opt.textContent = `${s.name} (${s.startTime} - ${s.endTime})`;
                        select.appendChild(opt);
                    });
                }
            }

            if (rulesRes.success) {
                const select = document.getElementById('schedule-rule');
                if (select) {
                    const placeholder = select.querySelector('option[value=""]');
                    select.innerHTML = '';
                    if (placeholder) select.appendChild(placeholder);
                    rulesRes.data.forEach(r => {
                        const opt = document.createElement('option');
                        opt.value = r.id;
                        opt.textContent = r.name;
                        select.appendChild(opt);
                    });
                }
            }
        } catch (e) {
            console.error('Failed to load dropdown data:', e);
        }
    }

    openScheduleModal(schedule = null) {
        const modal = document.getElementById('schedule-modal');
        const title = document.getElementById('schedule-modal-title');

        title.textContent = schedule
            ? this.translate('shiftSchedule.modal.edit', 'Edit Schedule')
            : this.translate('shiftSchedule.modal.add', 'Add Schedule');

        document.getElementById('schedule-id-hidden').value = schedule?.id || '';
        document.getElementById('schedule-group').value = schedule?.groupId || '';
        document.getElementById('schedule-shift').value = schedule?.shiftId || '';
        document.getElementById('schedule-rule').value = schedule?.ruleId || '';
        document.getElementById('schedule-start-date').value = schedule?.startDate || '';
        document.getElementById('schedule-end-date').value = schedule?.endDate || '';
        document.getElementById('schedule-notes').value = schedule?.notes || '';

        modal.classList.add('active');
    }

    async saveSchedule() {
        const id = document.getElementById('schedule-id-hidden').value;
        const data = {
            groupId: parseInt(document.getElementById('schedule-group').value),
            shiftId: parseInt(document.getElementById('schedule-shift').value),
            ruleId: document.getElementById('schedule-rule').value ? parseInt(document.getElementById('schedule-rule').value) : null,
            startDate: document.getElementById('schedule-start-date').value,
            endDate: document.getElementById('schedule-end-date').value,
            notes: document.getElementById('schedule-notes').value,
            isActive: true
        };

        try {
            const response = id
                ? await this.ajaxPut(`/api/shift-schedules/${id}`, data)
                : await this.ajaxPost('/api/shift-schedules', data);

            if (response.success) {
                this.showToast(
                    id ? this.translate('shiftSchedule.updated', 'Schedule updated') : this.translate('shiftSchedule.created', 'Schedule created'),
                    'success'
                );
                this.closeModal('schedule-modal');
                this.loadShiftSchedules();
            } else {
                this.showToast(response.message, 'error');
            }
        } catch (e) {
            this.showToast(this.translate('operationFailed', 'Operation failed'), 'error');
        }
    }

    async editSchedule(id) {
        try {
            const response = await this.ajaxGet(`/api/shift-schedules/${id}`);
            if (response.success) {
                this.openScheduleModal(response.data);
            }
        } catch (e) {
            this.showToast(this.translate('shiftSchedule.loadFailed', 'Failed to load schedule'), 'error');
        }
    }

    async deleteSchedule(id) {
        if (!confirm(this.translate('shiftSchedule.deleteConfirm', 'Are you sure you want to delete this schedule?'))) return;

        try {
            const response = await this.ajaxDelete(`/api/shift-schedules/${id}`);
            if (response.success) {
                this.showToast(this.translate('shiftSchedule.deleted', 'Schedule deleted'), 'success');
                this.loadShiftSchedules();
            }
        } catch (e) {
            this.showToast(this.translate('shiftSchedule.deleteFailed', 'Delete failed'), 'error');
        }
    }

    // ==================== UTILITIES ====================
    initNavigation() {
        const currentPath = window.location.pathname;
        document.querySelectorAll('.nav-item').forEach(item => {
            const href = item.getAttribute('href');
            if (href === currentPath || (currentPath === '/' && href === '/')) {
                item.classList.add('active');
            }
        });
    }

    initTooltips() {
        // Simple tooltip implementation
        document.querySelectorAll('[title]').forEach(el => {
            el.addEventListener('mouseenter', (e) => {
                // Tooltip logic can be expanded
            });
        });
    }

    startSyncIndicator() {
        const dot = document.getElementById('sync-dot');
        if (dot) {
            setInterval(() => {
                dot.classList.add('syncing');
                setTimeout(() => dot.classList.remove('syncing'), 500);
            }, 2000);
        }
    }

    refreshCurrentData() {
        if (this.currentPage === '/' || this.currentPage === '/dashboard') {
            this.loadDashboardStats();
            this.loadRecentDetections();
        } else if (this.currentPage === '/attendance') {
            this.loadAttendanceRecords();
        }
    }

    formatTime(dateTimeStr) {
        if (!dateTimeStr) return '-';
        const date = new Date(dateTimeStr);
        if (Number.isNaN(date.getTime())) return '-';
        return [date.getHours(), date.getMinutes(), date.getSeconds()]
            .map(value => String(value).padStart(2, '0'))
            .join(':');
    }

    showToast(message, type = 'info') {
        const toast = document.createElement('div');
        toast.className = `alert alert-${type} show`;
        const isRTL = this.t.isRTL;
        toast.style.cssText = isRTL
            ? 'position:fixed;top:20px;left:20px;z-index:9999;min-width:250px;'
            : 'position:fixed;top:20px;right:20px;z-index:9999;min-width:250px;';
        toast.textContent = message;
        document.body.appendChild(toast);

        setTimeout(() => {
            toast.remove();
        }, 3000);
    }

    closeModal(modalId) {
        document.getElementById(modalId)?.classList.remove('active');
    }
}

// Close modals on overlay click
document.addEventListener('click', (e) => {
    if (e.target.classList.contains('modal-overlay')) {
        e.target.classList.remove('active');
    }
});

// Initialize app. A top-level `const` is NOT a property of window, so expose it explicitly:
// security-admin.js and dashboard.js look for `window.app`.
const app = new AttendanceApp();
window.app = app;
