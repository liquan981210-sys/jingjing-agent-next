import { useEffect, useMemo, useRef, useState } from 'react';
import type { ControlData, InboxEntry } from './lib/control-types';
import { HomePage } from './pages/HomePage';
import { SessionsPage } from './pages/SessionsPage';
import { LogsPage, LogDetailView } from './pages/LogsPage';
import { LibraryPage } from './pages/LibraryPage';
import { SettingsHub, type SettingsSub } from './pages/SettingsHub';
import { contactsMap, displayTalker } from './lib/control-utils';
import { ConfirmHost } from './components/hyperos/ConfirmHost';
import { UiIcon } from './components/hyperos/UiIcon';
import { showConfirm } from './lib/confirm';
import './jingjing.css';
import './styles/hyperos.css';
import './styles/cue-refresh.css';

type NativeApi = {
  ready?(): void;
  getControlData?(): void;
  saveWechatConfig?(j: string): void;
  saveChatRule?(t: string, m: string, p: string): void;
  saveSkills?(j: string): void;
  fetchContacts?(): void;
  kbAdd?(q: string, a: string): void;
  kbDelete?(id: number): void;
  pickKnowledgeDocument?(): void;
  syncToken?(): void;
  exportBackup?(): void;
  importBackup?(r: boolean): void;
  pickMediaImage?(tag: string): void;
  deleteMediaImage?(id: string): void;
  testSendMediaImage?(id: string, talker: string): void;
  sendEmoji?(md5: string, talker: string): void;
  request(id: string, session: string, text: string): void;
  sendWechat?(id: string, talker: string, text: string): void;
  cancel(id: string): void;
  openSettings(): void;
  pickFile(): void;
  clearSession(id: string, session: string): void;
  clearLogs?(resetStats: boolean): void;
  logsPull?(after: number, info: boolean, warn: boolean, error: boolean): void;
  exportLogsTxt?(): void;
  clearStreamLogs?(): void;
  linuxOp?(op: string): void;
  setToolEnabled?(name: string, on: boolean): void;
  setSkillShell?(enabled: boolean, rootfs: string): void;
};

declare global {
  interface Window {
    Native?: NativeApi;
    __nativeResult?: (r: { id: string; text: string; error?: string | null }) => void;
    __nativeAttachment?: (a: { text: string; error?: string | null }) => void;
    __nativeControl?: (c: ControlData) => void;
    __nativeLogs?: (l: { last: number; items: unknown[] }) => void;
    __nativeLinux?: (d: { msg: string } | string) => void;
    __nativeToast?: (t: { text: string; error?: boolean }) => void;
    __nativeBack?: () => boolean;
    __nativeShare?: (r: { text: string }) => void;
    __nativeEmoji?: (r: { id?: string; op?: string; ok?: boolean; data?: unknown; error?: string }) => void;
  }
}

const emptyControl: ControlData = {
  wechat: {
    enabled: false, autoSend: false, image: true, allow: '', trigger: '/鲸鲸', selfNames: '', admin: '',
    cooldown: 3, quota: 30, blockWords: '', connected: false, wxver: '', detectedNick: '', state: '',
    lastChat: '', preview: '', previewSession: '', inbox: [], chatRules: '{}',
  },
  contacts: { account: '', updatedAt: 0, items: [] },
  kb: [], media: [], emoji: [], memoCount: 0,
  model: { ready: false, model: '', endpoint: '', hasBackup: false, backupModel: '', hasToken: false, appVersion: '' },
};

let lastControl: ControlData = emptyControl;
window.__nativeControl = (c) => {
  // 增量 inboxDelta 与全量 inbox 合并，防止每 15s 推 150 条卡死 WebView 桥
  const w = c?.wechat;
  if (w) {
    const prev = lastControl.wechat.inbox || [];
    if (Array.isArray(w.inboxDelta)) {
      if (w.inboxReset) {
        w.inbox = w.inboxDelta.slice(0, 150);
      } else if (w.inboxDelta.length > 0) {
        const deltaMap = new Map(w.inboxDelta.map((x) => [x.id, x]));
        const merged: InboxEntry[] = [];
        const seen = new Set<number>();
        for (const x of w.inboxDelta) {
          if (!seen.has(x.id)) { merged.push(x); seen.add(x.id); }
        }
        for (const x of prev) {
          if (!seen.has(x.id)) { merged.push(x); seen.add(x.id); }
          else if (deltaMap.has(x.id)) { /* already replaced by newer snapshot */ }
        }
        w.inbox = merged.slice(0, 150);
      } else {
        w.inbox = prev;
      }
    } else if (!Array.isArray(w.inbox)) {
      w.inbox = prev;
    }
  }
  lastControl = c;
  window.dispatchEvent(new Event('jingjing-control'));
};
window.__nativeToast = (t) => { window.dispatchEvent(new CustomEvent('jingjing-toast', { detail: t })); };
window.__nativeLogs = (l) => { window.dispatchEvent(new CustomEvent('jingjing-logs', { detail: l })); };
window.__nativeLinux = (d) => {
  const msg = typeof d === 'string' ? d : (d?.msg || '');
  window.dispatchEvent(new CustomEvent('jingjing-linux', { detail: msg }));
};

