import React from 'react';
import { Sparkline } from './ui/MiniComponents';

function StageBadge({ label, color, bg }) {
    return (
        <span style={{
            fontSize: 9, fontWeight: 700, padding: '1px 5px', borderRadius: 3,
            color, background: bg, letterSpacing: '0.04em', flexShrink: 0,
        }}>
            {label}
        </span>
    );
}

export default function StageAnalytics({ data, loading }) {
    if (loading) {
        return (
            <div style={{ display: 'flex', alignItems: 'center', gap: 8, fontSize: 12, color: 'var(--text-muted)', padding: '8px 0' }}>
                <div className="spinner" style={{ width: 12, height: 12, borderWidth: 2 }} />
                Loading stage analytics…
            </div>
        );
    }

    if (!data || data.buildsAnalyzed === 0) {
        return (
            <div style={{ fontSize: 12, color: 'var(--text-muted)', padding: '6px 0', fontStyle: 'italic' }}>
                No stage history yet — open the drawer after a few builds to populate analytics.
            </div>
        );
    }

    const { stages, buildsAnalyzed, bottleneckStage, failureHotspot } = data;

    return (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
            {/* Summary row */}
            <div style={{ display: 'flex', gap: 16, fontSize: 11, color: 'var(--text-muted)' }}>
                <span>{buildsAnalyzed} build{buildsAnalyzed !== 1 ? 's' : ''} analysed</span>
                {bottleneckStage && (
                    <span>
                        Bottleneck: <strong style={{ color: '#f59e0b' }}>{bottleneckStage}</strong>
                    </span>
                )}
                {failureHotspot && failureHotspot !== bottleneckStage && (
                    <span>
                        Failure hotspot: <strong style={{ color: '#ef4444' }}>{failureHotspot}</strong>
                    </span>
                )}
            </div>

            {/* Stage rows */}
            {stages.map((s, i) => {
                const isBottleneck = s.stageName === bottleneckStage;
                const isHotspot    = s.stageName === failureHotspot;
                const failPct      = Math.round(s.failureRate * 100);
                const barColor     = isHotspot && failPct > 20 ? '#ef4444'
                                   : isBottleneck               ? '#f59e0b'
                                   : '#4361ee';

                return (
                    <div key={i} style={{
                        background: 'var(--surface-2)',
                        border: `1px solid ${isBottleneck || isHotspot ? 'rgba(245,158,11,0.2)' : 'var(--border)'}`,
                        borderRadius: 8,
                        padding: '10px 12px',
                        display: 'flex',
                        flexDirection: 'column',
                        gap: 8,
                    }}>
                        {/* Stage header */}
                        <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                            <span style={{ fontSize: 12, fontWeight: 600, color: 'var(--text-primary)', flex: 1 }}>
                                {s.stageName}
                            </span>
                            {isBottleneck && (
                                <StageBadge label="BOTTLENECK" color="#f59e0b" bg="rgba(245,158,11,0.15)" />
                            )}
                            {isHotspot && failPct > 0 && (
                                <StageBadge label="FAILURE HOTSPOT" color="#ef4444" bg="rgba(239,68,68,0.15)" />
                            )}
                            <span style={{ fontSize: 11, color: 'var(--text-muted)', flexShrink: 0 }}>
                                {s.totalRuns} run{s.totalRuns !== 1 ? 's' : ''}
                            </span>
                        </div>

                        {/* Duration bar */}
                        <div>
                            <div style={{ display: 'flex', justifyContent: 'space-between', marginBottom: 4 }}>
                                <span style={{ fontSize: 11, color: 'var(--text-muted)' }}>
                                    avg <strong style={{ color: 'var(--text-secondary)' }}>{s.avgDurationSeconds.toFixed(1)}s</strong>
                                    {' · '}max <strong style={{ color: 'var(--text-secondary)' }}>{s.maxDurationSeconds}s</strong>
                                </span>
                                <span style={{ fontSize: 11, color: barColor, fontWeight: 600 }}>
                                    {s.pctOfPipeline.toFixed(0)}% of pipeline
                                </span>
                            </div>
                            <div style={{ height: 5, borderRadius: 3, background: 'rgba(255,255,255,0.07)', overflow: 'hidden' }}>
                                <div style={{
                                    height: '100%',
                                    width: `${Math.min(s.pctOfPipeline, 100)}%`,
                                    background: barColor,
                                    borderRadius: 3,
                                    transition: 'width 0.4s ease',
                                    opacity: 0.75,
                                }} />
                            </div>
                        </div>

                        {/* Failure rate + sparkline */}
                        <div style={{ display: 'flex', alignItems: 'center', gap: 16 }}>
                            <div style={{ flex: 1 }}>
                                {failPct > 0 ? (
                                    <div style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
                                        <div style={{ height: 4, width: 60, borderRadius: 2, background: 'rgba(255,255,255,0.07)', overflow: 'hidden' }}>
                                            <div style={{ height: '100%', width: `${failPct}%`, background: '#ef4444', borderRadius: 2 }} />
                                        </div>
                                        <span style={{ fontSize: 11, color: '#ef4444', fontWeight: 600 }}>
                                            {failPct}% fail rate
                                        </span>
                                    </div>
                                ) : (
                                    <span style={{ fontSize: 11, color: '#22c55e' }}>✓ 0% failures</span>
                                )}
                            </div>
                            {s.durationHistory && s.durationHistory.length > 2 && (
                                <div title="Duration trend across last builds">
                                    <Sparkline
                                        values={s.durationHistory}
                                        width={80}
                                        height={24}
                                        color={barColor}
                                    />
                                </div>
                            )}
                        </div>
                    </div>
                );
            })}
        </div>
    );
}
