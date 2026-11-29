import React from 'react';

// ── Fleet Health Trend Chart ──────────────────────────────────────────────────
function FleetHealthChart({ snapshots }) {
    if (!snapshots || snapshots.length < 2) return null;

    const W = 340, H = 80, PAD_L = 28, PAD_B = 18, PAD_R = 8, PAD_T = 8;
    const plotW = W - PAD_L - PAD_R;
    const plotH = H - PAD_T - PAD_B;

    const scores = snapshots.map(s => s.avgHealthScore);
    const minScore = Math.max(0,  Math.min(...scores) - 5);
    const maxScore = Math.min(100, Math.max(...scores) + 5);
    const range = maxScore - minScore || 1;

    const toX = i => PAD_L + (i / (snapshots.length - 1)) * plotW;
    const toY = v => PAD_T + plotH - ((v - minScore) / range) * plotH;

    const pts = snapshots.map((s, i) => `${toX(i)},${toY(s.avgHealthScore)}`).join(' ');
    // Close path for area fill
    const areaPath = `M${toX(0)},${toY(snapshots[0].avgHealthScore)} `
        + snapshots.map((s, i) => `L${toX(i)},${toY(s.avgHealthScore)}`).join(' ')
        + ` L${toX(snapshots.length - 1)},${PAD_T + plotH} L${toX(0)},${PAD_T + plotH} Z`;

    // X-axis labels — show first, middle, last dates
    const labelIdxs = [0, Math.floor(snapshots.length / 2), snapshots.length - 1];
    const fmtDate = iso => {
        const d = new Date(iso);
        return `${d.getMonth() + 1}/${d.getDate()}`;
    };

    // Healthy threshold line at 80
    const y80 = toY(80);

    return (
        <div>
            <div style={{ fontSize: 11, color: 'var(--text-muted)', marginBottom: 6 }}>
                Fleet health trend · last {snapshots.length} readings
            </div>
            <svg width={W} height={H} style={{ display: 'block', overflow: 'visible' }}>
                <defs>
                    <linearGradient id="healthGrad" x1="0" y1="0" x2="0" y2="1">
                        <stop offset="0%"   stopColor="#4361ee" stopOpacity="0.3" />
                        <stop offset="100%" stopColor="#4361ee" stopOpacity="0.02" />
                    </linearGradient>
                </defs>
                {/* Area */}
                <path d={areaPath} fill="url(#healthGrad)" />
                {/* Healthy threshold */}
                {y80 > PAD_T && y80 < PAD_T + plotH && (
                    <>
                        <line x1={PAD_L} y1={y80} x2={W - PAD_R} y2={y80}
                            stroke="#22c55e" strokeWidth={1} strokeDasharray="4 3" opacity={0.5} />
                        <text x={PAD_L - 2} y={y80 + 3} textAnchor="end"
                            style={{ fontSize: 8, fill: '#22c55e', fontFamily: 'inherit' }}>80</text>
                    </>
                )}
                {/* Y axis label */}
                <text x={PAD_L - 2} y={PAD_T + 4} textAnchor="end"
                    style={{ fontSize: 8, fill: 'var(--text-muted)', fontFamily: 'inherit' }}>
                    {Math.round(maxScore)}
                </text>
                {/* Line */}
                <polyline points={pts} fill="none" stroke="#4361ee"
                    strokeWidth="2" strokeLinejoin="round" strokeLinecap="round" />
                {/* Dots + tooltips */}
                {snapshots.map((s, i) => {
                    const dotColor = s.avgHealthScore >= 80 ? '#22c55e'
                                   : s.avgHealthScore >= 50 ? '#f59e0b' : '#ef4444';
                    return (
                        <circle key={i} cx={toX(i)} cy={toY(s.avgHealthScore)} r="3"
                            fill={dotColor} stroke="var(--surface)" strokeWidth="1.5">
                            <title>{fmtDate(s.recordedAt)}: {s.avgHealthScore.toFixed(0)} health · {s.anomalyCount} anomalies</title>
                        </circle>
                    );
                })}
                {/* Baseline */}
                <line x1={PAD_L} y1={PAD_T + plotH} x2={W - PAD_R} y2={PAD_T + plotH}
                    stroke="var(--border)" strokeWidth={1} />
                {/* X labels */}
                {labelIdxs.map(i => (
                    <text key={i} x={toX(i)} y={H - 2} textAnchor="middle"
                        style={{ fontSize: 9, fill: 'var(--text-muted)', fontFamily: 'inherit' }}>
                        {fmtDate(snapshots[i].recordedAt)}
                    </text>
                ))}
            </svg>
        </div>
    );
}

