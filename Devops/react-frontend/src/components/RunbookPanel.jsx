import React from 'react';
import JenkinsService from '../services/JenkinsService';

// ── Markdown renderer (no library — handles ## headings, numbered/bullet lists) ──
function RunbookMarkdown({ text }) {
    if (!text) return null;
    const lines = text.split('\n');
    const elements = [];
    let key = 0;

    for (let i = 0; i < lines.length; i++) {
        const line = lines[i];
        if (line.startsWith('## ')) {
            elements.push(
                <h3 key={key++} style={{
                    fontSize: 12, fontWeight: 700, color: 'var(--accent)',
                    margin: '14px 0 6px', textTransform: 'uppercase',
                    letterSpacing: '0.06em', borderBottom: '1px solid var(--border)',
                    paddingBottom: 4,
                }}>
                    {line.slice(3)}
                </h3>
            );
        } else if (/^\d+\.\s/.test(line)) {
            elements.push(
                <div key={key++} style={{
                    display: 'flex', gap: 8, padding: '3px 0',
                    fontSize: 12, lineHeight: 1.5, color: 'var(--text-secondary)',
                }}>
                    <span style={{ color: 'var(--accent)', fontWeight: 700, minWidth: 16, flexShrink: 0 }}>
                        {line.match(/^(\d+)\./)[1]}.
                    </span>
                    <span>{line.replace(/^\d+\.\s/, '')}</span>
                </div>
            );
        } else if (line.startsWith('- ') || line.startsWith('* ')) {
            elements.push(
                <div key={key++} style={{
                    display: 'flex', gap: 8, padding: '2px 0',
                    fontSize: 12, lineHeight: 1.5, color: 'var(--text-secondary)',
                }}>
                    <span style={{ color: 'var(--accent)', flexShrink: 0 }}>•</span>
                    <span>{line.slice(2)}</span>
                </div>
            );
        } else if (line.trim() === '') {
            elements.push(<div key={key++} style={{ height: 4 }} />);
        } else {
            elements.push(
                <p key={key++} style={{
                    fontSize: 12, lineHeight: 1.6, color: 'var(--text-secondary)',
                    margin: '4px 0',
                }}>
                    {line}
                </p>
            );
        }
    }
    return <div>{elements}</div>;
}

