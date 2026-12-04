import { useEffect, useMemo, useState } from 'react';
import type { ControlData, InboxEntry, StreamLogItem } from '../lib/control-types';
import { contactsMap, displayTalker } from '../lib/control-utils';
import { showConfirm } from '../lib/confirm';
import { Tabs } from '../components/hyperos/Tabs';

export type LogFilter = 'all' | 'replied' | 'failed' | 'skip' | 'preview';
export type ContactsMap = ReturnType<typeof contactsMap>;

export function stateMeta(st: string): { label: string; color: string; bg: string } {
  if (st === 'replied') return { label: '成功', color: '#30B350', bg: 'rgba(48,179,80,.13)' };
  if (st === 'failed') return { label: '失败', color: '#E55454', bg: 'rgba(229,84,84,.13)' };
  if (st === 'preview') return { label: '仅预览', color: '#3482FF', bg: 'rgba(52,130,255,.12)' };
  if (st === 'queued') return { label: '处理中', color: '#F5A524', bg: 'rgba(245,165,36,.15)' };
  return { label: '跳过', color: '#8C8C8C', bg: 'rgba(140,140,140,.13)' };
}

function srcLabel(src?: string): string {
  if (src === 'primary') return '主模型';
  if (src === 'primary_retry') return '主模型(重试)';
  if (src === 'backup') return '备用模型';
  if (src === 'proactive') return '主动发言';
  if (src === 'stt') return '语音转写';
  return src || '';
}

/** 旧版日志里 reason 是英文 key，这里统一翻成人话，新数据本来就是中文。 */
const REASON_CN: Record<string, string> = {
  chance_skip: '本轮概率跳过',
  group_prefix_miss: '群里没点名',
  group_at_other: '群里 @ 了别人',
  group_at_empty: '群里 @ 但没内容',
  duplicate: '重复消息',
  dup: '重复消息',
  cooldown: '冷却中',
  quota: '今日配额用完',
  quota_room: '本群今日总配额用完',
  quiet_hours: '夜间免打扰',
  chat_muted: '该会话已静音',
  blocked_in: '命中屏蔽词',
  not_allowed: '不在白名单',
  disabled: '总开关关闭',
  empty: '空消息',
  self: '自己发的',
  queue_full: '任务队列已满',
  whitelist_miss: '不在白名单',
  voice_disabled: '语音关闭',
  emoji_disabled: '表情关闭',
  pat_disabled: '拍一拍关闭',
  invalid_voice: '语音无效',
  invalid_image: '图片无效',
  invalid_mime: '图片格式不支持',
  stale: '排队过期',
};

export function reasonLabel(reason?: string): string {
  if (!reason) return '';
  return REASON_CN[reason] || reason;
}

/**
 * 显示层再兜一次群消息前缀：旧记录（更新前写入的）正文还带着「wxid_xxx: 」或「昵称: 」，
 * 这里只剥掉「看起来是发送者」的那一段，正常句子里的冒号不动。
 */
export function stripSenderPrefix(text: string, sender?: string): string {
  if (!text) return '';
  const s = text.replace(/^\s+/, '');
  const m = s.match(/^(wxid_[A-Za-z0-9_-]{4,64}|[^\s:：]{1,32})[:：]\s*/);
  if (!m) return s;
  const head = m[1];
  const looksLikeSender = head.startsWith('wxid_')
    || (sender ? head === sender : false);
  return looksLikeSender ? s.slice(m[0].length) : s;
}

function fmtNum(n?: number): string {
  if (!n || n <= 0) return '0';
  return n.toLocaleString('en-US');
}

function fmtTimeShort(ts: number): string {
  if (!ts) return '';
  return new Date(ts).toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false });
}

function fmtTimeFull(ts: number): string {
  if (!ts) return '';
  const d = new Date(ts);
  return `${d.getMonth() + 1}-${String(d.getDate()).padStart(2, '0')} ${fmtTimeShort(ts)}`;
}

function fmtDur(ms?: number): string {
  if (!ms || ms <= 0) return '';
  return ms < 1000 ? `${ms}ms` : `${(ms / 1000).toFixed(ms >= 10000 ? 1 : 2)}s`;
}

