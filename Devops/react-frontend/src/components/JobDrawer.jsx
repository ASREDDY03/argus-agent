import React from 'react';
import { formatTs, statusClass, computeTrends } from './utils/dashboardUtils';
import {
    Sparkline, StatusDots, TrendBadge, StreakBadge, SlaBadge,
    HealthScore, RiskBadge, FlakyBadge, ProbabilityBar, StageTimeline,
} from './ui/MiniComponents';
import StageAnalytics from './StageAnalytics';
import RunbookPanel from './RunbookPanel';
import JenkinsService from '../services/JenkinsService';

// ── Build Trend Chart (SVG bar chart) ────────────────────────────────────────
function BuildTrendChart({ history }) {
    const BAR_W   = 10;
    const BAR_GAP = 3;
    const H       = 60;
    const PAD_B   = 14; // bottom padding for x-axis labels

    // Show last 30 builds, oldest→newest left→right
    const builds = history.slice(-30);
    if (builds.length < 2) return null;

    const maxDur = Math.max(...builds.map(b => b.duration || 0), 1);
    const W = builds.length * (BAR_W + BAR_GAP) - BAR_GAP;

    return (
        <div style={{ marginTop: 16 }}>
            <div style={{ fontSize: 11, color: 'var(--text-muted)', marginBottom: 6 }}>
                Build Trend — last {builds.length} runs
                <span style={{ marginLeft: 12, display: 'inline-flex', gap: 10, alignItems: 'center' }}>
                    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                        <span style={{ width: 8, height: 8, borderRadius: 2, background: '#22c55e', display: 'inline-block' }} />
                        <span style={{ fontSize: 10 }}>Success</span>
                    </span>
                    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                        <span style={{ width: 8, height: 8, borderRadius: 2, background: '#ef4444', display: 'inline-block' }} />
                        <span style={{ fontSize: 10 }}>Failure</span>
                    </span>
                    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                        <span style={{ width: 8, height: 8, borderRadius: 2, background: '#f59e0b', display: 'inline-block' }} />
                        <span style={{ fontSize: 10 }}>Other</span>
                    </span>
                </span>
            </div>
            <svg width={W} height={H + PAD_B} style={{ overflow: 'visible', display: 'block' }}>
                {builds.map((b, i) => {
                    const dur  = b.duration || 0;
                    const barH = Math.max(3, Math.round((dur / maxDur) * H));
                    const x    = i * (BAR_W + BAR_GAP);
                    const y    = H - barH;
                    const color = b.status === 'SUCCESS' ? '#22c55e'
                                : b.status === 'FAILURE' ? '#ef4444'
                                : '#f59e0b';
                    const label = `${b.status} · ${dur}s`;
                    return (
                        <g key={i}>
                            <rect
                                x={x} y={y} width={BAR_W} height={barH}
                                rx={2} fill={color} opacity={0.85}
                                style={{ cursor: 'default' }}
                            >
                                <title>{label}</title>
                            </rect>
                            {/* Tick mark every 5 builds */}
                            {i % 5 === 0 && (
                                <text
                                    x={x + BAR_W / 2} y={H + PAD_B - 1}
                                    textAnchor="middle"
                                    style={{ fontSize: 9, fill: 'var(--text-muted)', fontFamily: 'inherit' }}
                                >
                                    {builds.length - i}
                                </text>
                            )}
                        </g>
                    );
                })}
                {/* Baseline */}
                <line x1={0} y1={H} x2={W} y2={H} stroke="var(--border)" strokeWidth={1} />
            </svg>
        </div>
    );
}

function timeAgo(isoString) {
    if (!isoString) return null;
    const diffMs = Date.now() - new Date(isoString).getTime();
    const diffMin = Math.round(diffMs / 60000);
    if (diffMin < 1) return 'just now';
    if (diffMin === 1) return '1 min ago';
    if (diffMin < 60) return `${diffMin} min ago`;
    const diffH = Math.floor(diffMin / 60);
    return diffH === 1 ? '1 hr ago' : `${diffH} hrs ago`;
}