const pending = new Map<string, { resolve: (s: string) => void; reject: (e: Error) => void }>();
window.__nativeResult = (r) => {
  const entry = pending.get(r.id);
  if (!entry) return;
  pending.delete(r.id);
  if (r.error) entry.reject(new Error(r.error));
  else entry.resolve(r.text);
};
window.__nativeAttachment = (r) => {
  window.dispatchEvent(new CustomEvent('jingjing-attachment', { detail: r }));
};
window.__nativeShare = () => { window.dispatchEvent(new Event('jingjing-share')); };
window.__nativeEmoji = (r) => {
  window.dispatchEvent(new CustomEvent('jingjing-emoji', { detail: r }));
};

const STORAGE_CHATS = 'jingjing-trial-chats-v1';
const STORAGE_THEME = 'jingjing-theme-v1';
const newId = () => crypto.randomUUID();

type TrialMsg = { id: string; role: 'user' | 'assistant'; text: string; ts: number };
type TrialChat = { id: string; title: string; msgs: TrialMsg[]; updatedAt: number; boundTalker?: string };

function loadTrialChats(): TrialChat[] {
  try {
    const raw = localStorage.getItem(STORAGE_CHATS);
    if (!raw) return [{ id: 'jingjing-default', title: '鲸鲸', msgs: [], updatedAt: 0 }];
    const arr = JSON.parse(raw);
    if (Array.isArray(arr) && arr.length > 0) return arr.slice(0, 20);
  } catch {}
  return [{ id: 'jingjing-default', title: '鲸鲸', msgs: [], updatedAt: 0 }];
}

