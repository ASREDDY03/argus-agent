import React, { useRef, useEffect } from 'react';

const SUGGESTIONS = [
    "Which job has the worst health score?",
    "Why is the fleet showing anomalies?",
    "What's our change failure rate and is it acceptable?",
    "Which jobs need immediate attention?",
    "How is our MTTR trending?",
];

export default function ArgusChat({ messages, loading, input, onInputChange, onSend, onClose }) {
    const messagesEndRef = useRef(null);
    const inputRef = useRef(null);

    // Scroll to latest message
    useEffect(() => {
        messagesEndRef.current?.scrollIntoView({ behavior: 'smooth' });
    }, [messages, loading]);

    // Focus input on open
    useEffect(() => {
        inputRef.current?.focus();
    }, []);

    const handleKey = (e) => {
        if (e.key === 'Enter' && !e.shiftKey) {
            e.preventDefault();
            if (input.trim() && !loading) onSend();
        }
    };

    return (
        <>
            <div className="drawer-overlay" onClick={onClose} />
            <aside className="drawer" style={{ width: 420 }}>
                {/* Header */}
                <div className="drawer-header">
                    <div>
                        <div className="drawer-title" style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                            <span style={{
                                width: 8, height: 8, borderRadius: '50%',
                                background: '#22c55e',
                                boxShadow: '0 0 6px #22c55e',
                                display: 'inline-block',
                                flexShrink: 0,
                            }} />
                            Ask Argus
                        </div>
                        <div className="drawer-subtitle">AI assistant · real-time fleet context</div>
                    </div>
                    <button className="close-btn" onClick={onClose}>×</button>
                </div>

                {/* Messages */}
                <div className="drawer-body" style={{ display: 'flex', flexDirection: 'column', gap: 0, paddingBottom: 0 }}>
                    {messages.length === 0 && !loading && (
                        <div style={{ padding: '0 0 16px' }}>
                            <div style={{ fontSize: 12, color: 'var(--text-muted)', marginBottom: 10 }}>
                                Ask anything about your Jenkins pipelines — Argus has access to real-time fleet data, DORA metrics, and recent alerts.
                            </div>
                            <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
                                {SUGGESTIONS.map((s, i) => (
                                    <button
                                        key={i}
                                        onClick={() => { onInputChange(s); setTimeout(onSend, 50); }}
                                        style={{
                                            background: 'var(--surface-2)',
                                            border: '1px solid var(--border)',
                                            borderRadius: 6,
                                            padding: '7px 11px',
                                            fontSize: 12,
                                            color: 'var(--text-secondary)',
                                            textAlign: 'left',
                                            cursor: 'pointer',
                                            transition: 'border-color 0.15s',
                                        }}
                                        onMouseEnter={e => e.currentTarget.style.borderColor = 'var(--accent)'}
                                        onMouseLeave={e => e.currentTarget.style.borderColor = 'var(--border)'}
                                    >
                                        {s}
                                    </button>
                                ))}
                            </div>
                        </div>
                    )}

                    <div style={{ flex: 1, overflowY: 'auto', display: 'flex', flexDirection: 'column', gap: 14, paddingBottom: 8 }}>
                        {messages.map((m, i) => (
                            <div key={i} style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
                                {/* User bubble */}
                                <div style={{ display: 'flex', justifyContent: 'flex-end' }}>
                                    <div style={{
                                        maxWidth: '80%',
                                        background: 'var(--accent)',
                                        color: '#fff',
                                        borderRadius: '12px 12px 2px 12px',
                                        padding: '8px 12px',
                                        fontSize: 13,
                                        lineHeight: 1.5,
                                    }}>
                                        {m.question}
                                    </div>
                                </div>
                                {/* Argus bubble */}
                                <div style={{ display: 'flex', gap: 8, alignItems: 'flex-start' }}>
                                    <div style={{
                                        width: 22, height: 22, borderRadius: '50%',
                                        background: 'rgba(67,97,238,0.15)',
                                        border: '1px solid rgba(67,97,238,0.3)',
                                        display: 'flex', alignItems: 'center', justifyContent: 'center',
                                        fontSize: 11, flexShrink: 0, marginTop: 2,
                                    }}>
                                        🔭
                                    </div>
                                    <div style={{
                                        maxWidth: '88%',
                                        background: 'var(--surface-2)',
                                        border: '1px solid var(--border)',
                                        borderRadius: '2px 12px 12px 12px',
                                        padding: '8px 12px',
                                        fontSize: 13,
                                        color: 'var(--text-secondary)',
                                        lineHeight: 1.6,
                                        whiteSpace: 'pre-wrap',
                                    }}>
                                        {m.answer}
                                        <div style={{ fontSize: 10, color: 'var(--text-muted)', marginTop: 6 }}>
                                            {m.timestamp} · {m.jobCount} job{m.jobCount !== 1 ? 's' : ''} in context
                                        </div>
                                    </div>
                                </div>
                            </div>
                        ))}

                        {/* Loading indicator */}
                        {loading && (
                            <div style={{ display: 'flex', gap: 8, alignItems: 'flex-start' }}>
                                <div style={{
                                    width: 22, height: 22, borderRadius: '50%',
                                    background: 'rgba(67,97,238,0.15)',
                                    border: '1px solid rgba(67,97,238,0.3)',
                                    display: 'flex', alignItems: 'center', justifyContent: 'center',
                                    fontSize: 11, flexShrink: 0, marginTop: 2,
                                }}>
                                    🔭
                                </div>
                                <div style={{
                                    background: 'var(--surface-2)',
                                    border: '1px solid var(--border)',
                                    borderRadius: '2px 12px 12px 12px',
                                    padding: '10px 14px',
                                    display: 'flex', gap: 5, alignItems: 'center',
                                }}>
                                    {[0, 1, 2].map(d => (
                                        <div key={d} style={{
                                            width: 6, height: 6, borderRadius: '50%',
                                            background: 'var(--accent)',
                                            opacity: 0.7,
                                            animation: `pulse 1.2s ease-in-out ${d * 0.2}s infinite`,
                                        }} />
                                    ))}
                                </div>
                            </div>
                        )}
                        <div ref={messagesEndRef} />
                    </div>

                    {/* Input bar — sticky at bottom */}
                    <div style={{
                        position: 'sticky', bottom: 0,
                        background: 'var(--surface)',
                        borderTop: '1px solid var(--border)',
                        padding: '12px 0 4px',
                        display: 'flex', gap: 8, alignItems: 'flex-end',
                    }}>
                        <textarea
                            ref={inputRef}
                            rows={1}
                            placeholder="Ask about your pipelines…"
                            value={input}
                            onChange={e => onInputChange(e.target.value)}
                            onKeyDown={handleKey}
                            disabled={loading}
                            style={{
                                flex: 1,
                                resize: 'none',
                                background: 'var(--surface-2)',
                                border: '1px solid var(--border)',
                                borderRadius: 8,
                                padding: '8px 12px',
                                fontSize: 13,
                                color: 'var(--text-primary)',
                                fontFamily: 'inherit',
                                outline: 'none',
                                lineHeight: 1.5,
                                maxHeight: 100,
                                overflowY: 'auto',
                            }}
                            onFocus={e => e.target.style.borderColor = 'var(--accent)'}
                            onBlur={e => e.target.style.borderColor = 'var(--border)'}
                        />
                        <button
                            className="btn btn-primary"
                            onClick={onSend}
                            disabled={!input.trim() || loading}
                            style={{ padding: '8px 14px', flexShrink: 0 }}
                        >
                            {loading ? <div className="spinner" style={{ width: 13, height: 13, borderWidth: 2 }} /> : '↑ Ask'}
                        </button>
                    </div>
                </div>
            </aside>
        </>
    );
}
