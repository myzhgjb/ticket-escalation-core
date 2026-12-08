/* 客服工单 SLA 工作台 · 纯原生 JS，无构建、无 CDN */

const COLUMNS = [
    ['NEW', '新工单'],
    ['TRIAGED', '已分诊'],
    ['IN_PROGRESS', '处理中'],
    ['WAITING_CUSTOMER', '等待客户'],
    ['ESCALATED', '已升级'],
    ['RESOLVED', '已解决'],
    ['CLOSED', '已关单']
];

const PRIORITY_COLOR = { P1: 'red', P2: 'amber', P3: 'blue', P4: 'gray' };
const EVENT_CLASS = {
    created: '', triaged: '', started: '', waiting: 'hi', customer_reply: 'ok',
    escalate: 'danger', notify: 'danger', resolved: 'ok', closed: 'ok', auto_close: 'danger',
    approval: 'hi'
};
const EVENT_LABEL = {
    created: '创建', triaged: '分诊', started: '开始处理', waiting: '转等待客户',
    customer_reply: '客户回复', escalate: '自动升级', notify: '升级通知',
    resolved: '解决', closed: '关单', auto_close: '自动关单', approval: '审批'
};

const state = { tickets: [], dashboard: null, detail: null, selectedId: null };

async function api(path, options = {}) {
    const opts = Object.assign({ headers: { 'Content-Type': 'application/json' } }, options);
    const res = await fetch(path, opts);
    const text = await res.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch (e) { data = { message: text }; }
    if (!res.ok) throw new Error((data && data.message) || ('请求失败 ' + res.status));
    return data;
}

function toast(msg, isErr = false) {
    const el = document.getElementById('toast');
    el.textContent = msg;
    el.className = 'toast show' + (isErr ? ' err' : '');
    clearTimeout(el._timer);
    el._timer = setTimeout(() => { el.className = 'toast'; }, 3600);
}

function esc(s) {
    if (s === null || s === undefined) return '';
    return String(s).replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}

function badge(text, color) { return `<span class="badge ${color}">${esc(text)}</span>`; }

function hhmm(iso) {
    if (!iso) return '—';
    return iso.replace('T', ' ').slice(11, 16);
}

async function reload(preferredId = null) {
    const [dashboard, tickets] = await Promise.all([api('/api/dashboard'), api('/api/tickets')]);
    state.dashboard = dashboard;
    state.tickets = tickets;
    if (preferredId && tickets.some(t => t.id === preferredId)) {
        state.selectedId = preferredId;
    } else if (!state.selectedId || !tickets.some(t => t.id === state.selectedId)) {
        const hot = tickets.find(t => t.state === 'ESCALATED') || tickets[0];
        state.selectedId = hot ? hot.id : null;
    }
    if (state.selectedId) {
        state.detail = await api('/api/tickets/' + encodeURIComponent(state.selectedId));
    } else {
        state.detail = null;
    }
    render();
}

function render() {
    renderKpis();
    renderBoard();
    renderDetail();
    renderSide();
    renderBottom();
    const d = state.dashboard || {};
    document.getElementById('cpBadge').textContent = '检查点 ' + (d.checkpointRuns || 0) + ' run';
}

function renderKpis() {
    const d = state.dashboard || {};
    const items = [
        { label: '待响应工单', value: d.openTickets || 0, foot: (d.waitingCustomer || 0) + ' 张等待客户回复', cls: '' },
        { label: '已超时', value: d.overdue || 0, foot: '超出值班时段承诺时长', cls: 'danger' },
        { label: '升级中', value: d.escalated || 0, foot: 'L1–L3 自动升级', cls: 'warn' },
        { label: '今日解决', value: d.resolvedToday || 0, foot: '累计解决 ' + (d.resolved || 0) + ' 张', cls: 'good' },
        { label: 'SLA 达标率', value: (d.slaCompliancePct || 0) + '%', foot: '按已解决工单统计', cls: 'good' }
    ];
    document.getElementById('kpis').innerHTML = items.map(i => `
        <div class="kpi ${i.cls}">
            <div class="label">${esc(i.label)}</div>
            <div class="value">${esc(i.value)}</div>
            <div class="foot">${esc(i.foot)}</div>
        </div>`).join('');
}