// ── Main component ────────────────────────────────────────────────────────────
export default function RunbookPanel({ jobName, jobDetails }) {
    const [runbook,       setRunbook]       = React.useState(null);   // latest from DB
    const [generating,    setGenerating]    = React.useState(false);
    const [loaded,        setLoaded]        = React.useState(false);
    const [copied,        setCopied]        = React.useState(false);
    const [historyOpen,   setHistoryOpen]   = React.useState(false);
    const [history,       setHistory]       = React.useState(null);
    const [viewingOld,    setViewingOld]    = React.useState(null);   // runbook from history

    // Show the button only when the job is actually distressed
    const isDistressed = jobDetails && (
        (jobDetails.consecutiveFailures != null && jobDetails.consecutiveFailures >= 2) ||
        Boolean(jobDetails.anomaly) ||
        (jobDetails.riskLevel === 'HIGH') ||
        (jobDetails.riskLevel === 'MEDIUM' && Boolean(jobDetails.flaky))
    );

    // Load latest saved runbook on first mount (silent — no spinner)
    React.useEffect(() => {
        if (!jobName || loaded) return;
        setLoaded(true);
        JenkinsService.getLatestRunbook(jobName)
            .then(r => { if (r.status === 200) setRunbook(r.data); })
            .catch(() => {});
    }, [jobName, loaded]);

    const handleGenerate = () => {
        setGenerating(true);
        setViewingOld(null);
        JenkinsService.generateRunbook(jobName)
            .then(r => { setRunbook(r.data); setHistory(null); /* invalidate cache */ })
            .catch(err => {
                setRunbook({
                    content: 'Failed to generate runbook: ' + (err.message || 'unknown error'),
                    generatedAt: new Date().toISOString(),
                });
            })
            .finally(() => setGenerating(false));
    };

    const handleCopy = () => {
        const text = viewingOld ? viewingOld.content : runbook?.content;
        if (!text) return;
        navigator.clipboard.writeText(text).then(() => {
            setCopied(true);
            setTimeout(() => setCopied(false), 2000);
        });
    };

    const loadHistory = () => {
        if (history !== null) return;
        JenkinsService.getRunbookHistory(jobName)
            .then(r => setHistory(r.data || []))
            .catch(() => setHistory([]));
    };

    const displayedRunbook = viewingOld || runbook;
    const ts = displayedRunbook?.generatedAt
        ? new Date(displayedRunbook.generatedAt).toLocaleString()
        : null;

    if (!isDistressed && !runbook) return null;

    return (
        <div style={{ marginTop: 2 }}>
            {/* Section header + generate button */}
            <div className="section-title" style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                <span>📋 On-Call Runbook</span>
                <div style={{ marginLeft: 'auto', display: 'flex', gap: 6, alignItems: 'center' }}>
                    {displayedRunbook && (
                        <button
                            className="btn btn-sm"
                            style={{
                                background: 'rgba(99,102,241,0.08)',
                                color: '#818cf8',
                                border: '1px solid rgba(99,102,241,0.2)',
                                fontSize: 11,
                            }}
                            onClick={() => {
                                setHistoryOpen(h => !h);
                                if (!historyOpen) loadHistory();
                            }}
                        >
                            {historyOpen ? '▲ hide history' : '▼ history'}
                        </button>
                    )}
                    <button
                        className="btn btn-sm"
                        style={{
                            background: generating
                                ? 'rgba(99,102,241,0.08)'
                                : 'rgba(99,102,241,0.15)',
                            color: '#818cf8',
                            border: '1px solid rgba(99,102,241,0.3)',
                            fontSize: 11,
                            minWidth: 110,
                        }}
                        onClick={handleGenerate}
                        disabled={generating}
                        title="Generate a new runbook using Claude AI"
                    >
                        {generating ? (
                            <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                                <span className="spinner" style={{ width: 10, height: 10 }} />
                                Generating…
                            </span>
                        ) : runbook ? '↺ Regenerate' : '✦ Generate Runbook'}
                    </button>
                </div>
            </div>

            {/* Generating skeleton */}
            {generating && (
                <div style={{
                    background: 'var(--surface-2)', borderRadius: 8, padding: '16px 14px',
                    border: '1px solid rgba(99,102,241,0.2)',
                }}>
                    <div style={{ display: 'flex', alignItems: 'center', gap: 10, color: '#818cf8', fontSize: 12 }}>
                        <span className="spinner" style={{ width: 14, height: 14 }} />
                        Claude is analyzing failure patterns and writing your runbook…
                    </div>
                    {[80, 60, 70, 50, 65].map((w, i) => (
                        <div key={i} style={{
                            height: 10, borderRadius: 4, marginTop: 10,
                            background: 'rgba(99,102,241,0.08)',
                            width: `${w}%`,
                            animation: 'pulse 1.5s ease-in-out infinite',
                            animationDelay: `${i * 0.15}s`,
                        }} />
                    ))}
                </div>
            )}

            {/* Runbook content */}
            {!generating && displayedRunbook && (
                <div style={{
                    background: 'var(--surface-2)', borderRadius: 8, padding: '14px',
                    border: '1px solid rgba(99,102,241,0.2)',
                    borderLeft: '3px solid #818cf8',
                }}>
                    {/* Metadata row */}
                    <div style={{
                        display: 'flex', alignItems: 'center', justifyContent: 'space-between',
                        marginBottom: 10,
                    }}>
                        <div style={{ display: 'flex', gap: 8, alignItems: 'center' }}>
                            {viewingOld && (
                                <span style={{
                                    fontSize: 10, fontWeight: 700, color: '#f59e0b',
                                    background: 'rgba(245,158,11,0.1)',
                                    padding: '1px 6px', borderRadius: 4,
                                }}>
                                    ARCHIVED
                                </span>
                            )}
                            {displayedRunbook.riskLevel && (
                                <span style={{
                                    fontSize: 10, fontWeight: 700,
                                    color: displayedRunbook.riskLevel === 'HIGH' ? '#ef4444'
                                         : displayedRunbook.riskLevel === 'MEDIUM' ? '#f59e0b' : '#22c55e',
                                    background: displayedRunbook.riskLevel === 'HIGH' ? 'rgba(239,68,68,0.1)'
                                              : displayedRunbook.riskLevel === 'MEDIUM' ? 'rgba(245,158,11,0.1)'
                                              : 'rgba(34,197,94,0.1)',
                                    padding: '1px 6px', borderRadius: 4,
                                }}>
                                    {displayedRunbook.riskLevel}
                                </span>
                            )}
                            {displayedRunbook.consecutiveFailures > 0 && (
                                <span style={{ fontSize: 10, color: 'var(--text-muted)' }}>
                                    {displayedRunbook.consecutiveFailures} consecutive failures
                                </span>
                            )}
                        </div>
                        <div style={{ display: 'flex', gap: 6, alignItems: 'center' }}>
                            {ts && (
                                <span style={{ fontSize: 10, color: 'var(--text-muted)' }}>
                                    {ts}
                                </span>
                            )}
                            <button
                                className="btn btn-sm"
                                style={{
                                    fontSize: 10, padding: '2px 8px',
                                    background: copied ? 'rgba(34,197,94,0.1)' : 'rgba(255,255,255,0.05)',
                                    color: copied ? '#22c55e' : 'var(--text-muted)',
                                    border: '1px solid var(--border)',
                                }}
                                onClick={handleCopy}
                            >
                                {copied ? '✓ Copied' : '⎘ Copy'}
                            </button>
                            {viewingOld && (
                                <button
                                    className="btn btn-sm"
                                    style={{ fontSize: 10, padding: '2px 8px' }}
                                    onClick={() => setViewingOld(null)}
                                >
                                    ← Latest
                                </button>
                            )}
                        </div>
                    </div>

                    {/* Rendered markdown */}
                    <RunbookMarkdown text={displayedRunbook.content} />
                </div>
            )}

            {/* History list */}
            {historyOpen && (
                <div style={{ marginTop: 6 }}>
                    {history === null ? (
                        <div style={{ fontSize: 12, color: 'var(--text-muted)', padding: '6px 0' }}>Loading…</div>
                    ) : history.length === 0 ? (
                        <div style={{ fontSize: 12, color: 'var(--text-muted)', padding: '6px 0' }}>No previous runbooks.</div>
                    ) : (
                        <div style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
                            {history.map((rb, i) => (
                                <div
                                    key={rb.id}
                                    onClick={() => { setViewingOld(rb); setHistoryOpen(false); }}
                                    style={{
                                        display: 'flex', alignItems: 'center', gap: 8,
                                        padding: '6px 10px', borderRadius: 6,
                                        background: 'var(--surface-2)',
                                        border: '1px solid var(--border)',
                                        cursor: 'pointer',
                                        fontSize: 11,
                                    }}
                                >
                                    <span style={{ color: 'var(--text-muted)', minWidth: 18 }}>#{i + 1}</span>
                                    <span style={{ color: 'var(--text-secondary)', flex: 1 }}>
                                        {new Date(rb.generatedAt).toLocaleString()}
                                    </span>
                                    {rb.riskLevel && (
                                        <span style={{
                                            fontSize: 10,
                                            color: rb.riskLevel === 'HIGH' ? '#ef4444'
                                                 : rb.riskLevel === 'MEDIUM' ? '#f59e0b' : '#22c55e',
                                        }}>
                                            {rb.riskLevel}
                                        </span>
                                    )}
                                    {rb.consecutiveFailures > 0 && (
                                        <span style={{ fontSize: 10, color: 'var(--text-muted)' }}>
                                            {rb.consecutiveFailures}✗
                                        </span>
                                    )}
                                </div>
                            ))}
                        </div>
                    )}
                </div>
            )}
        </div>
    );
}