function TrialChatView({
  chat,
  inbox,
  cmap,
  onBack,
}: {
  chat: TrialChat;
  inbox: { id: number; t: string; sender?: string; ts: number; text: string; state: string }[];
  cmap: Map<string, any>;
  onBack: () => void;
}) {
  const [text, setText] = useState('');
  const [note, setNote] = useState('');
  const [sending, setSending] = useState(false);
  const [mine, setMine] = useState<{ id: string; text: string; ts: number; failed?: boolean }[]>([]);
  const listRef = useRef<HTMLDivElement>(null);
  const talker = chat.boundTalker || '';
  const live = (inbox || []).filter((it) => it.t === talker);
  useEffect(() => {
    listRef.current?.scrollTo({ top: listRef.current.scrollHeight });
  }, [live.length, mine.length]);
  const send = async () => {
    const body = text.trim();
    if (!body || sending || !talker) return;
    setText('');
    setNote('');
    const reqId = newId();
    setMine((prev) => [...prev, { id: reqId, text: body, ts: Date.now() }]);
    setSending(true);
    try {
      await new Promise<string>((resolve, reject) => {
        pending.set(reqId, { resolve, reject });
        try {
          window.Native?.sendWechat?.(reqId, talker, body);
        } catch {
          pending.delete(reqId);
          reject(new Error('本地连接不可用'));
        }
      });
    } catch (err) {
      setMine((prev) => prev.map((m) => (m.id === reqId ? { ...m, failed: true } : m)));
      setNote(err instanceof Error ? err.message : '发送失败');
    } finally {
      setSending(false);
    }
  };
  const timeline = [
    ...live.map((it) => ({ key: 'in' + it.id, out: false, ts: it.ts, sender: it.sender || '', text: it.text, failed: false })),
    ...mine.map((m) => ({ key: m.id, out: true, ts: m.ts, sender: '', text: m.text, failed: !!m.failed })),
  ].sort((a, b) => a.ts - b.ts);
  return (
    <div className="hx-shell jj-chat-view" style={{ background: 'var(--hx-bg)' }}>
      <div className="hx-toolbar jj-chat-toolbar" style={{ paddingBottom: 10 }}>
        <button type="button" className="hx-icon-btn" aria-label="返回" onClick={onBack}>
          <UiIcon name="chevron-left" size={19} />
        </button>
        <div style={{ flex: 1, minWidth: 0 }}>
          <div className="hx-row-title">{talker ? displayTalker(talker, cmap) : '未绑定会话'}</div>
          <div className="hx-row-sub" style={{ marginTop: 1 }}>
            {sending ? '发送中…' : (talker ? '用鲸鲸的微信发送 · 群消息只读同步' : '请先绑定一个会话')}
          </div>
        </div>
        <button type="button" className="hx-icon-btn" aria-label="清空本地已发记录" onClick={() => setMine([])}>
          <UiIcon name="trash" size={16} />
        </button>
      </div>
      <div ref={listRef} className="hx-scroll jj-chat-scroll" style={{ paddingBottom: 16 }}>
        {timeline.length === 0 ? (
          <div className="hx-empty jj-chat-empty" style={{ marginTop: 60 }}>
            <div style={{ fontSize: 18, fontWeight: 600, color: 'var(--hx-ink)', marginBottom: 6 }}>群聊窗口</div>
            <div>上方是微信里的真实消息；下面输入，会用鲸鲸的微信直接发出去。</div>
          </div>
        ) : timeline.map((m) => (
          <div key={m.key} className={`jj-message-row ${m.out ? 'user' : 'assistant'}`}>
            {!m.out && m.sender ? (
              <div className="hx-row-sub" style={{ padding: '0 8px 2px', fontSize: 11 }}>{displayTalker(m.sender, cmap)}</div>
            ) : null}
            <div className={`jj-chat-bubble ${m.out ? 'user' : 'assistant'}`} style={m.failed ? { opacity: 0.5 } : undefined}>
              {m.text}
            </div>
          </div>
        ))}
      </div>
      <div className="jj-composer-wrap" style={{ padding: '8px 12px calc(10px + env(safe-area-inset-bottom))', background: 'var(--hx-bg)' }}>
        <div className="hx-card jj-composer" style={{ marginBottom: 0, padding: '10px 12px' }}>
          <textarea
            className="hx-textarea"
            style={{ minHeight: 44, maxHeight: 120, background: 'transparent', padding: '2px 0' }}
            aria-label="发送到微信群"
            placeholder={talker ? '用鲸鲸的微信发到当前会话…' : '请先绑定会话'}
            value={text}
            maxLength={2000}
            rows={2}
            disabled={!talker}
            onChange={(e) => setText(e.target.value)}
          />
          <div style={{ display: 'flex', gap: 8, justifyContent: 'flex-end', marginTop: 6 }}>
            <button
              type="button"
              className="hx-pill"
              disabled={!talker || !text.trim() || sending}
              onClick={() => { void send(); }}
            >
              {sending ? '发送中' : '发送到微信'}
            </button>
          </div>
        </div>
        {note && <div className="hx-row-sub" style={{ padding: '4px 6px' }}>{note}</div>}
      </div>
    </div>
  );
}

type Tab = 'home' | 'sessions' | 'logs' | 'library' | 'settings';
type Overlay = 'none' | 'chat-list' | 'chat';

function NavIcon({ d }: { d: string }) {
  return (
    <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <path d={d} />
    </svg>
  );
}

function BottomNav({ tab, onChange }: { tab: Tab; onChange: (t: Tab) => void }) {
  const items: { id: Tab; label: string; d: string }[] = [
    { id: 'home', label: '首页', d: 'M4 10.5 12 4l8 6.5V20a1 1 0 0 1-1 1h-5v-6H10v6H5a1 1 0 0 1-1-1z' },
    { id: 'sessions', label: '会话', d: 'M5 6h14v9H8l-3 3z' },
    { id: 'logs', label: '日志', d: 'M6 4h9l4 4v12a1 1 0 0 1-1 1H6a1 1 0 0 1-1-1V5a1 1 0 0 1 1-1zm3 7h6m-6 4h6m-6 4h4' },
    { id: 'library', label: '资料', d: 'M4 7h7l2 2h7v11H4z' },
    { id: 'settings', label: '设置', d: 'M12 15.5a3.5 3.5 0 1 0 0-7 3.5 3.5 0 0 0 0 7zM4.5 12h2M17.5 12h2M7.2 7.2l1.4 1.4M15.4 15.4l1.4 1.4M7.2 16.8l1.4-1.4M15.4 8.6l1.4-1.4' },
  ];
  return (
    <nav className="hx-nav" aria-label="主导航">
      {items.map((it) => (
        <button key={it.id} type="button" className={tab === it.id ? 'active' : ''} onClick={() => onChange(it.id)}>
          <NavIcon d={it.d} />
          {it.label}
        </button>
      ))}
    </nav>
  );
}