function renderBoard() {
    const box = document.getElementById('board');
    if (!state.tickets.length) {
        box.innerHTML = '<div class="empty">暂无工单，点右上角「生成演示数据」</div>';
        return;
    }
    box.innerHTML = COLUMNS.map(([key, label]) => {
        const list = state.tickets.filter(t => t.state === key);
        return `<div class="col" data-state="${key}">
            <div class="col-head"><span>${label}</span><span class="cnt">${list.length}</span></div>
            <div class="col-body">${list.map(t => {
                const pc = PRIORITY_COLOR[t.priority] || 'gray';
                const barColor = t.slaColor === 'red' ? '#dc2626' : (t.slaColor === 'amber' ? '#d97706' : '#15a34a');
                return `<div class="tcard ${t.id === state.selectedId ? 'active' : ''}" data-id="${esc(t.id)}">
                    <div class="t1">
                        <span class="subj">${esc(t.subject)}</span>
                        ${badge(t.priority, pc)}
                    </div>
                    <div class="meta">
                        <span>${esc(t.customer)}</span>
                        ${t.vip ? badge('VIP', 'vip') : ''}
                        ${t.escalationLevel > 0 ? badge('L' + t.escalationLevel, 'red') : ''}
                    </div>
                    <div class="mini-bar"><i style="width:${Math.min(100, t.slaPercent)}%;background:${barColor}"></i></div>
                    <div class="meta"><span>${t.consumedMinutes} / ${t.targetMinutes} 分钟</span>${t.paused ? '<span>计时暂停</span>' : ''}</div>
                </div>`;
            }).join('') || '<div class="empty">空</div>'}</div>
        </div>`;
    }).join('');

    box.querySelectorAll('.tcard').forEach(el => {
        el.addEventListener('click', async () => {
            state.selectedId = el.dataset.id;
            state.detail = await api('/api/tickets/' + encodeURIComponent(state.selectedId));
            render();
        });
    });
}