export default function JobDrawer({
    selectedJob, jobDetails, jobSummary, jobStages,
    demoMode, triggeringJob,
    onClose, onTriggerBuild,
}) {
    const drawerTrends = jobDetails ? computeTrends(jobDetails.history || []) : null;
    const [snoozing, setSnoozing] = React.useState(false);
    const [insightHistory, setInsightHistory] = React.useState(null);
    const [historyOpen, setHistoryOpen] = React.useState(false);
    const [stageAnalytics, setStageAnalytics] = React.useState(null);
    const [stageAnalyticsOpen, setStageAnalyticsOpen] = React.useState(false);
    const [loadingStageAnalytics, setLoadingStageAnalytics] = React.useState(false);

    const loadStageAnalytics = () => {
        if (stageAnalytics !== null || demoMode || !selectedJob) return;
        setLoadingStageAnalytics(true);
        JenkinsService.getStageAnalytics(selectedJob.jobName)
            .then(r => { setStageAnalytics(r.data); setLoadingStageAnalytics(false); })
            .catch(() => { setStageAnalytics({ buildsAnalyzed: 0, stages: [] }); setLoadingStageAnalytics(false); });
    };

    const loadHistory = () => {
        if (insightHistory !== null || demoMode || !selectedJob) return;
        fetch(`/api/jobs/${encodeURIComponent(selectedJob.jobName)}/insights/history`)
            .then(r => r.json())
            .then(data => setInsightHistory(Array.isArray(data) ? data : []))
            .catch(() => setInsightHistory([]));
    };

    const handleSnooze = async (e) => {
        e.stopPropagation();
        setSnoozing(true);
        try {
            await fetch(`/api/jobs/${encodeURIComponent(selectedJob.jobName)}/snooze`, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ hours: 4 }),
            });
            onClose(); // close drawer so list refreshes on next WS push
        } catch (_) {
            setSnoozing(false);
        }
    };

    const handleUnsnooze = async (e) => {
        e.stopPropagation();
        setSnoozing(true);
        try {
            await fetch(`/api/jobs/${encodeURIComponent(selectedJob.jobName)}/snooze`, { method: 'DELETE' });
            onClose();
        } catch (_) {
            setSnoozing(false);
        }
    };

    return (
        <>
            <div className="drawer-overlay" onClick={onClose} />
            <aside className="drawer">
                <div className="drawer-header">
                    <div>
                        <div className="drawer-title">{selectedJob?.jobName}</div>
                        <div className="drawer-subtitle">Build insights · AI analysis · Trends</div>
                    </div>
                    <div style={{ display: 'flex', gap: 8, alignItems: 'center' }}>
                        {!demoMode && selectedJob && (
                            <button
                                className="btn btn-sm"
                                style={{ background: 'rgba(34,197,94,0.1)', color: 'var(--success)', border: '1px solid rgba(34,197,94,0.25)' }}
                                onClick={e => onTriggerBuild(e, selectedJob.jobName)}
                                disabled={triggeringJob === selectedJob?.jobName}
                            >
                                {triggeringJob === selectedJob?.jobName ? '…' : '▶ Trigger Build'}
                            </button>
                        )}
                        {!demoMode && jobDetails && (jobDetails.anomaly || jobDetails.flaky) && (
                            jobDetails.snoozed ? (
                                <button
                                    className="btn btn-sm"
                                    style={{ background: 'rgba(99,102,241,0.1)', color: '#818cf8', border: '1px solid rgba(99,102,241,0.25)' }}
                                    onClick={handleUnsnooze}
                                    disabled={snoozing}
                                    title="Remove snooze — resume alerts"
                                >
                                    {snoozing ? '…' : '🔔 Unsnooze'}
                                </button>
                            ) : (
                                <button
                                    className="btn btn-sm"
                                    style={{ background: 'rgba(245,158,11,0.1)', color: '#f59e0b', border: '1px solid rgba(245,158,11,0.25)' }}
                                    onClick={handleSnooze}
                                    disabled={snoozing}
                                    title="Snooze alerts for 4 hours"
                                >
                                    {snoozing ? '…' : '🔕 Snooze 4h'}
                                </button>
                            )
                        )}
                        <button className="close-btn" onClick={onClose}>×</button>
                    </div>
                </div>

                <div className="drawer-body">
                    {!jobDetails ? (
                        <div className="drawer-loading">
                            <div className="spinner" />
                            Fetching build data…
                        </div>
                    ) : (
                        <>
                            {/* AI Insight */}
                            <div className="insight-box">
                                <div className="insight-header" style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
                                    <span>✦ AI Insight</span>
                                    {jobDetails.updatedAt && (
                                        <span style={{ fontSize: 11, color: 'var(--text-muted)', fontWeight: 400 }}>
                                            Analyzed {timeAgo(jobDetails.updatedAt)}
                                        </span>
                                    )}
                                </div>
                                <div className="insight-text">
                                    {jobDetails.insight || 'No insight available for this build.'}
                                </div>
                            </div>

                            {/* Snoozed indicator */}
                            {jobDetails.snoozed && (
                                <div style={{ display: 'flex', alignItems: 'center', gap: 8, padding: '6px 10px', background: 'rgba(99,102,241,0.08)', borderRadius: 6, border: '1px solid rgba(99,102,241,0.2)' }}>
                                    <span style={{ fontSize: 13 }}>🔕</span>
                                    <span style={{ fontSize: 12, color: '#818cf8', fontWeight: 500 }}>Snoozed — alerts suppressed for this job</span>
                                </div>
                            )}

                            {/* Anomaly flag */}
                            {jobDetails.anomaly && (
                                <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                                    <span className="anomaly-badge">⚠ Anomaly Detected</span>
                                    <span style={{ fontSize: 12, color: 'var(--text-muted)' }}>
                                        build duration or status is outside normal range
                                    </span>
                                </div>
                            )}

                            {/* SLA breach */}
                            {jobDetails.slaBreach && (
                                <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                                    <SlaBadge breach={true} />
                                    <span style={{ fontSize: 12, color: 'var(--text-muted)' }}>
                                        build duration exceeded your configured SLA threshold
                                    </span>
                                </div>
                            )}

                            {/* Failure prediction */}
                            {jobDetails.failureProbability != null && (
                                <div style={{ background: 'var(--surface-2)', borderRadius: 8, padding: '12px 14px' }}>
                                    <div style={{ fontSize: 12, fontWeight: 600, color: 'var(--text-secondary)', marginBottom: 10, display: 'flex', alignItems: 'center', gap: 8 }}>
                                        ◆ Failure Prediction
                                        <RiskBadge riskLevel={jobDetails.riskLevel} probability={jobDetails.failureProbability} />
                                    </div>
                                    <ProbabilityBar probability={jobDetails.failureProbability} riskLevel={jobDetails.riskLevel} />
                                </div>
                            )}

                            {/* Trend metrics */}
                            {drawerTrends && (
                                <div>
                                    <div className="section-title" style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
                                        Health Metrics
                                        {jobDetails.healthScore != null && <HealthScore score={jobDetails.healthScore} />}
                                    </div>
                                    <div className="summary-grid">
                                        <div className="summary-card">
                                            <div className="summary-card-label">Success Rate</div>
                                            <div className="summary-card-value" style={{
                                                color: drawerTrends.successRate >= 80 ? 'var(--success)' : drawerTrends.successRate >= 50 ? '#f59e0b' : 'var(--failure)'
                                            }}>
                                                {drawerTrends.successRate}%
                                            </div>
                                        </div>
                                        <div className="summary-card">
                                            <div className="summary-card-label">Avg Duration</div>
                                            <div className="summary-card-value">{drawerTrends.avgDuration}s</div>
                                        </div>
                                        <div className="summary-card">
                                            <div className="summary-card-label">MTTR</div>
                                            <div className="summary-card-value">
                                                {drawerTrends.mttr != null ? `${drawerTrends.mttr}m` : '—'}
                                            </div>
                                        </div>
                                        <div className="summary-card">
                                            <div className="summary-card-label">Trend</div>
                                            <div className="summary-card-value" style={{ paddingTop: 2 }}>
                                                <TrendBadge trend={drawerTrends.trend} />
                                            </div>
                                        </div>
                                        {jobDetails.flakinessScore != null && (
                                            <div className="summary-card">
                                                <div className="summary-card-label">Flakiness</div>
                                                <div className="summary-card-value" style={{ paddingTop: 2 }}>
                                                    <FlakyBadge flaky={jobDetails.flaky} score={jobDetails.flakinessScore} />
                                                    {!jobDetails.flaky && (
                                                        <span style={{ fontSize: 12, color: 'var(--text-muted)' }}>
                                                            {Math.round(jobDetails.flakinessScore * 100)}% — stable
                                                        </span>
                                                    )}
                                                </div>
                                            </div>
                                        )}
                                        {jobDetails.consecutiveFailures > 0 && (
                                            <div className="summary-card">
                                                <div className="summary-card-label">Failure Streak</div>
                                                <div className="summary-card-value" style={{ paddingTop: 2 }}>
                                                    <StreakBadge count={jobDetails.consecutiveFailures} />
                                                </div>
                                            </div>
                                        )}
                                    </div>

                                    {/* Duration sparkline */}
                                    {jobDetails.history && jobDetails.history.length > 1 && (
                                        <div style={{ marginTop: 16 }}>
                                            <div style={{ fontSize: 11, color: 'var(--text-muted)', marginBottom: 6 }}>
                                                Duration over last {jobDetails.history.length} builds
                                            </div>
                                            <div style={{ display: 'flex', alignItems: 'center', gap: 12 }}>
                                                <Sparkline
                                                    values={jobDetails.history.map(h => h.duration || 0)}
                                                    width={200}
                                                    height={40}
                                                    color={drawerTrends.trend === 'degrading' ? '#ef4444' : '#4361ee'}
                                                />
                                                <StatusDots history={jobDetails.history} count={15} />
                                            </div>
                                        </div>
                                    )}
                                </div>
                            )}

                            {/* Build summary */}
                            {jobSummary && (
                                <div>
                                    <div className="section-title">Latest Build</div>
                                    <div className="summary-grid">
                                        <div className="summary-card">
                                            <div className="summary-card-label">Build #</div>
                                            <div className="summary-card-value">#{jobSummary.buildNumber}</div>
                                        </div>
                                        <div className="summary-card">
                                            <div className="summary-card-label">Result</div>
                                            <div className="summary-card-value" style={{ color: jobSummary.result === 'SUCCESS' ? 'var(--success)' : jobSummary.result === 'FAILURE' ? 'var(--failure)' : 'var(--text-secondary)' }}>
                                                {jobSummary.result || 'UNKNOWN'}
                                            </div>
                                        </div>
                                        <div className="summary-card">
                                            <div className="summary-card-label">Duration</div>
                                            <div className="summary-card-value">{jobSummary.durationSeconds}s</div>
                                        </div>
                                        <div className="summary-card">
                                            <div className="summary-card-label">Started</div>
                                            <div className="summary-card-value" style={{ fontSize: 12, fontWeight: 500 }}>{formatTs(jobSummary.timestamp)}</div>
                                        </div>
                                        {jobSummary.queueWaitMs > 0 && (
                                            <div className="summary-card">
                                                <div className="summary-card-label">Queue Wait</div>
                                                <div className="summary-card-value">{jobSummary.queueWaitMs}ms</div>
                                            </div>
                                        )}
                                        {jobSummary.startedBy && (
                                            <div className="summary-card">
                                                <div className="summary-card-label">Triggered By</div>
                                                <div className="summary-card-value" style={{ fontSize: 12 }}>{jobSummary.startedBy}</div>
                                            </div>
                                        )}
                                    </div>
                                </div>
                            )}

                            {/* Pipeline stages — latest build */}
                            {jobStages && jobStages.length > 0 && (
                                <div>
                                    <div className="section-title">Pipeline Stages</div>
                                    <StageTimeline stages={jobStages} />
                                </div>
                            )}

                            {/* Stage analytics — cross-build aggregate */}
                            {!demoMode && jobStages && jobStages.length > 0 && (
                                <div>
                                    <div
                                        className="section-title"
                                        style={{ cursor: 'pointer', display: 'flex', alignItems: 'center', gap: 8 }}
                                        onClick={() => {
                                            const next = !stageAnalyticsOpen;
                                            setStageAnalyticsOpen(next);
                                            if (next) loadStageAnalytics();
                                        }}
                                    >
                                        <span>◈ Stage Analytics</span>
                                        <span style={{ fontSize: 11, color: 'var(--text-muted)', marginLeft: 'auto' }}>
                                            {stageAnalyticsOpen ? '▲ hide' : '▼ show'}
                                        </span>
                                    </div>
                                    {stageAnalyticsOpen && (
                                        <StageAnalytics
                                            data={stageAnalytics}
                                            loading={loadingStageAnalytics}
                                        />
                                    )}
                                </div>
                            )}

                            {/* On-Call Runbook */}
                            {!demoMode && (
                                <RunbookPanel
                                    jobName={selectedJob?.jobName}
                                    jobDetails={jobDetails}
                                />
                            )}

                            {/* AI Insight History */}
                            {!demoMode && (
                                <div>
                                    <div
                                        className="section-title"
                                        style={{ cursor: 'pointer', display: 'flex', alignItems: 'center', gap: 8 }}
                                        onClick={() => { setHistoryOpen(h => !h); if (!historyOpen) loadHistory(); }}
                                    >
                                        <span>✦ Insight History</span>
                                        <span style={{ fontSize: 11, color: 'var(--text-muted)', marginLeft: 'auto' }}>
                                            {historyOpen ? '▲ hide' : '▼ show'}
                                        </span>
                                    </div>
                                    {historyOpen && (
                                        insightHistory === null ? (
                                            <div style={{ fontSize: 12, color: 'var(--text-muted)', padding: '8px 0' }}>Loading…</div>
                                        ) : insightHistory.length === 0 ? (
                                            <div style={{ fontSize: 12, color: 'var(--text-muted)', padding: '8px 0' }}>No history yet — monitor hasn't run.</div>
                                        ) : (
                                            <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
                                                {insightHistory.map((h, i) => (
                                                    <div key={i} style={{ background: 'var(--surface-2)', borderRadius: 6, padding: '8px 10px', borderLeft: `3px solid ${h.anomaly ? '#f59e0b' : '#22c55e'}` }}>
                                                        <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 4 }}>
                                                            <span style={{ fontSize: 10, fontWeight: 700, color: h.riskLevel === 'HIGH' ? '#ef4444' : h.riskLevel === 'MEDIUM' ? '#f59e0b' : '#22c55e' }}>
                                                                {h.riskLevel}
                                                            </span>
                                                            <span style={{ fontSize: 11, color: 'var(--text-muted)' }}>{timeAgo(h.recordedAt)}</span>
                                                            {h.anomaly && <span style={{ fontSize: 10, color: '#f59e0b' }}>⚠ anomaly</span>}
                                                        </div>
                                                        <div style={{ fontSize: 12, color: 'var(--text-secondary)', lineHeight: 1.4 }}>{h.insight || '—'}</div>
                                                    </div>
                                                ))}
                                            </div>
                                        )
                                    )}
                                </div>
                            )}

                            {/* Build trend chart */}
                            {jobDetails.history && jobDetails.history.length > 1 && (
                                <div>
                                    <div className="section-title">Build Trend</div>
                                    <BuildTrendChart history={jobDetails.history} />
                                </div>
                            )}

                            {/* Build history */}
                            {jobDetails.history && jobDetails.history.length > 0 && (
                                <div>
                                    <div className="section-title" style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
                                        <span>Build History</span>
                                        {!demoMode && (
                                            <a
                                                href={`/api/jobs/${encodeURIComponent(selectedJob?.jobName)}/history/export`}
                                                download
                                                className="btn btn-ghost btn-sm"
                                                style={{ fontSize: 11, textDecoration: 'none' }}
                                            >
                                                ↓ CSV
                                            </a>
                                        )}
                                    </div>
                                    <table className="history-table">
                                        <thead>
                                            <tr>
                                                <th>Timestamp</th>
                                                <th>Status</th>
                                                <th>Duration</th>
                                            </tr>
                                        </thead>
                                        <tbody>
                                            {jobDetails.history.map((h, i) => (
                                                <tr key={i}>
                                                    <td>{formatTs(h.timestamp)}</td>
                                                    <td>
                                                        <span className={`status-pill ${statusClass(h.status)}`} style={{ fontSize: 10 }}>
                                                            {h.status || 'UNKNOWN'}
                                                        </span>
                                                    </td>
                                                    <td>{h.duration}s</td>
                                                </tr>
                                            ))}
                                        </tbody>
                                    </table>
                                </div>
                            )}
                        </>
                    )}
                </div>
            </aside>
        </>
    );
}
