import { useEffect, useMemo, useState } from 'react';
import type { ControlData } from '../lib/control-types';
import { parseAllowTokens, parseRules, talkerOf, displayTalker, contactsMap, modeLabel, saveConfig, type RuleEntry } from '../lib/control-utils';
import { showConfirm } from '../lib/confirm';
import { Tabs } from '../components/hyperos/Tabs';

const MODES = [
  { id: 'default', label: '跟随全局' },
  { id: 'auto', label: '自动发' },
  { id: 'preview', label: '仅预览' },
  { id: 'off', label: '静音' },
] as const;

export function SessionsPage({ data }: { data: ControlData }) {
  const native = window.Native;
  const w = data.wechat;
  const allowTokens = useMemo(() => parseAllowTokens(w.allow), [w.allow]);
  const rulesMap = useMemo(() => parseRules(w.chatRules), [w.chatRules]);
  const cmap = useMemo(() => contactsMap(data.contacts.items), [data.contacts.items]);

  const [search, setSearch] = useState('');
  const [tab, setTab] = useState<'all' | 'group' | 'friend' | 'selected'>('all');
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [editing, setEditing] = useState<string | null>(null);
  const [ruleMode, setRuleMode] = useState('default');
  const [rulePersona, setRulePersona] = useState('');

  useEffect(() => {
    const next = new Set<string>();
    for (const tok of allowTokens) {
      const u = talkerOf(tok);
      if (u) next.add(u);
    }
    setSelected(next);
  }, [w.allow]);

  useEffect(() => {
    native?.fetchContacts?.();
  }, []);

  const persistAllow = (next: Set<string>) => {
    const acct = data.contacts.account;
    const out: string[] = [];
    for (const c of data.contacts.items) {
      if (next.has(c.u)) out.push(acct ? `${acct}|${c.u}` : c.u);
    }
    for (const u of next) {
      if (!cmap.has(u)) {
        const prev = allowTokens.find((t) => talkerOf(t) === u);
        out.push(prev || (acct ? `${acct}|${u}` : u));
      }
    }
    saveConfig({ allow: out.join('\n') });
  };

  const toggle = (u: string) => {
    const next = new Set(selected);
    if (next.has(u)) next.delete(u);
    else next.add(u);
    setSelected(next);
    persistAllow(next);
  };

  const groupCount = data.contacts.items.filter((c) => c.g).length;
  const friendCount = data.contacts.items.length - groupCount;

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    return data.contacts.items.filter((c) => {
      if (tab === 'group' && !c.g) return false;
      if (tab === 'friend' && c.g) return false;
      if (tab === 'selected' && !selected.has(c.u)) return false;
      if (q && !c.n.toLowerCase().includes(q) && !c.u.toLowerCase().includes(q)) return false;
      return true;
    });
  }, [data.contacts.items, search, tab, selected]);

  const openRule = (u: string) => {
    const r: RuleEntry = rulesMap[u] || { mode: 'default', persona: '' };
    setEditing(u);
    setRuleMode(r.mode || 'default');
    setRulePersona(r.persona || '');
  };

  return (
    <div className="hx-scroll">
      <div style={{ display: 'flex', alignItems: 'flex-end', justifyContent: 'space-between', gap: 8 }}>
        <div>
          <h1 className="hx-title">会话</h1>
          <p className="hx-subtitle">已选 {selected.size} 项 · 勾选立即生效</p>
        </div>
        <button type="button" className="hx-pill" onClick={() => native?.fetchContacts?.()}>刷新</button>
      </div>

      <input
        className="hx-search"
        type="search"
        placeholder="搜索群名、好友备注、昵称或 wxid"
        value={search}
        onChange={(e) => setSearch(e.target.value)}
      />

      <Tabs
        items={[
          { id: 'all', label: `全部 ${data.contacts.items.length}` },
          { id: 'group', label: `群 ${groupCount}` },
          { id: 'friend', label: `友 ${friendCount}` },
          { id: 'selected', label: `已选 ${selected.size}` },
        ]}
        value={tab}
        onChange={setTab}
      />

      <div className="hx-card">
        {filtered.length === 0 ? (
          <div className="hx-empty">
            {data.contacts.items.length === 0 ? '暂无联系人，请确认微信已打开并点右上角「刷新」' : '没有匹配的群聊或好友'}
          </div>
        ) : (
          filtered.map((c) => {
            const r = rulesMap[c.u];
            return (
              <div key={c.u} className="hx-row">
                <label style={{ display: 'flex', alignItems: 'center', paddingRight: 8 }}>
                  <input className="hx-switch" type="checkbox" checked={selected.has(c.u)} onChange={() => toggle(c.u)} />
                </label>
                <button type="button" className="hx-row-btn" style={{ flex: 1, minWidth: 0, background: 'transparent', border: 0, textAlign: 'left', color: 'inherit', padding: 0 }} onClick={() => openRule(c.u)}>
                  <div className="hx-row-title">
                    <span className="hx-tag">{c.g ? '群' : '友'}</span>
                    {c.n || c.u}
                  </div>
                  <div className="hx-row-sub">
                    {modeLabel(r?.mode || 'default')} · {r?.persona ? '已设专属人设' : '沿用全局人设'}
                    {c.r ? ' · 最近会话' : ''}
                  </div>
                </button>
                <button type="button" className="hx-row-btn" style={{ background: 'transparent', border: 0, padding: 0 }} onClick={() => openRule(c.u)}>
                  <span className="hx-chev">›</span>
                </button>
              </div>
            );
          })
        )}
      </div>

      {editing && (
        <div className="hx-mask" onClick={() => setEditing(null)}>
          <div className="hx-sheet" onClick={(e) => e.stopPropagation()}>
            <div className="hx-sheet-handle" />
            <h3>{displayTalker(editing, cmap)}</h3>
            <div className="hx-section-label" style={{ paddingTop: 0 }}>发送模式</div>
            <div className="hx-mode-grid">
              {MODES.map((m) => (
                <button key={m.id} type="button" className={ruleMode === m.id ? 'active' : ''} onClick={() => setRuleMode(m.id)}>
                  {m.label}
                </button>
              ))}
            </div>
            <div className="hx-section-label">专属人设</div>
            <div className="hx-sheet-pad">
              <textarea
                className="hx-textarea"
                rows={5}
                placeholder="留空则沿用全局角色提示词"
                value={rulePersona}
                onChange={(e) => setRulePersona(e.target.value)}
              />
            </div>
            <div className="hx-sheet-pad" style={{ display: 'flex', gap: 8, marginTop: 8 }}>
              <button
                type="button"
                className="hx-pill"
                onClick={async () => {
                  const ok = await showConfirm('恢复为跟随全局模式，并清空专属人设？', { title: '恢复默认', confirmLabel: '恢复', danger: false });
                  if (!ok) return;
                  native?.saveChatRule?.(editing, 'default', '');
                  setEditing(null);
                }}
              >
                恢复默认
              </button>
              <button
                type="button"
                className="hx-primary"
                style={{ flex: 1 }}
                onClick={() => {
                  native?.saveChatRule?.(editing, ruleMode, rulePersona);
                  setEditing(null);
                }}
              >
                保存会话规则
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