function renderDetail() {
    const box = document.getElementById('detailMain');
    if (!state.detail || !state.detail.ticket) {
        box.innerHTML = `<div class="empty big"><div class="empty-icon">◷</div><p>选择上方工单查看 SLA 计时与升级路径</p></div>`;
        return;
    }
    const t = state.detail.ticket;
    const pc = PRIORITY_COLOR[t.priority] || 'gray';
    const canAdvance = ['NEW', 'TRIAGED'].includes(t.state);
    const canWait = t.state === 'IN_PROGRESS';
    const canReply = ['WAITING_CUSTOMER', 'ESCALATED'].includes(t.state);
    const canResolve = ['IN_PROGRESS', 'ESCALATED', 'WAITING_CUSTOMER'].includes(t.state);
    const canClose = t.state === 'RESOLVED';
    const canPay = t.state === 'ESCALATED' && !t.awaitingApproval;

    const ringColor = t.slaColor === 'red' ? '#dc2626' : (t.slaColor === 'amber' ? '#d97706' : '#15a34a');

    box.innerHTML = `
        <div class="detail-head">
            <div class="detail-title">
                <h3>${esc(t.subject)}</h3>
                <div class="sub">
                    <span>${esc(t.id)}</span>
                    <span>${esc(t.customer)} · ${esc(t.customerZone)}</span>
                    <span>${esc(t.group)} / ${esc(t.assignee || '未分派')}</span>
                    ${t.vip ? badge('VIP 客户', 'vip') : ''}
                    ${badge('P' + t.priority.slice(1) + ' ' + t.priorityLabel, pc)}
                </div>
                <div class="sub">
                    <span>客户本地 ${esc(t.customerLocalTime)}</span>
                    <span>${esc(t.customerZoneNote)}</span>
                </div>
            </div>
            <div class="detail-actions">
                ${canAdvance ? '<button class="btn blue" id="btnAdvance">推进流程</button>' : ''}
                ${canWait ? '<button class="btn" id="btnWait">转等待客户</button>' : ''}
                ${canReply ? '<button class="btn" id="btnReply">客户已回复</button>' : ''}
                ${canResolve ? '<button class="btn green" id="btnResolve">标记解决</button>' : ''}
                ${canClose ? '<button class="btn" id="btnClose">关单</button>' : ''}
                ${canPay ? '<button class="btn violet" id="btnPay">提交赔付审批</button>' : ''}
                <button class="btn" id="btnCrash">模拟崩溃</button>
                <button class="btn" id="btnResume">从检查点恢复</button>
            </div>
        </div>

        <div class="section">
            <div class="section-title">SLA 倒计时（只计客服在线时段）</div>
            <div class="sla-box">
                <div class="sla-ring">
                    <div style="width:104px;height:104px;border-radius:50%;
                        background:conic-gradient(${ringColor} ${Math.min(100, t.slaPercent)}%, #e9eef6 0);
                        display:grid;place-items:center">
                        <div style="width:82px;height:82px;border-radius:50%;background:#f8fafd;display:grid;place-items:center">
                            <div>
                                <div class="sla-big" style="color:${ringColor}">${t.slaPercent}<small>%</small></div>
                                <div class="sla-meta">已消耗</div>
                            </div>
                        </div>
                    </div>
                </div>
                <div>
                    <div style="display:flex;justify-content:space-between;align-items:baseline">
                        <b style="font-size:14px">${t.paused ? '计时已暂停' : (t.slaColor === 'red' ? '已超出 SLA' : '剩余 ' + t.remainingMinutes + ' 分钟')}</b>
                        <span class="muted">目标 ${t.targetMinutes} 分钟 · 已用 ${t.consumedMinutes} 分钟</span>
                    </div>
                    <div class="sla-track" style="margin-top:8px"><i class="${t.slaColor}" style="width:${Math.min(100, t.slaPercent)}%"></i></div>
                    <div class="sla-legend"><span>开始</span><span>70% 预警</span><span>超时</span></div>
                    <div class="sla-facts">
                        <div class="fact">客户回复轮次<b>${t.replyRounds}</b></div>
                        <div class="fact">升级等级<b>L${t.escalationLevel}</b></div>
                        <div class="fact">已发通知<b>${t.notifiedLevels.length} 条</b></div>
                        <div class="fact">等待超时关单<b>${t.autoCloseInHours === null || t.autoCloseInHours === undefined ? '—' : t.autoCloseInHours + ' 小时'}</b></div>
                    </div>
                </div>
            </div>
        </div>

        <div class="section">
            <div class="section-title">升级路径（超时 / 多轮未解决 / VIP）</div>
            <div class="esc-path">
                ${['L0 一线处理', 'L1 超时提醒', 'L2 团队升级', 'L3 管理层介入'].map((label, i) => {
                    const done = t.escalationLevel >= i && i > 0;
                    const cur = t.escalationLevel === i && i > 0;
                    const cls = 'esc-node' + (done ? ' done' : '') + (cur ? ' current' : '');
                    return `<div class="${cls}"><div class="dot">${i}</div><div class="lbl"><b>${label}</b>${done ? '已触发' : '未触发'}</div><div class="esc-line"></div></div>`;
                }).join('')}
            </div>
            ${t.escalationLevel > 0
                ? `<div class="esc-note">已触发 L${t.escalationLevel}：${esc((t.timeline.find(e => e.type === 'escalate') || {}).detail || '')}。通知按「工单 + 级别」幂等，同级别不会重复发送。</div>`
                : `<div class="esc-note" style="background:#f8fafd;border-color:#e3e8f0;color:#64748b">未触发升级：SLA 消耗、回复轮次与 VIP 规则均未命中。</div>`}
        </div>
    `;
    bindActions(t);
}