// ── Colour helpers ────────────────────────────────────────────────────────────
const PERF_COLORS = {
    Elite:  { text: '#22c55e', bg: 'rgba(34,197,94,0.12)',  border: 'rgba(34,197,94,0.3)'  },
    High:   { text: '#4361ee', bg: 'rgba(67,97,238,0.12)',  border: 'rgba(67,97,238,0.3)'  },
    Medium: { text: '#f59e0b', bg: 'rgba(245,158,11,0.12)', border: 'rgba(245,158,11,0.3)' },
    Low:    { text: '#ef4444', bg: 'rgba(239,68,68,0.12)',  border: 'rgba(239,68,68,0.3)'  },
    'N/A':  { text: '#94a3b8', bg: 'rgba(148,163,184,0.1)', border: 'rgba(148,163,184,0.2)'},
};

function PerfBadge({ level }) {
    const c = PERF_COLORS[level] || PERF_COLORS['N/A'];
    return (
        <span style={{
            fontSize: 10, fontWeight: 700, padding: '2px 7px', borderRadius: 4,
            color: c.text, background: c.bg, border: `1px solid ${c.border}`,
        }}>
            {level}
        </span>
    );
}

// Fleet-level DORA classification based on aggregated metrics
function fleetDeployPerf(v)  { return v >= 1 ? 'Elite' : v >= 0.14 ? 'High' : v >= 0.033 ? 'Medium' : 'Low'; }
function fleetMttrPerf(h)    { return h === 0 ? 'N/A' : h < 1 ? 'Elite' : h < 24 ? 'High' : h < 168 ? 'Medium' : 'Low'; }
function fleetCfrPerf(p)     { return p <= 5 ? 'Elite' : p <= 15 ? 'High' : p <= 45 ? 'Medium' : 'Low'; }

function formatFreq(v) {
    if (v >= 1)    return `${v.toFixed(1)}/day`;
    if (v >= 0.14) return `${(v * 7).toFixed(1)}/week`;
    if (v >= 0.033)return `${(v * 30).toFixed(1)}/month`;
    return `${v.toFixed(2)}/day`;
}

function formatMttr(h) {
    if (h === 0)   return '—';
    if (h < 1)     return `${Math.round(h * 60)}m`;
    if (h < 24)    return `${h.toFixed(1)}h`;
    return `${(h / 24).toFixed(1)}d`;
}

function formatLeadTime(min) {
    if (min === 0) return '—';
    if (min < 1)   return `${Math.round(min * 60)}s`;
    if (min < 60)  return `${min.toFixed(1)}m`;
    return `${(min / 60).toFixed(1)}h`;
}

// ── Big metric card ───────────────────────────────────────────────────────────
function DoraCard({ title, value, perf, description, note }) {
    const c = PERF_COLORS[perf] || PERF_COLORS['N/A'];
    return (
        <div style={{
            flex: '1 1 180px', background: 'var(--surface)',
            border: `1px solid ${c.border}`, borderRadius: 10,
            padding: '16px 18px', display: 'flex', flexDirection: 'column', gap: 6,
        }}>
            <div style={{ fontSize: 11, fontWeight: 600, color: 'var(--text-muted)', textTransform: 'uppercase', letterSpacing: '0.06em' }}>
                {title}
            </div>
            <div style={{ fontSize: 26, fontWeight: 700, color: c.text, lineHeight: 1.1 }}>
                {value}
            </div>
            <div style={{ marginTop: 2 }}>
                <PerfBadge level={perf} />
            </div>
            <div style={{ fontSize: 11, color: 'var(--text-muted)', marginTop: 4, lineHeight: 1.4 }}>
                {description}
            </div>
            {note && (
                <div style={{ fontSize: 10, color: 'var(--text-muted)', fontStyle: 'italic', marginTop: 2 }}>
                    {note}
                </div>
            )}
        </div>
    );
}