/** 单条日志行（首页与日志页共用，严格对齐白色卡片 + 状态圆点 + Token 胶囊 + 右箭头）。 */
export function LogItemRow({
  item,
  cmap,
  onSelect,
}: {
  item: InboxEntry;
  cmap: ContactsMap;
  onSelect: (it: InboxEntry) => void;
}) {
  const m = stateMeta(item.state);
  const tok = item.totalTokens || 0;
  const dur = fmtDur(item.durationMs);
  const who = displayTalker(item.t, cmap);
  const senderDiff = item.sender && item.sender !== item.t && item.sender !== who ? item.sender : '';

  return (
    <button
      type="button"
      className="hx-row hx-row-btn"
      style={{ alignItems: 'flex-start', padding: '13px 16px' }}
      onClick={() => onSelect(item)}
    >
      <span className="hx-dot" style={{ background: m.color, marginTop: 7 }} />
      <div style={{ flex: 1, minWidth: 0 }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
          <span className="hx-row-title" style={{ fontSize: 15, fontWeight: 550 }}>{who}</span>
          {item.trigger ? (
            <span className="hx-tag" style={{ marginRight: 0 }}>{item.trigger}</span>
          ) : null}
          {senderDiff ? (
            <span style={{ fontSize: 11, color: 'var(--hx-muted)', maxWidth: 110, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
              {senderDiff}
            </span>
          ) : null}
          <span style={{ marginLeft: 'auto', fontSize: 11, color: 'var(--hx-muted)', flexShrink: 0 }}>
            {fmtTimeShort(item.ts)}
          </span>
        </div>

        <div
          className="hx-row-sub"
          style={{
            marginTop: 4,
            color: 'var(--hx-ink)',
            opacity: 0.78,
            display: '-webkit-box',
            WebkitLineClamp: 2,
            WebkitBoxOrient: 'vertical',
            overflow: 'hidden',
          }}
        >
          {stripSenderPrefix(item.text, item.sender) || '[无文本]'}
        </div>

        {item.state === 'failed' ? (
          <div
            style={{
              marginTop: 6,
              padding: '5px 8px',
              borderRadius: 8,
              background: 'rgba(229,84,84,.1)',
              color: 'var(--hx-danger)',
              fontSize: 12,
              lineHeight: 1.4,
            }}
          >
            {reasonLabel(item.reason) || '调用失败'}
            {item.errorDetail ? ` · ${item.errorDetail.split('\n')[0]}` : ''}
          </div>
        ) : item.reply ? (
          <div
            style={{
              marginTop: 6,
              padding: '5px 8px',
              borderRadius: 8,
              background: 'rgba(127,127,127,.08)',
              fontSize: 12.5,
              lineHeight: 1.45,
              display: '-webkit-box',
              WebkitLineClamp: 2,
              WebkitBoxOrient: 'vertical',
              overflow: 'hidden',
            }}
          >
            <span style={{ color: 'var(--hx-muted)' }}>鲸鲸：</span>{item.reply}
          </div>
        ) : item.reason ? (
          <div style={{ marginTop: 4, fontSize: 12, color: m.color }}>
            {m.label} · {reasonLabel(item.reason)}
          </div>
        ) : null}

        {(tok > 0 || dur || item.model || (item.tools && item.tools.length > 0)) ? (
          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6, marginTop: 6, alignItems: 'center' }}>
            <span
              style={{
                fontSize: 10.5,
                padding: '1px 7px',
                borderRadius: 8,
                background: m.bg,
                color: m.color,
                fontWeight: 550,
              }}
            >
              {m.label}
            </span>
            {tok > 0 ? (
              <span className="hx-tag" style={{ marginRight: 0 }}>
                {fmtNum(tok)} tok ({item.promptTokens || 0}↑ {item.completionTokens || 0}↓)
              </span>
            ) : null}
            {dur ? <span className="hx-tag" style={{ marginRight: 0 }}>{dur}</span> : null}
            {item.tools && item.tools.length > 0 ? (
              <span className="hx-tag" style={{ marginRight: 0 }}>工具×{item.tools.length}</span>
            ) : null}
            {item.model ? (
              <span style={{ fontSize: 10.5, color: 'var(--hx-muted)', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap', maxWidth: 140 }}>
                {item.model}
              </span>
            ) : null}
          </div>
        ) : null}
      </div>
      <span className="hx-chev" style={{ alignSelf: 'center' }}>›</span>
    </button>
  );
}

/** 点击某条日志后进入的详情子页。 */
export function LogDetailView({
  item,
  cmap,
  onBack,
}: {
  item: InboxEntry;
  cmap: ContactsMap;
  onBack: () => void;
}) {
  const [copied, setCopied] = useState(false);
  const m = stateMeta(item.state);
  const who = displayTalker(item.t, cmap);
  const copyText = () => {
    const lines = [
      `会话：${who} (${item.t})`,
      item.sender ? `发送者：${item.sender}` : '',
      `时间：${fmtTimeFull(item.ts)}`,
      `状态：${m.label}${item.reason ? ' · ' + reasonLabel(item.reason) : ''}`,
      item.sendStatus ? `发送回执：${item.sendStatus}` : '',
      item.model ? `模型：${item.model}${item.src ? ' (' + srcLabel(item.src) + ')' : ''}` : '',
      item.durationMs ? `耗时：${fmtDur(item.durationMs)}` : '',
      (item.totalTokens || 0) > 0
        ? `Token：总计 ${item.totalTokens}（输入 ${item.promptTokens || 0} / 输出 ${item.completionTokens || 0}）`
        : '',
      item.tools && item.tools.length > 0 ? `工具：${item.tools.join(', ')}` : '',
      `--- 收到消息 ---\n${stripSenderPrefix(item.text, item.sender)}`,
      item.reply ? `--- 鲸鲸回复 ---\n${item.reply}` : '',
      item.errorDetail ? `--- 失败详情 ---\n${item.errorDetail}` : '',
    ].filter(Boolean).join('\n');
    try {
      navigator.clipboard?.writeText(lines);
      setCopied(true);
      setTimeout(() => setCopied(false), 1800);
    } catch {}
  };

  return (
    <div className="hx-shell">
      <div className="hx-toolbar">
        <button type="button" className="hx-icon-btn" aria-label="返回" onClick={onBack}>‹</button>
        <h1 className="hx-title" style={{ fontSize: 20, padding: 0, flex: 1 }}>日志详情</h1>
        <button type="button" className="hx-pill" onClick={copyText}>
          {copied ? '已复制' : '复制'}
        </button>
      </div>

      <div className="hx-scroll">
        <div className="hx-card">
          <div className="hx-banner" style={{ alignItems: 'center' }}>
            <span className="hx-dot" style={{ background: m.color, width: 10, height: 10, marginTop: 0 }} />
            <div style={{ flex: 1, minWidth: 0 }}>
              <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
                <span className="hx-row-title" style={{ fontWeight: 600 }}>{m.label}</span>
                {item.trigger ? <span className="hx-tag">{item.trigger}</span> : null}
                {item.sendStatus ? (
                  <span style={{ fontSize: 12, color: item.state === 'failed' ? 'var(--hx-danger)' : 'var(--hx-muted)' }}>
                    {item.sendStatus}
                  </span>
                ) : null}
              </div>
              <div className="hx-row-sub">
                {who} · {fmtTimeFull(item.ts)}
                {item.durationMs ? ` · 耗时 ${fmtDur(item.durationMs)}` : ''}
              </div>
            </div>
          </div>
          {item.sender && item.sender !== item.t ? (
            <div className="hx-row">
              <span className="hx-row-sub" style={{ marginTop: 0 }}>发送者</span>
              <span style={{ fontSize: 13.5, wordBreak: 'break-all' }}>{item.sender}</span>
            </div>
          ) : null}
          <div className="hx-row">
            <span className="hx-row-sub" style={{ marginTop: 0 }}>会话 ID</span>
            <span style={{ fontSize: 12.5, color: 'var(--hx-muted)', wordBreak: 'break-all' }}>{item.t}</span>
          </div>
        </div>

        {(item.state === 'failed' || item.reason || item.errorDetail) ? (
          <>
            <div className="hx-section-label">原因与错误详情</div>
            <div
              className="hx-card"
              style={{
                padding: '13px 16px',
                background: item.state === 'failed' ? 'rgba(229,84,84,.08)' : undefined,
              }}
            >
              {item.reason ? (
                <div style={{ fontSize: 15, fontWeight: 600, color: item.state === 'failed' ? 'var(--hx-danger)' : 'var(--hx-ink)' }}>
                  {reasonLabel(item.reason)}
                </div>
              ) : null}
              {item.errorDetail ? (
                <pre
                  style={{
                    margin: '8px 0 0',
                    fontSize: 12.5,
                    lineHeight: 1.55,
                    whiteSpace: 'pre-wrap',
                    wordBreak: 'break-word',
                    color: 'var(--hx-danger)',
                    fontFamily: 'ui-monospace, monospace',
                  }}
                >
                  {item.errorDetail}
                </pre>
              ) : null}
            </div>
          </>
        ) : null}

        {(item.model || (item.totalTokens || 0) > 0 || (item.tools && item.tools.length > 0)) ? (
          <>
            <div className="hx-section-label">模型与 Token 消耗</div>
            <div className="hx-card">
              <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr 1fr', borderBottom: '1px solid var(--hx-hairline)' }}>
                {[
                  ['输入 Token', fmtNum(item.promptTokens)],
                  ['输出 Token', fmtNum(item.completionTokens)],
                  ['总计 Token', fmtNum(item.totalTokens)],
                ].map(([k, v]) => (
                  <div key={k} style={{ padding: '12px 10px', textAlign: 'center' }}>
                    <div style={{ fontSize: 17, fontWeight: 650, color: 'var(--hx-accent)' }}>{v}</div>
                    <div style={{ fontSize: 11, color: 'var(--hx-muted)', marginTop: 2 }}>{k}</div>
                  </div>
                ))}
              </div>
              {item.model ? (
                <div className="hx-row">
                  <span className="hx-row-sub" style={{ marginTop: 0 }}>模型 / 通道</span>
                  <span style={{ fontSize: 13.5, textAlign: 'right', wordBreak: 'break-all' }}>
                    {item.model}{item.src ? ` · ${srcLabel(item.src)}` : ''}
                  </span>
                </div>
              ) : null}
              {item.tools && item.tools.length > 0 ? (
                <div className="hx-row">
                  <span className="hx-row-sub" style={{ marginTop: 0 }}>调用工具</span>
                  <div style={{ display: 'flex', flexWrap: 'wrap', gap: 4, justifyContent: 'flex-end' }}>
                    {item.tools.map((tn, idx) => (
                      <span key={`${tn}-${idx}`} className="hx-tag" style={{ marginRight: 0 }}>{tn}</span>
                    ))}
                  </div>
                </div>
              ) : null}
            </div>
          </>
        ) : null}

        <div className="hx-section-label">收到消息原文</div>
        <div className="hx-card">
          <div className="hx-preview">
            <p style={{ margin: 0 }}>{stripSenderPrefix(item.text, item.sender) || '[无文本]'}</p>
          </div>
        </div>

        {item.reply ? (
          <>
            <div className="hx-section-label">鲸鲸回复</div>
            <div className="hx-card">
              <div className="hx-preview">
                <p style={{ margin: 0 }}>{item.reply}</p>
              </div>
            </div>
          </>
        ) : null}
      </div>
    </div>
  );
}

export function LogsPage({
  data,
  onSelect,
}: {
  data: ControlData;
  onSelect: (it: InboxEntry) => void;
}) {
  const [mode, setMode] = useState<'inbox' | 'stream'>('inbox');
  const [filter, setFilter] = useState<LogFilter>('all');
  const [q, setQ] = useState('');
  const [stream, setStream] = useState<StreamLogItem[]>([]);
  const [streamLast, setStreamLast] = useState(0);
  const [lvInfo, setLvInfo] = useState(true);
  const [lvWarn, setLvWarn] = useState(true);
  const [lvErr, setLvErr] = useState(true);
  const items = data.wechat.inbox || [];
  const stats = data.wechat.logStats || {};
  const cmap = useMemo(() => contactsMap(data.contacts.items), [data.contacts.items]);

  useEffect(() => {
    const onLogs = (e: Event) => {
      const d = (e as CustomEvent<{ last: number; items: StreamLogItem[] }>).detail;
      if (!d) return;
      if (typeof d.last === 'number') setStreamLast(d.last);
      if (Array.isArray(d.items)) {
        setStream((prev) => {
          if (streamLast === 0 && prev.length === 0) return d.items.slice(-300);
          const seen = new Set(prev.map((x) => x.seq));
          const merged = [...prev, ...d.items.filter((x) => !seen.has(x.seq))];
          return merged.slice(-500);
        });
      }
    };
    window.addEventListener('jingjing-logs', onLogs);
    return () => window.removeEventListener('jingjing-logs', onLogs);
  }, [streamLast]);

  useEffect(() => {
    if (mode !== 'stream') return;
    window.Native?.logsPull?.(streamLast, lvInfo, lvWarn, lvErr);
    const t = setInterval(() => {
      window.Native?.logsPull?.(streamLast, lvInfo, lvWarn, lvErr);
    }, 1500);
    return () => clearInterval(t);
  }, [mode, streamLast, lvInfo, lvWarn, lvErr]);

  const counts = useMemo(() => {
    let replied = 0, failed = 0, skip = 0, preview = 0;
    for (const it of items) {
      if (it.state === 'replied') replied++;
      else if (it.state === 'failed') failed++;
      else if (it.state === 'preview') preview++;
      else if (it.state === 'skip') skip++;
    }
    return { all: items.length, replied, failed, skip, preview };
  }, [items]);

  const shown = useMemo(() => {
    const kw = q.trim().toLowerCase();
    return items.filter((it) => {
      if (filter !== 'all' && it.state !== filter) return false;
      if (!kw) return true;
      const who = displayTalker(it.t, cmap).toLowerCase();
      return who.includes(kw)
        || (it.t || '').toLowerCase().includes(kw)
        || (it.text || '').toLowerCase().includes(kw)
        || (it.reply || '').toLowerCase().includes(kw)
        || (it.reason || '').toLowerCase().includes(kw)
        || (it.errorDetail || '').toLowerCase().includes(kw);
    });
  }, [items, filter, q, cmap]);

  const streamShown = useMemo(() => {
    const kw = q.trim().toLowerCase();
    return stream
      .filter((it) => {
        if (it.lv === 'Info' && !lvInfo) return false;
        if (it.lv === 'Warn' && !lvWarn) return false;
        if (it.lv === 'Error' && !lvErr) return false;
        if (kw && !it.text.toLowerCase().includes(kw)) return false;
        return true;
      })
      .slice()
      .reverse();
  }, [stream, lvInfo, lvWarn, lvErr, q]);

  const clearAll = async () => {
    if (mode === 'stream') {
      const ok = await showConfirm('清空实时文本流水？（仅内存，不影响消息记录）', {
        title: '清空流水',
        danger: true,
        confirmLabel: '清空',
      });
      if (ok) {
        setStream([]);
        setStreamLast(0);
        window.Native?.clearStreamLogs?.();
      }
      return;
    }
    const ok = await showConfirm('清空最近记录列表？（累计 Token 统计默认保留）', {
      title: '清空日志',
      danger: true,
      confirmLabel: '仅清列表',
      cancelLabel: '取消',
    });
    if (ok) window.Native?.clearLogs?.(false);
  };

  return (
    <div className="hx-scroll">
      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', paddingTop: 6 }}>
        <div>
          <h1 className="hx-title" style={{ paddingTop: 6 }}>日志</h1>
          <p className="hx-subtitle" style={{ marginBottom: 10 }}>
            消息记录、Token 消耗与实时运行流水
          </p>
        </div>
        <div style={{ display: 'flex', gap: 8 }}>
          {mode === 'stream' && (
            <button
              type="button"
              className="hx-icon-btn hx-icon-quiet"
              aria-label="导出 txt"
              title="导出到 Download"
              onClick={() => window.Native?.exportLogsTxt?.()}
            >
              ↓
            </button>
          )}
          <button
            type="button"
            className="hx-icon-btn hx-icon-quiet"
            aria-label="刷新"
            onClick={() => mode === 'stream'
              ? window.Native?.logsPull?.(streamLast, lvInfo, lvWarn, lvErr)
              : window.Native?.getControlData?.()}
          >
            ↻
          </button>
          <button
            type="button"
            className="hx-icon-btn hx-icon-quiet"
            aria-label="清空"
            onClick={clearAll}
            disabled={mode === 'inbox' ? items.length === 0 : stream.length === 0}
          >
            ⌫
          </button>
        </div>
      </div>

      <Tabs
        items={[
          { id: 'inbox', label: `消息记录 (${counts.all})` },
          { id: 'stream', label: '实时流水' },
        ]}
        value={mode}
        onChange={setMode}
        stretch
      />

      {mode === 'inbox' ? (
        <>
          {/* Token 消耗卡 */}
          <div className="hx-card">
            <div className="hx-row" style={{ alignItems: 'flex-end' }}>
              <div>
                <div style={{ fontSize: 12, color: 'var(--hx-muted)' }}>
                  今日消耗 Token{stats.day ? ` (${stats.day})` : ''}
                </div>
                <div style={{ fontSize: 26, fontWeight: 700, letterSpacing: -0.5, marginTop: 2, color: 'var(--hx-accent)' }}>
                  {fmtNum(stats.todayTotal)}
                </div>
              </div>
              <div style={{ textAlign: 'right' }}>
                <div style={{ fontSize: 12, color: 'var(--hx-muted)' }}>
                  输入 {fmtNum(stats.todayPrompt)} · 输出 {fmtNum(stats.todayCompletion)}
                </div>
                <div style={{ fontSize: 11.5, color: 'var(--hx-muted)', marginTop: 3 }}>
                  累计 {fmtNum(stats.totalTotal)} tok · {fmtNum(stats.todayCalls)} 轮
                </div>
              </div>
            </div>
          </div>

          <input
            className="hx-search"
            placeholder="搜索会话、消息、报错或模型…"
            value={q}
            onChange={(e) => setQ(e.target.value)}
          />

          <Tabs
            items={[
              { id: 'all', label: `全部 ${counts.all}` },
              { id: 'replied', label: `成功 ${counts.replied}` },
              { id: 'failed', label: `失败 ${counts.failed}` },
              { id: 'skip', label: `跳过 ${counts.skip}` },
              ...(counts.preview > 0 ? [{ id: 'preview' as const, label: `仅预览 ${counts.preview}` }] : []),
            ]}
            value={filter}
            onChange={(id) => setFilter(id as LogFilter)}
          />

          <div className="hx-card">
            {shown.length === 0 ? (
              <div className="hx-empty">
                {items.length === 0 ? '还没有记录，白名单会话发条消息或开启主动发言后会记录在这里。' : '没有匹配的日志条目。'}
              </div>
            ) : (
              shown.map((it) => (
                <LogItemRow key={it.id} item={it} cmap={cmap} onSelect={onSelect} />
              ))
            )}
          </div>
        </>
      ) : (
        <>
          <input
            className="hx-search"
            placeholder="过滤流水关键词…"
            value={q}
            onChange={(e) => setQ(e.target.value)}
          />
          <div className="hx-tabs">
            <button type="button" className={`hx-tab${lvInfo ? ' active' : ''}`} onClick={() => setLvInfo((v) => !v)}>
              Info
            </button>
            <button type="button" className={`hx-tab${lvWarn ? ' active' : ''}`} onClick={() => setLvWarn((v) => !v)}>
              Warn
            </button>
            <button type="button" className={`hx-tab${lvErr ? ' active' : ''}`} onClick={() => setLvErr((v) => !v)}>
              Error
            </button>
            <span style={{ marginLeft: 'auto', fontSize: 12, color: 'var(--hx-muted)', alignSelf: 'center' }}>
              {streamShown.length} 条
            </span>
          </div>
          <div className="hx-card">
            {streamShown.length === 0 ? (
              <div className="hx-empty">暂无实时流水，收到或发出消息后会出现在这里。</div>
            ) : (
              streamShown.map((it) => (
                <div key={it.seq} className="hx-row" style={{ alignItems: 'flex-start' }}>
                  <span
                    className="hx-tag"
                    style={{
                      marginTop: 2,
                      color: it.lv === 'Error' ? 'var(--hx-danger)' : it.lv === 'Warn' ? '#D97706' : 'var(--hx-accent)',
                    }}
                  >
                    {it.t}
                  </span>
                  <div className="hx-row-sub" style={{ marginTop: 0, flex: 1, color: 'var(--hx-ink)', fontSize: 13 }}>
                    {it.text}
                  </div>
                </div>
              ))
            )}
          </div>
        </>
      )}
    </div>
  );
}
