/*
 * Reports page (/reports): per-group attendance lists with an A4 colored report document
 * that is reused for the on-screen preview, Print (hidden iframe), PDF (html2pdf.js) and
 * a real Excel workbook (ExcelJS).
 *
 * URL contract (from dashboard tiles): /reports?group=<key|all>&status=<statusKey>&date=YYYY-MM-DD&auto=1
 * (&to=YYYY-MM-DD makes it a period report: one row per employee per day)
 *
 * Note: this file is loaded before app.js (layout puts app.js after the content), so window.app
 * is only used lazily, never at load time.
 */
(function () {
    'use strict';

    const T = window.reportI18n || {};
    const IS_RTL = !!T.isRTL;
    const DIR = IS_RTL ? 'rtl' : 'ltr';
    const LANG = T.lang || (IS_RTL ? 'ku' : 'en');

    const FONT_STACK = "Calibri, Carlito, 'UniQAIDAR_Hemin', 'Segoe UI', Arial, sans-serif";
    const BRAND = '#1f3a68';
    const BRAND_BG = '#EEF2F8';
    const LOGO_PATH = '/images/logo.png';

    const HTML2PDF_URL = 'https://cdnjs.cloudflare.com/ajax/libs/html2pdf.js/0.10.1/html2pdf.bundle.min.js';
    const EXCELJS_URL = 'https://cdnjs.cloudflare.com/ajax/libs/exceljs/4.4.0/exceljs.min.js';

    /** Same palette as the dashboard group rows (pick by colorIndex % 8). */
    const GROUP_PALETTE = [
        { bg: '#EEF4FF', accent: '#3B6FD8' },
        { bg: '#ECF8F1', accent: '#2E9E5B' },
        { bg: '#FFF6E8', accent: '#D98A1C' },
        { bg: '#F5EEFF', accent: '#7E57C2' },
        { bg: '#E9F8F8', accent: '#1F9E9A' },
        { bg: '#FFEFF1', accent: '#D2455A' },
        { bg: '#F1F3F6', accent: '#56657A' },
        { bg: '#FBF7E6', accent: '#A88914' }
    ];

    const STATUS_KEYS = ['total', 'present', 'inwork', 'checkedout', 'late', 'absent', 'onleave'];
    /** The summary uses one light color for every status. */
    const SUMMARY_BG = '#F4F6F9';
    const SECTION_BG = '#EDF0F5';
    /** Whole-row highlight; every other state stays white. */
    const ROW_COLORS = { late: '#FFF9D6', earlyLeave: '#FFEBD6', absent: '#FDE4E4', onLeave: '#E4F6E6' };

    const MAX_DAYS = 31; // same limit as DashboardService.MAX_REPORT_DAYS

    /** Report page geometry in mm (A4 portrait). */
    const PAGE = { contentWidth: 190, margin: [10, 10, 12, 10] };
    PAGE.contentHeight = 297 - PAGE.margin[0] - PAGE.margin[2];

    const state = {
        groups: [],          // from /api/dashboard/groups
        totals: null,
        groupsDate: null,
        report: null,        // last generated report model
        busy: false,
        requestSeq: 0,
        groupsSeq: 0
    };

    // ------------------------------------------------------------------ helpers

    const $ = (id) => document.getElementById(id);

    function esc(value) {
        return String(value ?? '')
            .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
    }

    function toast(message, type) {
        if (window.app && typeof window.app.showToast === 'function') {
            window.app.showToast(message, type || 'info');
        } else {
            console[type === 'error' ? 'error' : 'log'](message);
        }
    }

    function pad2(n) { return String(n).padStart(2, '0'); }

    /** Local YYYY-MM-DD (never toISOString: that is UTC and shifts the day). */
    function localDate(d) {
        d = d || new Date();
        return d.getFullYear() + '-' + pad2(d.getMonth() + 1) + '-' + pad2(d.getDate());
    }

    /** Number of days from..to, both included. */
    function daysBetween(from, to) {
        return Math.round((Date.parse(to + 'T00:00:00Z') - Date.parse(from + 'T00:00:00Z')) / 86400000) + 1;
    }

    /** "2026-12-22T08:03:11" -> "08:03" by slicing (server sends local time without zone). */
    function hhmm(value) {
        if (!value) return '';
        const s = String(value);
        const t = s.indexOf('T') >= 0 ? s.split('T')[1] : (s.length >= 16 ? s.slice(11) : s);
        return t ? t.slice(0, 5) : '';
    }

    function fmtHours(v) {
        if (v === null || v === undefined || v === '' || isNaN(Number(v))) return '';
        return Number(v).toFixed(1);
    }

    function isValidDate(s) { return /^\d{4}-\d{2}-\d{2}$/.test(s || ''); }

    function paletteFor(group) {
        if (!group) return { bg: BRAND_BG, accent: BRAND };
        const idx = Number(group.colorIndex);
        return GROUP_PALETTE[(isNaN(idx) ? 0 : Math.abs(idx)) % GROUP_PALETTE.length];
    }

    function groupLabel(group) {
        if (!group) return T.allGroups || 'All groups';
        return group.name || T.noGroup || 'No group';
    }

    function statusLabel(key) {
        return (T.statusLabels && T.statusLabels[key]) || key;
    }

    /** Summary labels: the dashboard texts say "today", so other days and periods use the plain state names. */
    const SUMMARY_STATES = { present: 'present', inwork: 'inWork', checkedout: 'checkedOut', late: 'late', absent: 'absent', onleave: 'onLeave' };
    function summaryLabel(model, key) {
        const isToday = !model.dateTo && model.date === localDate();
        return (!isToday && T.state && T.state[SUMMARY_STATES[key]]) || statusLabel(key);
    }

    function keyOfEmployeeGroup(emp) {
        return emp.groupId === null || emp.groupId === undefined ? 'none' : String(emp.groupId);
    }

    function findGroup(groups, key) {
        return groups.find(g => String(g.key) === String(key)) || null;
    }

    /** Reports show the Kurdish name only; the other name is used just when no Kurdish name is stored. */
    function displayName(emp) {
        return String(emp.nameKurdish || '').trim() || String(emp.name || '').trim() || '-';
    }

    /** State(s) of a row, derived from its record, the absent / on-leave flags and the selected list. */
    function rowStates(emp, listKey) {
        const st = emp.status || null;
        if (listKey === 'absent' || st === 'ABSENT') return ['absent'];
        if (listKey === 'onleave' || st === 'ON_LEAVE') return ['onLeave'];
        const hasRecord = !!(emp.checkIn || emp.checkOut || (st && st !== 'UNKNOWN'));
        if (!hasRecord) return [emp.onLeave ? 'onLeave' : (emp.absent ? 'absent' : 'noRecord')];
        const out = [];
        if (st === 'LATE') out.push('late');
        else if (st === 'EARLY_LEAVE') out.push('earlyLeave');
        else out.push('present');
        if (emp.workState === 'IN_PROGRESS') out.push('inWork');
        else if (emp.workState === 'CHECKED_OUT' && st !== 'EARLY_LEAVE') out.push('checkedOut');
        return out;
    }

    /** Very light highlight for the whole row, or '' for a normal one. */
    function rowColor(states) { return ROW_COLORS[states[0]] || ''; }

    function stateText(states) {
        return states.map(s => (T.state && T.state[s]) || s).join(' / ');
    }

    async function getJson(url) {
        const res = await fetch(url, { credentials: 'same-origin', headers: { 'Accept': 'application/json' } });
        let body = null;
        try { body = await res.json(); } catch (e) { /* non-JSON (e.g. login page) */ }
        if (!res.ok || !body || body.success === false) {
            const msg = (body && body.message) || ('HTTP ' + res.status);
            throw new Error(msg);
        }
        return body.data;
    }

    const scriptPromises = {};
    function loadScript(url, globalCheck) {
        if (globalCheck()) return Promise.resolve();
        if (scriptPromises[url]) return scriptPromises[url];
        scriptPromises[url] = new Promise((resolve, reject) => {
            const s = document.createElement('script');
            s.src = url;
            s.async = true;
            s.onload = () => globalCheck() ? resolve() : reject(new Error('Library not available'));
            s.onerror = () => reject(new Error('Failed to load ' + url));
            document.head.appendChild(s);
        }).catch(err => { delete scriptPromises[url]; s_remove(url); throw err; });
        return scriptPromises[url];
    }
    function s_remove(url) {
        document.querySelectorAll('script[src="' + url + '"]').forEach(n => n.remove());
    }

    function sanitizeFile(s) {
        return String(s || '').replace(/[^A-Za-z0-9_-]+/g, '_').replace(/^_+|_+$/g, '') || 'x';
    }

    function fileBase(model) {
        return 'report-' + sanitizeFile(model.groupKey) + '-' + sanitizeFile(model.statusKey) + '-' + sanitizeFile(model.date)
            + (model.dateTo ? '_' + sanitizeFile(model.dateTo) : '');
    }

    // ------------------------------------------------------------------ report CSS (shared)

    const FONT_FACE_CSS =
        "@font-face{font-family:'UniQAIDAR_Hemin';src:url('/fonts/UniQAIDAR_Hemin.ttf') format('truetype');font-weight:400;font-style:normal;}" +
        "@font-face{font-family:'UniQAIDAR_Hemin';src:url('/fonts/UniQAIDAR_Hemin.ttf') format('truetype');font-weight:700;font-style:normal;}";

    /** Horizontal padding of a table cell, in mm (also used when fitting the columns). */
    const CELL_PAD = 1.1;

    // Never set letter-spacing on report text: html2canvas breaks Arabic-script shaping when it does.
    const REPORT_CSS = `
.rpt-doc{font-family:${FONT_STACK};font-size:10.5pt;line-height:1.35;color:#1f2937;background:#fff;box-sizing:border-box;}
.rpt-doc *{box-sizing:border-box;font-family:${FONT_STACK};letter-spacing:normal;}
.rpt-doc .rpt-head{display:flex;align-items:center;gap:4mm;padding-bottom:3mm;border-bottom-width:3px;border-bottom-style:solid;}
.rpt-doc .rpt-logo{height:19mm;width:auto;display:block;flex:0 0 auto;}
.rpt-doc .rpt-org{flex:1 1 auto;min-width:0;}
.rpt-doc .rpt-org-name{font-size:16pt;font-weight:700;color:${BRAND};margin:0;line-height:1.2;}
.rpt-doc .rpt-sys{font-size:11pt;color:#475569;margin:1mm 0 0;}
.rpt-doc .rpt-rule2{height:1px;margin-top:0.8mm;}
.rpt-doc .rpt-title{font-size:16pt;font-weight:700;text-align:center;margin:3mm 0 0;line-height:1.25;}
.rpt-doc .rpt-date{font-size:11.5pt;font-weight:700;text-align:center;color:#475569;margin:0.5mm 0 2.5mm;}
.rpt-doc .rpt-date span{display:inline-block;direction:ltr;}
.rpt-doc .rpt-sum{width:100%;table-layout:fixed;border-collapse:collapse;margin:0 0 3mm;}
.rpt-doc .rpt-sum td{background:${SUMMARY_BG};color:#334155;text-align:center;padding:0.6mm 1mm;border:1px solid #dbe2ea;vertical-align:middle;line-height:1.3;}
.rpt-doc .rpt-sum .rpt-sum-l td{font-size:9pt;border-bottom:0;}
.rpt-doc .rpt-sum .rpt-sum-n td{font-size:12pt;font-weight:700;border-top:0;}
.rpt-doc .rpt-sum .rpt-sum-l td.rpt-sel{font-weight:700;color:#111827;}
.rpt-doc .rpt-sum .rpt-sum-n td.rpt-sel{color:#111827;border-bottom:2px solid #475569;}
.rpt-doc .rpt-table{width:100%;table-layout:fixed;border-collapse:collapse;}
.rpt-doc .rpt-table thead{display:table-header-group;}
.rpt-doc .rpt-table tr{break-inside:avoid;page-break-inside:avoid;}
.rpt-doc .rpt-table th{color:#fff;font-weight:700;padding:1.2mm ${CELL_PAD}mm;text-align:start;vertical-align:middle;border-width:1px;border-style:solid;line-height:1.25;}
.rpt-doc .rpt-table td{border:1px solid #d5dbe3;padding:0.8mm ${CELL_PAD}mm;vertical-align:middle;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;}
.rpt-doc .rpt-table .rpt-c{text-align:center;}
.rpt-doc .rpt-table .rpt-b{font-weight:700;}
.rpt-doc .rpt-table tr.rpt-section{break-after:avoid;page-break-after:avoid;}
.rpt-doc .rpt-table tr.rpt-section td{font-weight:700;font-size:10.5pt;padding:1.2mm 2mm;background:${SECTION_BG};}
.rpt-doc .rpt-table tr.rpt-section .rpt-sec-n{font-weight:400;font-size:9pt;color:#475569;}
.rpt-doc .rpt-table tr.rpt-empty td{text-align:center;padding:6mm;color:#64748b;}
.rpt-doc .rpt-foot{padding:6mm 1.5mm 0;font-size:11pt;color:#1f2937;break-inside:avoid;page-break-inside:avoid;}
`;

    function injectScreenStyles() {
        if (document.getElementById('rpt-doc-style')) return;
        const st = document.createElement('style');
        st.id = 'rpt-doc-style';
        st.textContent = REPORT_CSS;
        document.head.appendChild(st);
    }

    // ------------------------------------------------------------------ report model + HTML

    function buildModel(groupKey, statusKey, date, dateTo, statusData, groupsData) {
        // Use the groups fetched for this report: state.groups may already hold another day's counts.
        const groups = (groupsData && Array.isArray(groupsData.groups)) ? groupsData.groups : [];
        const group = groupKey === 'all' ? null : findGroup(groups, groupKey);
        const pal = paletteFor(group);
        // A period report brings its own counts; for a single day they come from the group rows.
        const kpis = (statusData && statusData.kpis) || (group ? group.kpis : (groupKey === 'all' && groupsData && groupsData.totals)) || {};
        const employees = (statusData && Array.isArray(statusData.employees)) ? statusData.employees : [];
        const gName = groupKey === 'all' ? (T.allGroups || 'All groups')
            : (group ? groupLabel(group) : (groupKey === 'none' ? (T.noGroup || 'No group')
                : ((employees[0] && employees[0].groupName) || ((T.group || 'Group') + ' ' + groupKey))));

        // Sections (only when group = all): groups order, "No group" last, unknown keys after.
        let sections;
        if (groupKey === 'all') {
            const byKey = new Map();
            employees.forEach(e => {
                const k = keyOfEmployeeGroup(e);
                if (!byKey.has(k)) byKey.set(k, []);
                byKey.get(k).push(e);
            });
            const ordered = groups.filter(g => String(g.key) !== 'none').map(g => String(g.key));
            const extra = [...byKey.keys()].filter(k => k !== 'none' && !ordered.includes(k));
            const keys = ordered.concat(extra).concat(['none']);
            sections = keys.filter(k => byKey.has(k)).map(k => {
                const g = findGroup(groups, k);
                const rows = byKey.get(k);
                const name = g ? groupLabel(g) : (k === 'none' ? (T.noGroup || 'No group') : (rows[0].groupName || k));
                return { key: k, name, palette: g ? paletteFor(g) : (k === 'none' ? GROUP_PALETTE[6] : paletteFor(null)), rows };
            });
        } else {
            sections = [{ key: groupKey, name: gName, palette: pal, rows: employees, plain: true }];
        }

        const model = {
            groupKey, statusKey, date, dateTo: dateTo || '',
            accent: groupKey === 'all' ? BRAND : pal.accent,
            kpis,
            title: (T.docTitle || 'Attendance report') + ' - ' + gName,
            count: employees.length,
            sections,
            preparedBy: T.preparedByName || ''
        };
        model.cols = columns(model);
        model.fit = fitColumns(model);
        return model;
    }

    function columns(model) {
        const c = T.col || {};
        const cols = [
            { key: 'no', label: c.no || '#', center: true },
            { key: 'employeeId', label: c.employeeId || 'Employee No.', center: true }
        ];
        if (model.dateTo) cols.push({ key: 'date', label: T.date || 'Date', center: true });
        // No group column: the title or the section row above the employees already names the group.
        cols.push(
            { key: 'name', label: c.name || 'Name', bold: true, flex: true },
            { key: 'department', label: c.department || 'Department', flex: true, outliers: true },
            { key: 'position', label: c.position || 'Position', flex: true, outliers: true },
            { key: 'checkIn', label: c.checkIn || 'Check-in', center: true },
            { key: 'checkOut', label: c.checkOut || 'Check-out', center: true },
            { key: 'workHours', label: c.workHours || 'Work hours', center: true },
            { key: 'status', label: c.status || 'Status', center: true, bold: true }
        );
        return cols;
    }

    /** Text of one cell, shared by the document, the column fitting and Excel. */
    function cellText(key, e, n, model) {
        switch (key) {
            case 'no': return String(n);
            case 'employeeId': return String(e.employeeId ?? '');
            case 'date': return e.date || '';
            case 'name': return displayName(e);
            case 'department': return String(e.department || '').trim();
            case 'position': return String(e.position || '').trim();
            case 'checkIn': return hhmm(e.checkIn);
            case 'checkOut': return hhmm(e.checkOut);
            case 'workHours': return fmtHours(e.workHours);
            case 'status': return stateText(rowStates(e, model.statusKey));
            default: return '';
        }
    }

    let measureCtx = null;
    const measureCache = new Map();
    /** Width of a text in the report font, as a multiple of the font size. */
    function textEm(text, bold) {
        const id = (bold ? 'b' : 'n') + text;
        let w = measureCache.get(id);
        if (w === undefined) {
            if (!measureCtx) measureCtx = document.createElement('canvas').getContext('2d');
            measureCtx.font = (bold ? '700' : '400') + ' 100px ' + FONT_STACK;
            measureCtx.direction = DIR;
            w = measureCtx.measureText(text).width / 100;
            measureCache.set(id, w);
        }
        return w;
    }

    const MM_PER_PT = 25.4 / 72;
    const FONT_MAX = 10, FONT_MIN = 8, FONT_FLOOR = 5;
    /** Cell space besides the text: padding, border and a little slack for rounding. */
    const CELL_EXTRA = 2 * CELL_PAD + 0.7;

    /**
     * Column widths and font size that keep every employee on one line of an A4 page. The table font is
     * chosen so that names and nearly all department / position texts fit; a rare, much longer text
     * does not shrink the whole report but gets a smaller font in its own cell (see cellFontSize).
     */
    function fitColumns(model) {
        // Headers may wrap, so only their longest word has to fit.
        const seen = model.cols.map(c => [Math.max(...c.label.split(/\s+/).map(w => textEm(w, true)))]);
        let n = 0;
        model.sections.forEach(sec => sec.rows.forEach(e => {
            n++;
            model.cols.forEach((c, i) => seen[i].push(textEm(cellText(c.key, e, n, model), c.bold)));
        }));
        seen.forEach(list => list.sort((a, b) => a - b));
        const longest = seen.map(list => list[list.length - 1]);
        const typical = seen.map((list, i) => model.cols[i].outliers ? list[Math.floor((list.length - 1) * 0.95)] : longest[i]);

        const widthsAt = (ems, size) => ems.map(w => w * size * MM_PER_PT + CELL_EXTRA);
        const sum = (list) => list.reduce((a, b) => a + b, 0);
        let size = FONT_MAX;
        while (size > FONT_MIN && sum(widthsAt(typical, size)) > PAGE.contentWidth) size -= 0.25;

        const widths = widthsAt(typical, size);
        const wanted = widthsAt(longest, size);
        const flex = model.cols.map((c, i) => i).filter(i => model.cols[i].flex);
        let spare = PAGE.contentWidth - sum(widths);
        if (spare < 0) {
            // Still too wide at the smallest font: the text columns give way in proportion.
            const have = sum(flex.map(i => widths[i]));
            flex.forEach(i => { widths[i] *= (have + spare) / have; });
        } else {
            // Spare room goes to the columns with longer texts first, then to all text columns.
            const missing = sum(flex.map(i => wanted[i] - widths[i]));
            const give = Math.min(spare, missing);
            if (missing > 0) flex.forEach(i => { widths[i] += give * (wanted[i] - widths[i]) / missing; });
            spare -= give;
            const have = sum(flex.map(i => widths[i]));
            flex.forEach(i => { widths[i] *= (have + spare) / have; });
        }
        return { size, widths };
    }

    /** Font size (pt) for one cell: the table size, or smaller when its text is wider than the column. */
    function cellFontSize(model, colIndex, text) {
        const { size, widths } = model.fit;
        const c = model.cols[colIndex];
        const em = textEm(text, c.bold);
        const room = (widths[colIndex] - CELL_EXTRA) / MM_PER_PT;
        return em * size <= room + 0.01 ? size : Math.max(FONT_FLOOR, Math.floor(room / em * 20) / 20);
    }

    /**
     * The document in pieces, so the PDF can be cut into pages between rows. Preview and print just
     * join them (see buildReportHtml).
     */
    function buildReportParts(model) {
        const accent = model.accent;
        const side = IS_RTL ? 'right' : 'left';
        const cols = model.cols;
        const logoSrc = location.origin + LOGO_PATH;
        const open = `<div class="rpt-doc" dir="${DIR}" lang="${esc(LANG)}">`;

        // Header: system name, report title, attendance date(s)
        let head = `<div class="rpt-head" style="border-bottom-color:${accent};">`
            + `<img class="rpt-logo" src="${esc(logoSrc)}" alt="">`
            + `<div class="rpt-org"><p class="rpt-org-name">${esc(T.appName || '')}</p>`
            + `<p class="rpt-sys">${esc(T.systemName || '')}</p></div>`
            + '</div>';
        head += `<div class="rpt-rule2" style="background:${accent};opacity:.35;"></div>`;
        head += `<div class="rpt-title" style="color:${accent};">${esc(model.title)}</div>`;
        head += `<div class="rpt-date">${esc(T.date || 'Date')}: <span>${esc(model.date)}</span>`
            + (model.dateTo ? ` ${esc(T.until || 'to')} <span>${esc(model.dateTo)}</span>` : '') + '</div>';

        // Summary: one row of labels, one row of numbers
        const sumRow = (cls, text) => `<tr class="${cls}">` + STATUS_KEYS.map(k =>
            `<td class="${k === model.statusKey ? 'rpt-sel' : ''}">${esc(text(k))}</td>`).join('') + '</tr>';
        head += '<table class="rpt-sum"><tbody>' + sumRow('rpt-sum-l', k => summaryLabel(model, k))
            + sumRow('rpt-sum-n', k => model.kpis[k] ?? 0) + '</tbody></table>';

        // Table
        let tableOpen = `<table class="rpt-table" style="font-size:${model.fit.size}pt;"><colgroup>`
            + model.fit.widths.map(w => `<col style="width:${(w / PAGE.contentWidth * 100).toFixed(3)}%;">`).join('')
            + '</colgroup><thead><tr>';
        cols.forEach(c => {
            tableOpen += `<th class="${c.center ? 'rpt-c' : ''}" style="background:${accent};border-color:${accent};">${esc(c.label)}</th>`;
        });
        tableOpen += '</tr></thead><tbody>';

        const rows = []; // { html, section }
        let n = 0;
        if (model.count === 0) {
            rows.push({ html: `<tr class="rpt-empty"><td colspan="${cols.length}">${esc(T.noData || 'No data')}</td></tr>` });
        } else {
            model.sections.forEach(sec => {
                if (!sec.plain) {
                    rows.push({
                        section: true,
                        html: `<tr class="rpt-section"><td colspan="${cols.length}" style="color:${sec.palette.accent};border-${side}:4px solid ${sec.palette.accent};">`
                            + `${esc(sec.name)} <span class="rpt-sec-n">(${esc(sec.rows.length)})</span></td></tr>`
                    });
                }
                sec.rows.forEach(e => {
                    n++;
                    const color = rowColor(rowStates(e, model.statusKey));
                    let h = color ? `<tr style="background:${color};">` : '<tr>';
                    cols.forEach((c, i) => {
                        const text = cellText(c.key, e, n, model);
                        const size = cellFontSize(model, i, text);
                        const cls = (c.center ? 'rpt-c ' : '') + (c.bold ? 'rpt-b' : '');
                        h += `<td class="${cls}"${size !== model.fit.size ? ` style="font-size:${size}pt;"` : ''}>${esc(text)}</td>`;
                    });
                    rows.push({ html: h + '</tr>' });
                });
            });
        }

        const foot = `<div class="rpt-foot">${esc(T.preparedBy || 'Prepared by')}: <b>${esc(model.preparedBy || '-')}</b></div>`;
        return { open, head, tableOpen, rows, tableClose: '</tbody></table>', foot, close: '</div>' };
    }

    /** The whole document as one element (preview and print). */
    function buildReportHtml(model) {
        const p = buildReportParts(model);
        return p.open + p.head + p.tableOpen + p.rows.map(r => r.html).join('') + p.tableClose + p.foot + p.close;
    }

    function cssString(s) {
        return '"' + String(s).replace(/\\/g, '\\\\').replace(/"/g, '\\"').replace(/[\r\n]/g, ' ') + '"';
    }

    function buildPrintDocument(model) {
        const pageLabel = cssString((T.page || 'Page') + ' ');
        return '<!DOCTYPE html>'
            + `<html dir="${DIR}" lang="${esc(LANG)}"><head><meta charset="utf-8">`
            + `<base href="${esc(location.origin)}/">`
            + `<title>${esc(model.title)}</title>`
            + '<style>' + FONT_FACE_CSS
            + `@page{size:A4 portrait;margin:10mm 10mm 12mm;`
            + `@bottom-center{content:${pageLabel} counter(page) " / " counter(pages);font-family:${FONT_STACK};font-size:8pt;color:#64748b;}}`
            + '*{-webkit-print-color-adjust:exact !important;print-color-adjust:exact !important;}'
            + 'html,body{margin:0;padding:0;background:#fff;}'
            + REPORT_CSS
            + '</style></head><body>'
            + buildReportHtml(model)
            + '</body></html>';
    }

    // ------------------------------------------------------------------ UI state

    function setButtons(enabled) {
        ['rpt-print', 'rpt-pdf', 'rpt-excel'].forEach(id => { const b = $(id); if (b) b.disabled = !enabled; });
    }

    function showMessage(text, kind) {
        const msg = $('rpt-message');
        const paper = $('rpt-paper');
        if (paper) paper.hidden = true;
        if (!msg) return;
        msg.hidden = false;
        msg.className = 'rpt-message' + (kind ? ' rpt-message--' + kind : '');
        const icon = kind === 'loading' ? 'fa-spinner' : (kind === 'error' ? 'fa-triangle-exclamation' : 'fa-file-lines');
        msg.innerHTML = `<i class="fas ${icon}"></i><span>${esc(text)}</span>`;
    }

    function showPaper(html) {
        const msg = $('rpt-message');
        const paper = $('rpt-paper');
        if (msg) msg.hidden = true;
        paper.setAttribute('dir', DIR);
        paper.innerHTML = html;
        paper.hidden = false;
    }

    function fillGroupSelect(selectedKey) {
        const sel = $('rpt-group');
        if (!sel) return;
        const want = selectedKey != null ? String(selectedKey) : sel.value;
        let html = `<option value="all">${esc(T.allGroups || 'All groups')}${state.totals ? ' (' + esc(state.totals.total ?? 0) + ')' : ''}</option>`;
        state.groups.forEach(g => {
            html += `<option value="${esc(g.key)}">${esc(groupLabel(g))} (${esc((g.kpis && g.kpis.total) ?? 0)})</option>`;
        });
        sel.innerHTML = html;
        if (want && ![...sel.options].some(o => o.value === want)) {
            // Keep a deep-linked group selectable even if it has no visible employees today.
            const o = document.createElement('option');
            o.value = want;
            o.textContent = want === 'none' ? (T.noGroup || 'No group') : (T.group || 'Group') + ' ' + want;
            sel.appendChild(o);
        }
        sel.value = want || 'all';
    }

    async function loadGroups(date, selectedKey) {
        const seq = ++state.groupsSeq;
        const data = await getJson('/api/dashboard/groups?date=' + encodeURIComponent(date));
        if (seq !== state.groupsSeq) return data; // a newer request fills the group list
        state.groups = Array.isArray(data && data.groups) ? data.groups : [];
        state.totals = (data && data.totals) || null;
        state.groupsDate = date;
        fillGroupSelect(selectedKey);
        return data;
    }

    /** The columns are fitted by measuring text, so the Kurdish font has to be there first. */
    function fontsReady() {
        if (!document.fonts || !document.fonts.load) return Promise.resolve();
        const load = ['400', '700'].map(w => document.fonts.load(w + " 20px 'UniQAIDAR_Hemin'", 'ئامادە'));
        return Promise.race([Promise.all(load), new Promise(r => setTimeout(r, 3000))]).catch(() => { });
    }

    async function generate() {
        const groupKey = $('rpt-group').value || 'all';
        const statusKey = STATUS_KEYS.includes($('rpt-status').value) ? $('rpt-status').value : 'total';
        let date = $('rpt-date').value;
        if (!isValidDate(date)) { date = localDate(); $('rpt-date').value = date; }

        // Optional second date = report over a period
        let dateTo = $('rpt-date-to').value;
        if (!isValidDate(dateTo) || dateTo === date) dateTo = '';
        if (dateTo && dateTo < date) {
            [date, dateTo] = [dateTo, date];
            $('rpt-date').value = date;
            $('rpt-date-to').value = dateTo;
        }
        if (dateTo && daysBetween(date, dateTo) > MAX_DAYS) {
            toast(T.maxDays || ('A report can cover at most ' + MAX_DAYS + ' days.'), 'error');
            return;
        }

        if (dateTo && date > localDate()) {
            toast(T.futurePeriod || 'The selected period has not started yet.', 'error');
            return;
        }

        const seq = ++state.requestSeq;
        state.report = null;
        setButtons(false);
        showMessage('…', 'loading');

        // Bookmarkable URL
        try {
            const p = new URLSearchParams({ group: groupKey, status: statusKey, date: date });
            if (dateTo) p.set('to', dateTo);
            history.replaceState(null, '', location.pathname + '?' + p.toString());
        } catch (e) { /* ignore */ }

        try {
            const [groupsData, statusData] = await Promise.all([
                loadGroups(date, groupKey),
                getJson('/api/dashboard/status/' + encodeURIComponent(statusKey)
                    + '?groupId=' + encodeURIComponent(groupKey) + '&date=' + encodeURIComponent(date)
                    + (dateTo ? '&to=' + encodeURIComponent(dateTo) : '')),
                fontsReady()
            ]);
            if (seq !== state.requestSeq) return;
            const model = buildModel(groupKey, statusKey, date, dateTo, statusData, groupsData);
            state.report = model;
            showPaper(buildReportHtml(model));
            setButtons(true);
        } catch (err) {
            if (seq !== state.requestSeq) return;
            state.report = null;
            setButtons(false);
            showMessage(err && err.message ? err.message : 'Error', 'error');
            toast(err && err.message ? err.message : 'Error', 'error');
        }
    }

    // ------------------------------------------------------------------ Print

    function waitForImages(doc, timeoutMs) {
        const imgs = Array.from(doc.images || []);
        const waits = imgs.map(img => img.complete ? Promise.resolve()
            : new Promise(res => { img.addEventListener('load', res, { once: true }); img.addEventListener('error', res, { once: true }); }));
        return Promise.race([Promise.all(waits), new Promise(res => setTimeout(res, timeoutMs || 5000))]);
    }

    function printReport() {
        const model = state.report;
        if (!model) return;
        const old = document.getElementById('rpt-print-frame');
        if (old) old.remove();

        const iframe = document.createElement('iframe');
        iframe.id = 'rpt-print-frame';
        iframe.setAttribute('aria-hidden', 'true');
        iframe.style.cssText = 'position:fixed;right:0;bottom:0;width:0;height:0;border:0;opacity:0;pointer-events:none;';
        document.body.appendChild(iframe);

        const doc = iframe.contentDocument || iframe.contentWindow.document;
        doc.open();
        doc.write(buildPrintDocument(model));
        doc.close();

        let removed = false;
        const cleanup = () => {
            if (removed) return;
            removed = true;
            setTimeout(() => iframe.remove(), 500);
        };

        const ready = async () => {
            await waitForImages(doc, 6000);
            try { if (doc.fonts && doc.fonts.ready) await Promise.race([doc.fonts.ready, new Promise(r => setTimeout(r, 3000))]); } catch (e) { /* ignore */ }
            const win = iframe.contentWindow;
            try { win.addEventListener('afterprint', cleanup); } catch (e) { /* ignore */ }
            win.focus();
            win.print();
            // Fallback if afterprint never fires.
            setTimeout(cleanup, 60000);
        };
        ready().catch(err => { toast(err.message || 'Print failed', 'error'); cleanup(); });
    }

    // ------------------------------------------------------------------ PDF

    /**
     * Cuts the document into A4 pages between rows. The real heights are measured in `holder`; every
     * page repeats the table header, and the "prepared by" line closes the last page.
     */
    async function buildPdfPages(model, holder) {
        const p = buildReportParts(model);
        holder.innerHTML = p.open + p.head + p.tableOpen + p.rows.map(r => r.html).join('') + p.tableClose + p.foot + p.close;
        await waitForImages(holder, 6000);
        await fontsReady();

        const height = (el) => el.getBoundingClientRect().height;
        const doc = holder.firstElementChild;
        const table = doc.querySelector('.rpt-table');
        // 1.5mm of slack so rounding never pushes a sliver onto an extra page.
        const full = height(doc) && doc.getBoundingClientRect().width / PAGE.contentWidth * (PAGE.contentHeight - 1.5);
        const theadH = height(table.tHead);
        const footH = height(doc.querySelector('.rpt-foot'));
        const rowH = Array.from(table.tBodies[0].rows, height);

        const pages = [];
        let current = [];
        let left = full - (table.getBoundingClientRect().top - doc.getBoundingClientRect().top) - theadH;
        const flush = () => { pages.push(current); current = []; left = full - theadH; };
        p.rows.forEach((row, i) => {
            const last = i === p.rows.length - 1;
            // A group heading stays with its first employee, the last row with the "prepared by" line.
            const nextIsLast = i + 1 === p.rows.length - 1;
            const needed = rowH[i] + (row.section && !last ? rowH[i + 1] + (nextIsLast ? footH : 0) : 0) + (last ? footH : 0);
            if (current.length && needed > left) flush();
            current.push(row.html);
            left -= rowH[i];
        });
        pages.push(current);

        holder.innerHTML = pages.map((rows, i) => p.open + (i === 0 ? p.head : '') + p.tableOpen + rows.join('')
            + p.tableClose + (i === pages.length - 1 ? p.foot : '') + p.close).join('');
        await waitForImages(holder, 6000);
        return Array.from(holder.children);
    }

    /**
     * html2canvas draws text word by word on a left-to-right canvas, which swallows the spaces between
     * Kurdish words and moves ":" and "/" to the wrong side. Give it a canvas with the report's direction.
     */
    function canvasOptions(page) {
        const scale = 2;
        const box = page.getBoundingClientRect();
        const canvas = document.createElement('canvas');
        canvas.width = Math.ceil(box.width) * scale;
        canvas.height = Math.ceil(box.height) * scale;
        const ctx = canvas.getContext('2d');
        ctx.direction = DIR;
        ctx.textAlign = 'left'; // x is always the left edge of the word
        return {
            canvas, scale, useCORS: true, letterRendering: false, backgroundColor: '#ffffff', scrollX: 0, scrollY: 0,
            // html2canvas copies the whole document for every PDF page; skip the (long) preview and page holder.
            ignoreElements: el => el.id === 'rpt-paper' || el.id === 'rpt-pdf-pages'
        };
    }

    async function exportPdf() {
        const model = state.report;
        if (!model) return;
        const btn = $('rpt-pdf');
        btn.disabled = true;
        try {
            await loadScript(HTML2PDF_URL, () => typeof window.html2pdf === 'function');
        } catch (e) {
            toast(T.libraryFailed || 'Could not load the export library.', 'error');
            btn.disabled = false;
            printReport();
            return;
        }

        // Offscreen container at A4 content width.
        const holder = document.createElement('div');
        holder.id = 'rpt-pdf-pages';
        holder.style.cssText = `position:fixed;top:0;left:-10000px;width:${PAGE.contentWidth}mm;background:#fff;z-index:-1;`;
        holder.setAttribute('dir', DIR);
        document.body.appendChild(holder);

        try {
            const pages = await buildPdfPages(model, holder);
            const opt = {
                margin: PAGE.margin,
                filename: fileBase(model) + '.pdf',
                image: { type: 'jpeg', quality: 0.95 },
                html2canvas: canvasOptions(pages[0]),
                jsPDF: { unit: 'mm', format: 'a4', orientation: 'portrait' },
                pagebreak: { mode: [] }
            };
            // One canvas per page: a single canvas for a long report exceeds the browser's size limit.
            let worker = window.html2pdf().set(opt).from(pages[0]).toPdf();
            pages.slice(1).forEach(page => {
                worker = worker.get('pdf').then(pdf => { pdf.addPage(); }).set({ html2canvas: canvasOptions(page) }).from(page).toContainer().toCanvas().toPdf();
            });
            await worker.get('pdf').then(pdf => {
                // Page numbers (digits only: the built-in PDF font has no Arabic-script glyphs).
                const total = pdf.internal.getNumberOfPages();
                const w = pdf.internal.pageSize.getWidth();
                const hgt = pdf.internal.pageSize.getHeight();
                for (let i = 1; i <= total; i++) {
                    pdf.setPage(i);
                    pdf.setFontSize(8);
                    pdf.setTextColor(100, 116, 139);
                    pdf.text(i + ' / ' + total, w / 2, hgt - 5, { align: 'center' });
                }
            }).save();
        } catch (err) {
            toast((err && err.message) || 'PDF export failed', 'error');
        } finally {
            holder.remove();
            btn.disabled = !state.report;
        }
    }

    // ------------------------------------------------------------------ Excel

    function argb(hex) { return 'FF' + String(hex).replace('#', '').toUpperCase(); }

    function arrayBufferToBase64(buf) {
        const bytes = new Uint8Array(buf);
        let bin = '';
        const chunk = 0x8000;
        for (let i = 0; i < bytes.length; i += chunk) {
            bin += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
        }
        return btoa(bin);
    }

    async function loadLogo() {
        try {
            const res = await fetch(LOGO_PATH, { credentials: 'same-origin' });
            if (!res.ok) return null;
            const buf = await res.arrayBuffer();
            const base64 = arrayBufferToBase64(buf);
            const dims = await new Promise(resolve => {
                const img = new Image();
                img.onload = () => resolve({ w: img.naturalWidth || 1, h: img.naturalHeight || 1 });
                img.onerror = () => resolve({ w: 1, h: 1 });
                img.src = 'data:image/png;base64,' + base64;
            });
            return { base64, w: dims.w, h: dims.h };
        } catch (e) {
            return null;
        }
    }

    /** Split n columns (1-based) into k contiguous ranges. */
    function segments(n, k) {
        const out = [];
        const base = Math.floor(n / k);
        let extra = n % k;
        let c = 1;
        for (let i = 0; i < k; i++) {
            const size = base + (extra > 0 ? 1 : 0);
            if (extra > 0) extra--;
            out.push([c, c + size - 1]);
            c += size;
        }
        return out;
    }

    async function exportExcel() {
        const model = state.report;
        if (!model) return;
        const btn = $('rpt-excel');
        btn.disabled = true;
        try {
            await loadScript(EXCELJS_URL, () => !!(window.ExcelJS && window.ExcelJS.Workbook));
        } catch (e) {
            toast(T.libraryFailed || 'Could not load the export library.', 'error');
            btn.disabled = !state.report;
            return;
        }

        try {
            const cols = model.cols;
            const N = cols.length;
            const accent = model.accent;
            const FONT = 'Calibri';
            const thin = { style: 'thin', color: { argb: 'FFD5DBE3' } };
            const border = { top: thin, left: thin, bottom: thin, right: thin };
            const font = (extra) => Object.assign({ name: FONT, size: 11 }, extra || {});
            const fill = (hex) => ({ type: 'pattern', pattern: 'solid', fgColor: { argb: argb(hex) } });

            const wb = new window.ExcelJS.Workbook();
            wb.creator = T.appName || '';
            wb.created = new Date();
            const ws = wb.addWorksheet(sanitizeFile(model.statusKey).slice(0, 28) || 'Report');

            // Columns as wide as their longest text (in Excel units), so no row needs a second line.
            const units = cols.map(c => c.label.split(/\s+/).reduce((m, w) => Math.max(m, textEm(w, true)), 0));
            let rowNo = 0;
            model.sections.forEach(sec => sec.rows.forEach(e => {
                rowNo++;
                cols.forEach((c, i) => { units[i] = Math.max(units[i], textEm(cellText(c.key, e, rowNo, model), c.bold)); });
            }));
            // 11pt = 14.67px, one unit = 7px
            ws.columns = cols.map((c, i) => ({ key: c.key, width: Math.min(70, Math.max(6, Math.ceil(units[i] * 14.67 / 7 * 1.08) + 2)) }));

            const mergeRow = (r, c1, c2) => { if (c2 > c1) ws.mergeCells(r, c1, r, c2); };

            // Title rows 1..4 (logo sits on the start side, titles merged across the rest).
            const logo = await loadLogo();
            const titleStart = logo ? 3 : 1;
            const titles = [
                { text: T.appName || '', f: font({ size: 16, bold: true, color: { argb: argb(BRAND) } }), h: 26 },
                { text: T.systemName || '', f: font({ size: 12, color: { argb: 'FF475569' } }), h: 20 },
                { text: model.title, f: font({ size: 15, bold: true, color: { argb: argb(accent) } }), h: 26 },
                // The marks keep the digits in order next to right-to-left text.
                {
                    text: (T.date || 'Date') + ': \u200E' + model.date + '\u200E'
                        + (model.dateTo ? ' ' + (T.until || 'to') + ' \u200E' + model.dateTo + '\u200E' : ''),
                    f: font({ size: 12, bold: true, color: { argb: 'FF475569' } }), h: 20
                }
            ];
            titles.forEach((t, i) => {
                const r = i + 1;
                const row = ws.getRow(r);
                row.height = t.h;
                for (let c = 1; c <= N; c++) row.getCell(c).font = font();
                mergeRow(r, titleStart, N);
                const cell = row.getCell(titleStart);
                cell.value = t.text;
                cell.font = t.f;
                cell.alignment = { horizontal: 'center', vertical: 'middle', readingOrder: IS_RTL ? 'rtl' : 'ltr' };
            });
            if (logo) {
                const imgId = wb.addImage({ base64: logo.base64, extension: 'png' });
                // Keep aspect ratio but stay inside columns A-B (titles start at column C).
                const maxW = 120;
                let hPx = 64;
                let wPx = Math.round(hPx * (logo.w / logo.h));
                if (wPx > maxW) { hPx = Math.max(1, Math.round(hPx * maxW / wPx)); wPx = maxW; }
                ws.addImage(imgId, { tl: { col: 0.15, row: 0.15 }, ext: { width: wPx, height: hPx }, editAs: 'oneCell' });
            }

            // Colored rule
            let r = titles.length + 1;
            ws.getRow(r).height = 5;
            mergeRow(r, 1, N);
            ws.getCell(r, 1).fill = fill(accent);
            ws.getCell(r, 1).font = font();
            r += 2;

            // Summary: label row + count row, one light color.
            const sumSegs = segments(N, STATUS_KEYS.length);
            ws.getRow(r).height = 18;
            ws.getRow(r + 1).height = 20;
            STATUS_KEYS.forEach((k, i) => {
                const s = sumSegs[i];
                const sel = k === model.statusKey;
                [[r, summaryLabel(model, k), font({ size: 10, bold: sel, color: { argb: 'FF334155' } })],
                 [r + 1, model.kpis[k] ?? 0, font({ size: 12, bold: true, color: { argb: 'FF334155' } })]].forEach(([rr, val, f], idx) => {
                    mergeRow(rr, s[0], s[1]);
                    const cell = ws.getCell(rr, s[0]);
                    cell.value = val;
                    cell.font = f;
                    cell.alignment = { horizontal: 'center', vertical: 'middle', shrinkToFit: true, readingOrder: IS_RTL ? 'rtl' : 'ltr' };
                    for (let c = s[0]; c <= s[1]; c++) {
                        const cc = ws.getCell(rr, c);
                        cc.fill = fill(SUMMARY_BG);
                        const b = idx === 0 ? { top: thin } : { bottom: sel ? { style: 'medium', color: { argb: 'FF475569' } } : thin };
                        if (c === s[0]) b.left = thin;
                        if (c === s[1]) b.right = thin;
                        cc.border = b;
                    }
                });
            });
            r += 3;

            // Table header
            const headerRowNo = r;
            const hdr = ws.getRow(r);
            hdr.height = 32;
            cols.forEach((c, i) => {
                const cell = hdr.getCell(i + 1);
                cell.value = c.label;
                cell.font = font({ bold: true, color: { argb: 'FFFFFFFF' } });
                cell.fill = fill(accent);
                cell.alignment = { horizontal: 'center', vertical: 'middle', wrapText: true, readingOrder: IS_RTL ? 'rtl' : 'ltr' };
                cell.border = { top: { style: 'thin', color: { argb: argb(accent) } }, left: thin, bottom: { style: 'thin', color: { argb: argb(accent) } }, right: thin };
            });
            r++;

            // Rows
            let n = 0;
            if (model.count === 0) {
                mergeRow(r, 1, N);
                const cell = ws.getCell(r, 1);
                cell.value = T.noData || 'No data';
                cell.font = font({ italic: true, color: { argb: 'FF64748B' } });
                cell.alignment = { horizontal: 'center', vertical: 'middle' };
                ws.getRow(r).height = 26;
                r++;
            }
            model.sections.forEach(sec => {
                if (model.count === 0) return;
                if (!sec.plain) {
                    mergeRow(r, 1, N);
                    const cell = ws.getCell(r, 1);
                    cell.value = sec.name + '  (' + sec.rows.length + ')';
                    cell.font = font({ bold: true, size: 12, color: { argb: argb(sec.palette.accent) } });
                    cell.alignment = { vertical: 'middle', readingOrder: IS_RTL ? 'rtl' : 'ltr' };
                    for (let c = 1; c <= N; c++) {
                        const cc = ws.getCell(r, c);
                        cc.fill = fill(SECTION_BG);
                        cc.border = { top: thin, bottom: { style: 'medium', color: { argb: argb(sec.palette.accent) } } };
                    }
                    ws.getRow(r).height = 22;
                    r++;
                }
                sec.rows.forEach(e => {
                    n++;
                    const row = ws.getRow(r);
                    const color = rowColor(rowStates(e, model.statusKey));
                    cols.forEach((c, ci) => {
                        const cell = row.getCell(ci + 1);
                        let v = cellText(c.key, e, n, model);
                        if (c.key === 'no') v = n;
                        if (c.key === 'workHours' && v !== '') { v = Number(v); cell.numFmt = '0.0'; }
                        cell.value = v;
                        cell.border = border;
                        cell.alignment = {
                            vertical: 'middle', shrinkToFit: true,
                            ...(c.center ? { horizontal: 'center' } : {}),
                            readingOrder: IS_RTL ? 'rtl' : 'ltr'
                        };
                        cell.font = font({ size: 11, bold: !!c.bold });
                        if (color) cell.fill = fill(color);
                    });
                    r++;
                });
            });

            // "Prepared by" closes the report
            r++;
            mergeRow(r, 1, N);
            const foot = ws.getCell(r, 1);
            foot.value = (T.preparedBy || 'Prepared by') + ': ' + (model.preparedBy || '-');
            foot.font = font({ size: 12, bold: true, color: { argb: 'FF1F2937' } });
            foot.alignment = { readingOrder: IS_RTL ? 'rtl' : 'ltr' };

            // Make sure every touched cell uses Calibri (also blank cells inside merges).
            ws.eachRow({ includeEmpty: true }, row => {
                row.eachCell({ includeEmpty: true }, cell => {
                    const f = cell.font || {};
                    if (f.name !== FONT) cell.font = Object.assign({}, f, { name: FONT, size: f.size || 11 });
                });
            });

            ws.views = [{ rightToLeft: IS_RTL, state: 'frozen', ySplit: headerRowNo, xSplit: 0, showGridLines: false }];
            ws.pageSetup = {
                paperSize: 9, orientation: 'portrait',
                fitToPage: true, fitToWidth: 1, fitToHeight: 0,
                horizontalCentered: true,
                margins: { left: 0.4, right: 0.4, top: 0.45, bottom: 0.5, header: 0.2, footer: 0.25 },
                printTitlesRow: headerRowNo + ':' + headerRowNo
            };
            ws.headerFooter = { oddFooter: '&C&"Calibri,Regular"&8&P / &N' };

            const buffer = await wb.xlsx.writeBuffer();
            const blob = new Blob([buffer], { type: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet' });
            const url = URL.createObjectURL(blob);
            const a = document.createElement('a');
            a.href = url;
            a.download = fileBase(model) + '.xlsx';
            document.body.appendChild(a);
            a.click();
            setTimeout(() => { URL.revokeObjectURL(url); a.remove(); }, 1500);
        } catch (err) {
            toast((err && err.message) || 'Excel export failed', 'error');
        } finally {
            btn.disabled = !state.report;
        }
    }

    // ------------------------------------------------------------------ init

    async function init() {
        if (!$('rpt-filters')) return;
        injectScreenStyles();

        const params = new URLSearchParams(location.search);
        const pGroup = params.get('group');
        const pStatus = params.get('status');
        const pDate = params.get('date');
        const pTo = params.get('to');
        const auto = params.get('auto') === '1' || (!!pGroup && !!pStatus);

        const dateInput = $('rpt-date');
        dateInput.value = isValidDate(pDate) ? pDate : localDate();
        if (isValidDate(pTo)) $('rpt-date-to').value = pTo;
        if (pStatus && STATUS_KEYS.includes(pStatus)) $('rpt-status').value = pStatus;

        $('rpt-generate').addEventListener('click', generate);
        $('rpt-print').addEventListener('click', printReport);
        $('rpt-pdf').addEventListener('click', exportPdf);
        $('rpt-excel').addEventListener('click', exportExcel);
        dateInput.addEventListener('change', () => {
            if (!isValidDate(dateInput.value)) return;
            loadGroups(dateInput.value)
                .catch(err => toast(err.message || 'Error', 'error'));
        });

        if (auto) {
            // generate() loads the group list for the date itself.
            fillGroupSelect(pGroup || 'all');
            generate();
        } else {
            try {
                await loadGroups(dateInput.value, pGroup || 'all');
            } catch (err) {
                showMessage(err.message || 'Error', 'error');
                toast(err.message || 'Error', 'error');
            }
        }
    }

    if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', init);
    else init();
})();