function renderSide() {
    const apBox = document.getElementById('approvalPanel');
    const tlBox = document.getElementById('timelinePanel');
    if (!state.detail || !state.detail.ticket) {
        apBox.innerHTML = '<div class="panel-head"><h2>赔付审批</h2></div><div class="empty">暂无</div>';
        tlBox.innerHTML = '<div class="panel-head"><h2>工单时间线</h2></div><div class="empty">暂无</div>';
        return;
    }
    const t = state.detail.ticket;
    const ap = state.detail.approval;
    apBox.innerHTML = `<div class="panel-head"><h2>赔付审批（人工门禁）</h2></div>` + (ap ? `
        <div class="approval-card">
            <div class="ac-title">🔒 待审批 ${badge('PENDING', 'amber')}</div>
            <div class="ac-sum">${esc(ap.summary)}<br/>审批号 ${esc(ap.approvalId)}</div>
            <div class="ac-actions">
                <input id="approveComment" placeholder="审批意见（可选）"/>
                <button class="btn green" id="btnApprove" data-id="${esc(ap.approvalId)}">批准</button>
                <button class="btn red" id="btnReject" data-id="${esc(ap.approvalId)}">驳回</button>
            </div>
        </div>` : `<div class="pad muted">${t.awaitingApproval ? '审批处理中…' : '当前没有挂起的赔付审批。升级到 L1 以上后可提交赔付。'}</div>`);

    tlBox.innerHTML = `<div class="panel-head"><h2>工单时间线</h2><span class="hint">含客户时区换算</span></div>
        <div class="pad"><div class="timeline">` + (t.timeline || []).slice().reverse().map(e => `
            <div class="tl-item ${EVENT_CLASS[e.type] || ''}">
                <div class="tl-top">
                    <span class="tl-step">${EVENT_LABEL[e.type] || e.type}</span>
                    ${badge(e.actor, 'gray')}
                    <span class="tl-time">${hhmm(e.at)}</span>
                </div>
                <div class="tl-detail">${esc(e.detail)}${e.tzNote ? `<span class="tz">${esc(e.tzNote)}</span>` : ''}</div>
            </div>`).join('') + `</div></div>`;

    const btnApprove = document.getElementById('btnApprove');
    if (btnApprove) {
        btnApprove.addEventListener('click', async () => {
            const comment = (document.getElementById('approveComment') || {}).value || '';
            try {
                const r = await api('/api/approvals/' + btnApprove.dataset.id + '/approve',
                    { method: 'POST', body: JSON.stringify({ operator: '客服主管', comment }) });
                await reload(state.selectedId);
                toast('已批准，入账单 ' + r.creditNo);
            } catch (e) { toast(e.message, true); }
        });
        document.getElementById('btnReject').addEventListener('click', async () => {
            const comment = (document.getElementById('approveComment') || {}).value || '超出赔付权限';
            try {
                await api('/api/approvals/' + document.getElementById('btnReject').dataset.id + '/reject',
                    { method: 'POST', body: JSON.stringify({ operator: '客服主管', comment }) });
                await reload(state.selectedId);
                toast('已驳回赔付申请');
            } catch (e) { toast(e.message, true); }
        });
    }
}

function renderBottom() {
    const cps = (state.detail && state.detail.checkpoints) || [];
    document.getElementById('checkpointList').innerHTML = cps.length ? cps.map(c => `
        <div class="cp-row">
            <span class="cp-seq">#${c.seq}</span>
            <span class="cp-step">${esc(c.step)}</span>
            ${badge(c.state, 'gray')}
            <span class="cp-time">${hhmm(c.createdAt)}</span>
        </div>`).join('') : '<div class="empty">选择工单后展示检查点</div>';

    const d = state.dashboard || {};
    const policy = d.slaPolicy || {};
    const events = (d.events || []).slice(-8).reverse();
    document.getElementById('policyBox').innerHTML = `
        <table class="policy">
            <thead><tr><th>优先级</th><th>说明</th><th>目标时长</th></tr></thead>
            <tbody>${Object.keys(policy).map(k => `<tr>
                <td>${badge(k, PRIORITY_COLOR[k] || 'gray')}</td>
                <td>${esc(policy[k].label)}</td>
                <td><b>${policy[k].targetMinutes}</b> 分钟</td>
            </tr>`).join('')}</tbody>
        </table>
        <div class="muted" style="margin-top:10px">累计发送升级通知 ${d.notificationsSent || 0} 条（幂等去重后）</div>
        <div class="audit-box">${events.map(e => `
            <div class="cp-row">
                <span class="cp-seq">${esc(e.actor)}</span>
                <span class="cp-step">${esc(e.action)}</span>
                <span class="cp-time">${hhmm(e.at)}</span>
            </div>`).join('') || '<div class="empty">暂无审计</div>'}</div>`;
}