export default function App() {
  const [tab, setTab] = useState<Tab>('home');
  const [overlay, setOverlay] = useState<Overlay>('none');
  const [settingsSub, setSettingsSub] = useState<SettingsSub>('hub');
  const [selectedLog, setSelectedLog] = useState<InboxEntry | null>(null);
  const [ctrlData, setCtrlData] = useState<ControlData>(lastControl);
  const [ctrlToast, setCtrlToast] = useState<{ text: string; error?: boolean } | null>(null);
  const [chats, setChats] = useState<TrialChat[]>(loadTrialChats);
  const [picking, setPicking] = useState(false);
  const [activeChatId, setActiveChatId] = useState<string>(() => loadTrialChats()[0]?.id || 'jingjing-default');
  const [dark, setDark] = useState<boolean>(() => {
    try {
      const saved = localStorage.getItem(STORAGE_THEME);
      if (saved === 'dark') return true;
      if (saved === 'light') return false;
    } catch {}
    return matchMedia('(prefers-color-scheme: dark)').matches;
  });

  useEffect(() => {
    const updateCtrl = () => setCtrlData({ ...lastControl });
    const onToast = (e: Event) => {
      const d = (e as CustomEvent<{ text: string; error?: boolean }>).detail;
      setCtrlToast(d);
    };
    window.addEventListener('jingjing-control', updateCtrl);
    window.addEventListener('jingjing-toast', onToast);
    window.Native?.ready?.();
    window.Native?.getControlData?.();
    return () => {
      window.removeEventListener('jingjing-control', updateCtrl);
      window.removeEventListener('jingjing-toast', onToast);
    };
  }, []);

  useEffect(() => {
    if (!ctrlToast) return;
    const t = setTimeout(() => setCtrlToast(null), 3200);
    return () => clearTimeout(t);
  }, [ctrlToast]);

  useEffect(() => {
    window.__nativeBack = () => {
      if (overlay === 'chat') { setOverlay('chat-list'); return true; }
      if (overlay === 'chat-list') { setOverlay('none'); return true; }
      if (selectedLog) { setSelectedLog(null); return true; }
      if (tab === 'settings' && settingsSub !== 'hub') { setSettingsSub('hub'); return true; }
      return false;
    };
    return () => { delete window.__nativeBack; };
  }, [overlay, selectedLog, tab, settingsSub]);

  useEffect(() => {
    try { localStorage.setItem(STORAGE_CHATS, JSON.stringify(chats.slice(0, 20))); } catch {}
  }, [chats]);

  const toggleTheme = () => {
    setDark((v) => {
      const next = !v;
      try { localStorage.setItem(STORAGE_THEME, next ? 'dark' : 'light'); } catch {}
      return next;
    });
  };

  const cmap = useMemo(() => contactsMap(ctrlData.contacts.items), [ctrlData.contacts.items]);
  const activeChat = chats.find((c) => c.id === activeChatId) || chats[0];

  const goTab = (next: Tab) => {
    setOverlay('none');
    setSelectedLog(null);
    if (next !== 'settings') setSettingsSub('hub');
    window.Native?.getControlData?.();
    setTab(next);
  };

  const openModel = () => window.Native?.openSettings();

  const allowSessions = ((ctrlData && ctrlData.wechat && ctrlData.wechat.allow) || '')
    .split('\n')
    .map((line) => {
      const t = line.trim();
      if (!t) return null;
      const bar = t.indexOf('|');
      const tk = bar >= 0 ? t.slice(bar + 1) : t;
      return tk ? { talker: tk, label: displayTalker(tk, cmap) } : null;
    })
    .filter(Boolean) as { talker: string; label: string }[];

  return (
    <div className={`hx-app${dark ? ' dark' : ''}`} data-screen={overlay === 'chat' ? 'chat' : tab}>
      {ctrlToast && (
        <div className={'hx-toast' + (ctrlToast.error ? ' err' : '')} onClick={() => setCtrlToast(null)}>{ctrlToast.text}</div>
      )}
      {overlay === 'chat' && activeChat ? (
        <TrialChatView
          chat={activeChat}
          inbox={(ctrlData.wechat.inbox || []) as any}
          cmap={cmap as any}
          onBack={() => setOverlay('chat-list')}
        />
      ) : overlay === 'chat-list' ? (
        <div className="hx-shell">
          <div className="hx-toolbar">
            <button type="button" className="hx-icon-btn" aria-label="返回首页" onClick={() => setOverlay('none')}>‹</button>
            <h1 className="hx-title" style={{ fontSize: 20, padding: 0, flex: 1 }}>本机试聊</h1>
            <button
              type="button"
              className="hx-pill"
              onClick={async () => {
                if (chats.length >= 20) {
                  await showConfirm('最多保留 20 个会话。', { title: '已达上限', confirmLabel: '知道了', cancelLabel: '关闭' });
                  return;
                }
                setPicking(true);
              }}
            >
              新建
            </button>
          </div>
          <div className="hx-scroll">
            {picking && (
              <div className="hx-card">
                <div className="hx-section-label" style={{ padding: '8px 12px 2px' }}>选择要同步的会话</div>
                {allowSessions.length === 0 && (
                  <div className="hx-empty">白名单里还没有会话，请先在设置里加白名单。</div>
                )}
                {allowSessions.map((it) => (
                  <button
                    key={it.talker}
                    type="button"
                    className="hx-row hx-row-btn"
                    onClick={() => {
                      const nc: TrialChat = { id: newId(), title: it.label, msgs: [], updatedAt: Date.now(), boundTalker: it.talker };
                      setChats((prev) => [nc, ...prev]);
                      setActiveChatId(nc.id);
                      setPicking(false);
                      setOverlay('chat');
                    }}
                  >
                    <span>
                      <div className="hx-row-title">{it.label}</div>
                      <div className="hx-row-sub">{it.talker.endsWith('@chatroom') ? '群聊' : '私聊'}</div>
                    </span>
                    <span className="hx-chev">›</span>
                  </button>
                ))}
                <button type="button" className="hx-row hx-row-btn" onClick={() => setPicking(false)}>
                  <span><div className="hx-row-title">取消</div></span>
                </button>
              </div>
            )}
            <div className="hx-card" style={{ display: picking ? 'none' : undefined }}>
              {chats.map((c) => (
                <button
                  key={c.id}
                  type="button"
                  className="hx-row hx-row-btn"
                  onClick={() => { setActiveChatId(c.id); setOverlay('chat'); }}
                >
                  <span>
                    <div className="hx-row-title">
                      {c.boundTalker ? displayTalker(c.boundTalker, cmap) : c.title}
                    </div>
                    <div className="hx-row-sub">
                      {c.boundTalker
                        ? (c.msgs.length > 0
                            ? c.msgs[c.msgs.length - 1].text.slice(0, 34)
                            : '已绑定 · 点开开始聊')
                        : (c.msgs.length > 0
                            ? c.msgs[c.msgs.length - 1].text.slice(0, 40)
                            : '点开会话开始聊天')}
                    </div>
                  </span>
                  <span className="hx-chev">›</span>
                </button>
              ))}
            </div>
          </div>
        </div>
      ) : selectedLog ? (
        <LogDetailView item={selectedLog} cmap={cmap} onBack={() => setSelectedLog(null)} />
      ) : (
        <div className="hx-shell">
          {tab === 'home' && (
            <HomePage
              data={ctrlData}
              onOpenChat={() => setOverlay('chat-list')}
              onOpenSessions={() => goTab('sessions')}
              onOpenLogs={() => goTab('logs')}
              onSelectLog={(it) => setSelectedLog(it)}
              onOpenSettings={() => goTab('settings')}
              onOpenModel={openModel}
            />
          )}
          {tab === 'sessions' && <SessionsPage data={ctrlData} />}
          {tab === 'logs' && <LogsPage data={ctrlData} onSelect={(it) => setSelectedLog(it)} />}
          {tab === 'library' && <LibraryPage data={ctrlData} />}
          {tab === 'settings' && (
            <SettingsHub
              data={ctrlData}
              sub={settingsSub}
              dark={dark}
              onSub={setSettingsSub}
              onToggleTheme={toggleTheme}
              onOpenModel={openModel}
            />
          )}
          {settingsSub === 'hub' || tab !== 'settings' ? <BottomNav tab={tab} onChange={goTab} /> : null}
        </div>
      )}
      <ConfirmHost />
    </div>
  );
}