// ── Main component ────────────────────────────────────────────────────────────
export default function DoraMetricsDashboard({ data, loading, fleetHealth, onRefresh }) {
    if (loading) {
        return (
            <div style={{ display: 'flex', alignItems: 'center', gap: 10, padding: '40px 0', color: 'var(--text-muted)', fontSize: 13 }}>
                <div className="spinner" style={{ width: 16, height: 16, borderWidth: 2 }} />
                Computing DORA metrics…
            </div>
        );
    }

    if (!data) {
        return (
            <div className="empty-state">
                <div className="empty-icon">◈</div>
                <div className="empty-title">No build history yet</div>
                <div className="empty-sub">DORA metrics will appear once builds have been polled and stored.</div>
            </div>
        );
    }

    const { perJobMetrics, fleetDeployFreqPerDay, fleetMttrHours, fleetChangeFailureRate,
            fleetLeadTimeMinutes, totalDeployments, totalFailures, windowDays } = data;

    return (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 24 }}>

            {/* Header */}
            <div style={{ display: 'flex', alignItems: 'flex-start', justifyContent: 'space-between' }}>
                <div>
                    <div style={{ fontSize: 15, fontWeight: 600, color: 'var(--text-primary)', marginBottom: 4 }}>
                        DORA Metrics
                    </div>
                    <div style={{ fontSize: 13, color: 'var(--text-muted)' }}>
                        Four key DevOps Research & Assessment metrics — computed from {windowDays}-day build history.
                        Fleet totals: <strong style={{ color: 'var(--text-secondary)' }}>{totalDeployments} deployments</strong>, <strong style={{ color: '#ef4444' }}>{totalFailures} failures</strong>.
                    </div>
                </div>
                {onRefresh && (
                    <button className="btn btn-ghost btn-sm" onClick={onRefresh}>↻ Refresh</button>
                )}
            </div>

            {/* Fleet cards */}
            <div style={{ display: 'flex', gap: 14, flexWrap: 'wrap' }}>
                <DoraCard
                    title="Deploy Frequency"
                    value={formatFreq(fleetDeployFreqPerDay)}
                    perf={fleetDeployPerf(fleetDeployFreqPerDay)}
                    description="Successful builds per day (avg across jobs)"
                    note="Elite: multiple/day · High: weekly · Medium: monthly"
                />
                <DoraCard
                    title="Lead Time"
                    value={formatLeadTime(fleetLeadTimeMinutes)}
                    perf={fleetLeadTimeMinutes < 15 ? 'Elite' : fleetLeadTimeMinutes < 60 ? 'High' : fleetLeadTimeMinutes < 240 ? 'Medium' : 'Low'}
                    description="Avg build duration of successful runs (proxy)"
                    note="Approximation — actual lead time requires SCM data"
                />
                <DoraCard
                    title="MTTR"
                    value={formatMttr(fleetMttrHours)}
                    perf={fleetMttrPerf(fleetMttrHours)}
                    description="Mean time to restore: failure-to-green gap"
                    note="Elite: <1h · High: <1d · Medium: <1w"
                />
                <DoraCard
                    title="Change Failure Rate"
                    value={`${fleetChangeFailureRate.toFixed(1)}%`}
                    perf={fleetCfrPerf(fleetChangeFailureRate)}
                    description="Percentage of builds that resulted in FAILURE"
                    note="Elite: ≤5% · High: ≤15% · Medium: ≤45%"
                />
            </div>

            {/* Fleet health trend */}
            {fleetHealth && fleetHealth.length >= 2 && (
                <div style={{
                    background: 'var(--surface)',
                    border: '1px solid var(--border)',
                    borderRadius: 10,
                    padding: '14px 18px',
                }}>
                    <div style={{ fontSize: 12, fontWeight: 600, color: 'var(--text-secondary)', marginBottom: 10 }}>
                        Fleet Health Trend
                    </div>
                    <FleetHealthChart snapshots={fleetHealth} />
                </div>
            )}

            {/* Per-job breakdown */}
            {perJobMetrics && perJobMetrics.length > 0 && (
                <div>
                    <div style={{ fontSize: 13, fontWeight: 600, color: 'var(--text-secondary)', marginBottom: 10 }}>
                        Per-Pipeline Breakdown
                    </div>
                    <div className="jobs-table-wrap">
                        <table className="jobs-table">
                            <thead>
                                <tr>
                                    <th>Pipeline</th>
                                    <th>Deploy Freq</th>
                                    <th>Lead Time</th>
                                    <th>MTTR</th>
                                    <th>Change Failure Rate</th>
                                    <th>Builds</th>
                                </tr>
                            </thead>
                            <tbody>
                                {perJobMetrics.map(j => (
                                    <tr key={j.jobName}>
                                        <td>
                                            <span className="job-name" style={{ fontSize: 13 }}>{j.jobName}</span>
                                        </td>
                                        <td>
                                            <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                                                <span style={{ fontSize: 13, color: 'var(--text-secondary)' }}>
                                                    {formatFreq(j.deployFreqPerDay)}
                                                </span>
                                                <PerfBadge level={j.deployPerf} />
                                            </div>
                                        </td>
                                        <td>
                                            <span style={{ fontSize: 13, color: 'var(--text-secondary)' }}>
                                                {formatLeadTime(j.leadTimeMinutes)}
                                            </span>
                                        </td>
                                        <td>
                                            <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                                                <span style={{ fontSize: 13, color: 'var(--text-secondary)' }}>
                                                    {formatMttr(j.mttrHours)}
                                                </span>
                                                <PerfBadge level={j.mttrPerf} />
                                            </div>
                                        </td>
                                        <td>
                                            <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                                                <span style={{ fontSize: 13, color: j.changeFailureRate > 45 ? '#ef4444' : j.changeFailureRate > 15 ? '#f59e0b' : 'var(--text-secondary)' }}>
                                                    {j.changeFailureRate.toFixed(1)}%
                                                </span>
                                                <PerfBadge level={j.cfrPerf} />
                                            </div>
                                        </td>
                                        <td>
                                            <span style={{ fontSize: 12, color: 'var(--text-muted)' }}>
                                                {j.successCount}✓ / {j.failureCount}✗ / {j.totalBuilds} total
                                            </span>
                                        </td>
                                    </tr>
                                ))}
                            </tbody>
                        </table>
                    </div>
                </div>
            )}
        </div>
    );
}