function bindActions(t) {
    const bind = (id, fn) => {
        const el = document.getElementById(id);
        if (el) el.addEventListener('click', fn);
    };
    bind('btnAdvance', async () => {
        try {
            await api(`/api/tickets/${t.id}/advance`, { method: 'POST' });
            await reload(t.id);
            toast('流程已推进并重新评估升级');
        } catch (e) { toast(e.message, true); }
    });
    bind('btnWait', async () => {
        try {
            await api(`/api/tickets/${t.id}/wait`, {
                method: 'POST', body: JSON.stringify({ text: '需要客户提供错误日志' })
            });
            await reload(t.id);
            toast('已转等待客户，SLA 计时暂停');
        } catch (e) { toast(e.message, true); }
    });
    bind('btnReply', async () => {
        try {
            await api(`/api/tickets/${t.id}/reply`, {
                method: 'POST', body: JSON.stringify({ text: '补充日志已上传' })
            });
            await reload(t.id);
            toast('客户已回复，SLA 计时恢复');
        } catch (e) { toast(e.message, true); }
    });
    bind('btnResolve', async () => {
        try {
            await api(`/api/tickets/${t.id}/resolve`, {
                method: 'POST', body: JSON.stringify({ text: '已定位根因并恢复服务', operator: '客服-陈果' })
            });
            await reload(t.id);
            toast('已标记解决，等待关单');
        } catch (e) { toast(e.message, true); }
    });
    bind('btnClose', async () => {
        try {
            await api(`/api/tickets/${t.id}/close`, {
                method: 'POST', body: JSON.stringify({ text: '客户确认解决' })
            });
            await reload(t.id);
            toast('工单已关单');
        } catch (e) { toast(e.message, true); }
    });
    bind('btnPay', async () => {
        try {
            await api(`/api/tickets/${t.id}/compensation`, {
                method: 'POST', body: JSON.stringify({ amountYuan: 500, reason: 'SLA 超时补偿' })
            });
            await reload(t.id);
            toast('已提交赔付审批，工单挂起等待主管');
        } catch (e) { toast(e.message, true); }
    });
    bind('btnCrash', async () => {
        try {
            const r = await api(`/api/tickets/${t.id}/crash?after=2`, { method: 'POST' });
            await reload();
            toast(r.crashed ? `已强杀：检查点 ${r.checkpointSeqAfter} 条，内存上下文已丢弃` : '未触发崩溃');
        } catch (e) { toast(e.message, true); }
    });
    bind('btnResume', async () => {
        try {
            await api(`/api/tickets/${t.id}/resume`, { method: 'POST' });
            await reload(t.id);
            toast('已从检查点恢复并继续');
        } catch (e) { toast(e.message, true); }
    });
}

document.getElementById('btnDemo').addEventListener('click', async () => {
    try {
        const r = await api('/api/demo', { method: 'POST' });
        await reload();
        toast(r.message || '演示数据已生成');
    } catch (e) { toast(e.message, true); }
});

document.getElementById('btnScan').addEventListener('click', async () => {
    try {
        const r = await api('/api/scan', { method: 'POST' });
        await reload();
        toast(r.autoClosed && r.autoClosed.length
            ? `扫描完成：${r.autoClosed.length} 张超时工单自动关单`
            : '扫描完成：暂无需要自动关单的工单');
    } catch (e) { toast(e.message, true); }
});

document.getElementById('btnReset').addEventListener('click', async () => {
    try {
        await api('/api/reset', { method: 'POST' });
        state.selectedId = null;
        await reload();
        toast('演示数据已重置');
    } catch (e) { toast(e.message, true); }
});

(async function boot() {
    try {
        // 支持 ?focus=工单号 直接定位，方便演示与截图
        const focus = new URLSearchParams(location.search).get('focus');
        await reload(focus || null);
        if (!state.tickets.length) {
            await api('/api/demo', { method: 'POST' });
            await reload();
        }
    } catch (e) {
        toast('初始化失败：' + e.message, true);
    }
})();
