import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import type { FormEvent, MutableRefObject } from 'react';
import { UiIcon } from './components/hyperos/UiIcon';
import { showConfirm } from './lib/confirm';
import './emoji-library.css';

type Contact = { u: string; n: string; g: boolean };
type View = 'favorites' | 'catalog' | 'inbox' | 'albums' | 'settings';
type Filter = 'all' | 'untagged' | 'tagged' | 'pending' | 'failed' | 'wechat' | 'chat';
type Stamp = number | string;
type EmojiItem = {
  md5: string; name: string; source: string; sources: string[]; tags: string; desc: string;
  status: string; manual: boolean; bytes: number; added: Stamp; error: string;
  hasImage: boolean; favorite: boolean;
};
type Album = { id: number; name: string; count: number; created: Stamp };
type Job = { state: string; done: number; total: number; failed: number; pending: number; error: string };
type Settings = {
  autoOn: boolean; receive: boolean; send: boolean; dedupe: boolean; scopes: string[];
  observe: boolean; aiConsent: boolean; tagAuto: boolean;
  sendChance: number; sendFallback: boolean; sendDebug: boolean;
};
type Capability = { connected: boolean; compatible: boolean; account: string; wxver: string; note: string };
type PageData = {
  items: EmojiItem[]; total: number;
  stats: { total: number; tagged: number; pending: number; failed: number; untagged: number };
  albums: Album[]; job: Job; settings: Settings; capability: Capability;
};
type DetailData = { item: EmojiItem; albumIds: number[]; albums: Album[] };
type Notice = { text: string; kind: 'success' | 'info' | 'error' };
type Request = (op: string, payload?: Record<string, unknown>, signal?: AbortSignal) => Promise<unknown>;
type Pending = {
  op: string; resolve: (data: unknown) => void; reject: (error: Error) => void;
  timer: number; signal?: AbortSignal; abort?: () => void;
};

const PAGE_SIZE = 30;
const EMPTY_SETTINGS: Settings = {
  autoOn: false, receive: true, send: false, dedupe: true, scopes: [],
  observe: false, aiConsent: false, tagAuto: false,
  sendChance: 40, sendFallback: true, sendDebug: false,
};
const FILTERS: { id: Filter; label: string }[] = [
  { id: 'untagged', label: '无描述' }, { id: 'all', label: '全部' },
  { id: 'tagged', label: '已打标' }, { id: 'pending', label: '待处理' },
  { id: 'failed', label: '失败' }, { id: 'wechat', label: '微信来源' }, { id: 'chat', label: '聊天来源' },
];
const VIEWS: { id: View; label: string }[] = [
  { id: 'favorites', label: '收藏库' }, { id: 'catalog', label: '微信可访问' },
  { id: 'inbox', label: '聊天候选' }, { id: 'albums', label: '专辑' }, { id: 'settings', label: '设置' },
];
let requestSequence = 0;

function record(value: unknown): Record<string, unknown> {
  return value && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : {};
}
function text(value: unknown, fallback = ''): string { return typeof value === 'string' ? value : fallback; }
function count(value: unknown): number { return typeof value === 'number' && Number.isFinite(value) ? Math.max(0, Math.floor(value)) : 0; }
function stamp(value: unknown): Stamp { return typeof value === 'number' || typeof value === 'string' ? value : ''; }
function strings(value: unknown): string[] {
  return Array.isArray(value) ? [...new Set(value.filter((v): v is string => typeof v === 'string' && !!v))] : [];
}
function ids(value: unknown): number[] {
  return Array.isArray(value) ? [...new Set(value.filter((v): v is number => typeof v === 'number' && Number.isSafeInteger(v) && v > 0))] : [];
}
function toItem(value: unknown): EmojiItem {
  const v = record(value);
  if (!text(v.md5)) throw new Error('原生表情数据缺少 MD5，请刷新后重试。');
  return {
    md5: text(v.md5), name: text(v.name), source: text(v.source), sources: strings(v.sources),
    tags: text(v.tags), desc: text(v.desc), status: text(v.status, 'untagged').toLowerCase(),
    manual: v.manual === true, bytes: count(v.bytes), added: stamp(v.added), error: text(v.error),
    hasImage: v.hasImage === true, favorite: v.favorite === true,
  };
}
function toAlbums(value: unknown): Album[] {
  if (!Array.isArray(value)) return [];
  return value.map(record).filter(v => typeof v.id === 'number' && Number.isSafeInteger(v.id) && v.id > 0)
    .map(v => ({ id: v.id as number, name: text(v.name, '未命名专辑'), count: count(v.count), created: stamp(v.created) }));
}
function toSettings(value: unknown): Settings {
  const v = record(value);
  return {
    autoOn: v.autoOn === true, receive: v.receive !== false, send: v.send === true, dedupe: v.dedupe !== false,
    scopes: strings(v.scopes), observe: v.observe === true, aiConsent: v.aiConsent === true,
    tagAuto: v.tagAuto === true && v.aiConsent === true,
    sendChance: Math.max(0, Math.min(100, Number(v.sendChance ?? 40))),
    sendFallback: v.sendFallback !== false,
    sendDebug: v.sendDebug === true,
  };
}
function toJob(value: unknown): Job {
  const v = record(value);
  return { state: text(v.state, 'idle').toLowerCase(), done: count(v.done), total: count(v.total), failed: count(v.failed), pending: count(v.pending), error: text(v.error) };
}
function toPage(value: unknown): PageData {
  const v = record(value);
  if (!Array.isArray(v.items) || !v.settings || !v.capability) throw new Error('原生表情分页响应不完整，请确认模块与界面版本一致。');
  const s = record(v.stats);
  const c = record(v.capability);
  return {
    // Deliberately keep a single page; no append/infinite-scroll cache.
    items: v.items.slice(0, PAGE_SIZE).map(toItem), total: count(v.total),
    stats: { total: count(s.total), tagged: count(s.tagged), pending: count(s.pending), failed: count(s.failed), untagged: count(s.untagged) },
    albums: toAlbums(v.albums), job: toJob(v.job), settings: toSettings(v.settings),
    capability: { connected: c.connected === true, compatible: c.compatible === true, account: text(c.account), wxver: text(c.wxver), note: text(c.note) },
  };
}
function toDetail(value: unknown): DetailData {
  const v = record(value);
  return { item: toItem(v.item), albumIds: ids(v.albumIds), albums: toAlbums(v.albums) };
}
function isRunning(job?: Job): boolean {
  return !!job && ['running', 'queued', 'starting', 'resuming', 'pausing', 'cancelling', 'active', 'working'].includes(job.state);
}
function isPaused(job?: Job): boolean { return job?.state === 'paused' || job?.state === 'pause'; }
function jobLabel(state: string): string {
  const labels: Record<string, string> = { idle: '未运行', running: '运行中', queued: '排队中', starting: '启动中', resuming: '恢复中', paused: '已暂停', pause: '已暂停', pausing: '暂停中', cancelling: '取消中', cancelled: '已取消', canceled: '已取消', done: '已完成', completed: '已完成', finished: '已完成', failed: '任务失败', error: '任务异常', active: '运行中', working: '运行中' };
  return labels[state] || state || '未运行';
}
function statusLabel(item: EmojiItem): string {
  if (item.manual) return '人工确认';
  const labels: Record<string, string> = { tagged: '已打标', done: '已打标', success: '已打标', pending: '待处理', queued: '待处理', running: '打标中', failed: '失败', error: '失败', untagged: '无描述', skipped: '已跳过' };
  return labels[item.status] || item.status || '无描述';
}
function sourceLabel(source: string): string {
  const labels: Record<string, string> = { wechat: '微信', wx: '微信', favorite: '微信收藏', chat: '聊天', receive: '收到', recv: '收到', received: '收到', send: '发出', sent: '发出', import: '手动导入', manual: '手动导入', local: '本地', auto: '自动收藏', observe: '聊天候选' };
  return labels[source] || source;
}
function sourcesOf(item: EmojiItem): string {
  return [...new Set([item.source, ...item.sources].filter(Boolean))].map(sourceLabel).join(' · ') || '来源未记录';
}
function tagsOf(tags: string): string[] {
  try {
    const value: unknown = JSON.parse(tags);
    if (Array.isArray(value)) return strings(value);
  } catch { /* Plain comma-separated manual tags are normal. */ }
  return tags.split(/[,，;；\n]+/).map(v => v.trim()).filter(Boolean);
}
function timeLabel(value: Stamp): string {
  if (value === '' || value === 0) return '未记录';
  const n = typeof value === 'number' ? value : /^\d+$/.test(value) ? Number(value) : NaN;
  const date = Number.isFinite(n) ? new Date(n < 100_000_000_000 ? n * 1000 : n) : new Date(value);
  return Number.isNaN(date.getTime()) ? '未记录' : date.toLocaleString('zh-CN', { hour12: false });
}
function bytesLabel(bytes: number): string { return bytes ? bytes >= 1024 * 1024 ? `${(bytes / 1024 / 1024).toFixed(1)} MB` : `${Math.max(1, Math.round(bytes / 1024))} KB` : '大小未知'; }
function errorText(error: unknown): string {
  const raw = error instanceof Error ? error.message : typeof error === 'string' ? error : '操作未完成，请刷新核实后重试。';
  if (/^(no[_ -]?model|model[_ -]?(not[_ -]?configured|missing|unavailable)|no[_ -]?api[_ -]?key)$/i.test(raw)) return '尚未配置可用模型。请打开模型设置，配置支持图片的模型与凭据后重试。';
  if (/^(no[_ -]?image|image[_ -]?(missing|unavailable|not[_ -]?found))$/i.test(raw)) return '没有可用的本地表情图片。请先导入图片或刷新微信可访问目录后重试。';
  if (/^(incompatible|unsupported[_ -]?(wechat|version)|wechat[_ -]?incompatible)$/i.test(raw)) return '当前微信版本不兼容，无法读取对应图片或观察新表情；仍可管理本地收藏。';
  if (/^(no[_ -]?consent|ai[_ -]?consent[_ -]?required)$/i.test(raw)) return '尚未允许 AI 识别缩略图，请先到表情库设置阅读隐私说明并授权。';
  return raw;
}
function isAbort(error: unknown): boolean { return error instanceof Error && error.name === 'AbortError'; }
function messageOf(data: unknown, fallback: string): string {
  const value = record(data);
  if (value.cancelled === true || value.canceled === true || value.status === 'cancelled' || value.status === 'canceled') return '已取消本次操作。';
  return text(value.message) || (typeof data === 'string' ? data : fallback);
}
function sameIds(a: number[], b: number[]): boolean { return a.length === b.length && a.every(id => b.includes(id)); }
function useAlive(): MutableRefObject<boolean> {
  const alive = useRef(true);
  useEffect(() => { alive.current = true; return () => { alive.current = false; }; }, []);
  return alive;
}

/** Only consumes the App-forwarded event; never replaces __nativeEmoji. */
function useEmojiBridge(): Request {
  const pending = useRef(new Map<string, Pending>());
  const active = useRef(false);
  useEffect(() => {
    active.current = true;
    const remove = (id: string): Pending | undefined => {
      const entry = pending.current.get(id);
      if (!entry) return undefined;
      pending.current.delete(id);
      window.clearTimeout(entry.timer);
      if (entry.abort) entry.signal?.removeEventListener('abort', entry.abort);
      return entry;
    };
    const receive = (event: Event) => {
      let detail: unknown = (event as CustomEvent<unknown>).detail;
      if (typeof detail === 'string') { try { detail = JSON.parse(detail); } catch { return; } }
      const response = record(detail);
      const id = text(response.id);
      const found = pending.current.get(id);
      if (!found || response.op !== found.op) return;
      const entry = remove(id);
      if (!entry) return;
      if (response.ok !== true) entry.reject(new Error(errorText(text(response.error, '原生表情操作失败，请刷新后重试。'))));
      else entry.resolve(response.data ?? response);
    };
    window.addEventListener('jingjing-emoji', receive);
    return () => {
      active.current = false;
      window.removeEventListener('jingjing-emoji', receive);
      for (const id of [...pending.current.keys()]) remove(id)?.reject(new DOMException('表情面板已关闭', 'AbortError'));
    };
  }, []);
  return useCallback<Request>((op, payload = {}, signal) => new Promise((resolve, reject) => {
    if (!active.current || signal?.aborted) { reject(new DOMException('请求已取消', 'AbortError')); return; }
    const native = window.Native as any;
    if (typeof native?.emojiOp !== 'function') { reject(new Error('原生表情接口不可用，请在支持表情库的新版鲸鲸模块内打开。')); return; }
    const id = `emoji-${Date.now().toString(36)}-${(++requestSequence).toString(36)}`;
    const release = () => {
      const entry = pending.current.get(id);
      if (!entry) return;
      pending.current.delete(id);
      window.clearTimeout(entry.timer);
      if (entry.abort) entry.signal?.removeEventListener('abort', entry.abort);
    };
    const abort = () => { release(); reject(new DOMException('请求已取消', 'AbortError')); };
    // 导入要等用户在系统选图器里操作，30 秒不够；其余操作保持 30 秒。
    const budget = op === 'import' ? 300_000 : 30_000;
    const timer = window.setTimeout(() => {
      release();
      reject(new Error(op === 'import'
        ? '等待系统选图超时。若已选中图片，请刷新列表确认是否已入库。'
        : '请求超过 30 秒。原生操作可能仍在进行，请先刷新核实，不要重复提交。'));
    }, budget);
    pending.current.set(id, { op, resolve, reject, timer, signal, abort });
    signal?.addEventListener('abort', abort, { once: true });
    try { native.emojiOp(JSON.stringify({ id, op, ...payload })); }
    catch (error) { release(); reject(new Error(`无法调用原生表情接口：${errorText(error)}`)); }
  }), []);
}

function EmojiThumb({ item, size = 72, epoch, onError, onReady }: { item: EmojiItem; size?: 72 | 112; epoch: number; onError?: () => void; onReady?: () => void }) {
  const [failed, setFailed] = useState(false);
  useEffect(() => { setFailed(false); }, [item.md5, item.hasImage, epoch]);
  const safeMd5 = /^[a-fA-F0-9]{32}$/.test(item.md5);
  return (
    <span className={`jj-emoji-thumb${size === 112 ? ' large' : ''}`} style={{ width: size, height: size }}>
      {item.hasImage && safeMd5 && !failed ? (
        <img src={`https://appassets.androidplatform.net/emoji/thumb/${item.md5}.png`} alt={item.name || '表情缩略图'}
          width={size} height={size} loading="lazy" decoding="async" referrerPolicy="no-referrer"
          onLoad={onReady} onError={() => { setFailed(true); onError?.(); }} />
      ) : <span className="jj-emoji-placeholder" role="img" aria-label={failed ? '缩略图加载失败' : '暂无本地图片'}><UiIcon name="image" size={22} /><span>{failed ? '图片不可用' : '暂无图片'}</span></span>}
    </span>
  );
}

function NoticeBox({ notice, onClose }: { notice: Notice; onClose: () => void }) {
  return <div className={`jj-emoji-notice ${notice.kind}`} role={notice.kind === 'error' ? 'alert' : 'status'}>
    <span>{notice.text}</span><button type="button" aria-label="关闭提示" onClick={onClose}>×</button>
  </div>;
}

function TaskProgress({ job, busy, consent, onTask, onRefresh, onSettings }: {
  job: Job; busy: boolean; consent: boolean;
  onTask: (op: 'tag.pause' | 'tag.resume' | 'tag.cancel' | 'tag.start', retry?: boolean) => void;
  onRefresh: () => void; onSettings: () => void;
}) {
  const running = isRunning(job);
  const paused = isPaused(job);
  if (!running && !paused && job.state === 'idle' && !job.error && !job.failed && !job.total) return null;
  return <section className="jj-emoji-job" aria-label="AI 打标任务">
    <div className="jj-emoji-line"><span className="jj-emoji-section-title">AI 打标 · {jobLabel(job.state)}</span><span className="jj-emoji-muted">{running ? '每 2 秒更新' : '已停止轮询'}</span></div>
    <progress aria-label="AI 打标进度" max={Math.max(1, job.total)} value={Math.min(job.done, Math.max(1, job.total))} />
    <div className="jj-emoji-line jj-emoji-muted"><span>进度 {job.done} / {job.total}</span><span>失败 {job.failed} · 待处理 {job.pending}</span></div>
    {job.error && <p className="jj-emoji-error" role="alert">{errorText(job.error)}</p>}
    <div className="jj-emoji-actions">
      {running && <button type="button" className="jj-pill-btn" disabled={busy} onClick={() => onTask('tag.pause')}>暂停</button>}
      {paused && <button type="button" className="jj-pill-btn" disabled={busy} onClick={() => onTask('tag.resume')}>{consent ? '继续任务' : '授权后继续'}</button>}
      {(running || paused) && <button type="button" className="jj-pill-btn jj-emoji-danger" disabled={busy} onClick={() => onTask('tag.cancel')}>取消任务</button>}
      {job.failed > 0 && !running && !paused && <button type="button" className="jj-pill-btn" disabled={busy} onClick={() => onTask('tag.start', true)}>{consent ? '重试失败项' : '授权后重试'}</button>}
      <button type="button" className="jj-pill-btn" onClick={onRefresh}>刷新进度</button>
      {job.error && <button type="button" className="jj-emoji-text-btn" onClick={onSettings}>检查模型配置</button>}
    </div>
    <p className="jj-emoji-help">人工确认的标签与描述不会被覆盖。无图、模型未配置或模型不支持图片时，请根据失败原因处理后重试。</p>
  </section>;
}

function AlbumManager({ albums, busy, onOpen, onCreate, onRename, onDelete }: {
  albums: Album[]; busy: boolean; onOpen: (id: number) => void;
  onCreate: (name: string) => Promise<boolean>; onRename: (id: number, name: string) => Promise<boolean>;
  onDelete: (album: Album) => void;
}) {
  const [name, setName] = useState('');
  const [editing, setEditing] = useState<number | null>(null);
  const [rename, setRename] = useState('');
  async function create(event: FormEvent) {
    event.preventDefault();
    if (name.trim() && await onCreate(name.trim())) setName('');
  }
  async function saveRename(event: FormEvent, id: number) {
    event.preventDefault();
    if (rename.trim() && await onRename(id, rename.trim())) setEditing(null);
  }
  return <section className="jj-emoji-section" aria-label="表情专辑">
    <div><h4>我的专辑</h4><p className="jj-emoji-help">同一张收藏表情可归入多个专辑。在表情详情中勾选归属；删除专辑只移除关联，不删除收藏图。</p></div>
    <form className="jj-emoji-inline-form" onSubmit={create}>
      <input className="jj-input" aria-label="新专辑名称" placeholder="新专辑名称" maxLength={80} value={name} disabled={busy} onChange={event => setName(event.target.value)} />
      <button type="submit" className="jj-pill-btn" disabled={busy || !name.trim()}>创建专辑</button>
    </form>
    <div className="jj-emoji-albums">
      {albums.length === 0 && <div className="jj-empty">还没有专辑。创建后可在表情详情里多选归类。</div>}
      {albums.map(album => <article key={album.id} className="jj-emoji-album">
        {editing === album.id ? <form className="jj-emoji-inline-form" onSubmit={event => { void saveRename(event, album.id); }}>
          <input className="jj-input" aria-label={`重命名专辑 ${album.name}`} maxLength={80} autoFocus disabled={busy} value={rename} onChange={event => setRename(event.target.value)} />
          <button type="submit" className="jj-pill-btn" disabled={busy || !rename.trim()}>保存</button>
          <button type="button" className="jj-emoji-text-btn" disabled={busy} onClick={() => setEditing(null)}>取消</button>
        </form> : <>
          <button type="button" className="jj-emoji-album-open" onClick={() => onOpen(album.id)}><span className="jj-emoji-album-mark" aria-hidden="true">▤</span><span><strong>{album.name}</strong><small>{album.count} 张 · {timeLabel(album.created)}</small></span><UiIcon name="chevron-left" className="jj-emoji-chevron" size={16} /></button>
          <div className="jj-emoji-actions"><button type="button" className="jj-emoji-text-btn" disabled={busy} onClick={() => { setEditing(album.id); setRename(album.name); }}>重命名</button><button type="button" className="jj-emoji-text-btn jj-emoji-danger" disabled={busy} onClick={() => onDelete(album)}>删除专辑</button></div>
        </>}
      </article>)}
    </div>
  </section>;
}

function SettingsPane({ settings, ready, busy, contacts, account, capability, onChange, onImport, onCache, onModelSettings }: {
  settings: Settings; ready: boolean; busy: boolean; contacts: Contact[]; account: string; capability?: Capability;
  onChange: (patch: Partial<Settings>) => void; onImport: (name: string) => void; onCache: () => void; onModelSettings: () => void;
}) {
  const [search, setSearch] = useState('');
  const [importName, setImportName] = useState('');
  const [tab, setTab] = useState<'all' | 'group' | 'friend' | 'selected'>('all');
  const [contactPage, setContactPage] = useState(0);
  const selected = useMemo(() => new Set(settings.scopes), [settings.scopes]);
  const cached = useMemo(() => {
    const map = new Map<string, Contact>();
    for (const contact of contacts) if (contact.u) map.set(contact.u, contact);
    for (const user of settings.scopes) if (!map.has(user)) map.set(user, { u: user, n: '已选会话（缓存中无名称）', g: user.endsWith('@chatroom') });
    return [...map.values()];
  }, [contacts, settings.scopes]);
  const filtered = useMemo(() => {
    const query = search.trim().toLowerCase();
    return cached.filter(c => (tab !== 'group' || c.g) && (tab !== 'friend' || !c.g) && (tab !== 'selected' || selected.has(c.u)) && (!query || c.n.toLowerCase().includes(query) || c.u.toLowerCase().includes(query)));
  }, [cached, search, tab, selected]);
  const pages = Math.max(1, Math.ceil(filtered.length / PAGE_SIZE));
  const currentPage = Math.min(contactPage, pages - 1);
  const visibleContacts = filtered.slice(currentPage * PAGE_SIZE, (currentPage + 1) * PAGE_SIZE);
  const mismatch = !!account && !!capability?.account && account !== capability.account;
  const canObserve = ready && !!capability?.connected && !!capability.compatible && !mismatch && selected.size > 0 && (settings.receive || settings.send);
  const disabled = busy || !ready;
  function selectContact(user: string) {
    const next = new Set(settings.scopes);
    if (next.has(user)) next.delete(user); else next.add(user);
    onChange({ scopes: [...next] });
  }
  return <div className="jj-emoji-settings">
    {!ready && <p className="jj-emoji-error" role="status">正在读取设置。读取成功前不会用默认值覆盖已保存配置。</p>}
    <section className="jj-emoji-section">
      <div><span className="jj-kicker">NEW EMOJI ONLY</span><h4>自动收藏与候选观察</h4><p className="jj-emoji-help">默认关闭自动收藏。只观察启用后、所选会话中出现的新表情，不扫描聊天历史，不自动读取通讯录。所有更改立即保存并推送，关闭无需另点保存。</p></div>
      <div className="jj-group">
        <label className="jj-row"><span><span className="jj-row-title">自动加入收藏库</span><span className="jj-row-sub jj-emoji-block">只对下方显式选中的会话与方向生效</span></span><input type="checkbox" className="jj-switch" checked={settings.autoOn} disabled={disabled || (!settings.autoOn && !canObserve)} onChange={event => onChange({ autoOn: event.target.checked })} /></label>
        <label className="jj-row"><span><span className="jj-row-title">观察到聊天候选箱</span><span className="jj-row-sub jj-emoji-block">保留新表情候选，供手动挑选收藏；不会因此自动收藏</span></span><input type="checkbox" className="jj-switch" checked={settings.observe} disabled={disabled || (!settings.observe && !canObserve)} onChange={event => onChange({ observe: event.target.checked })} /></label>
        <label className="jj-row"><span><span className="jj-row-title">MD5 去重</span><span className="jj-row-sub jj-emoji-block">相同表情合并来源，保留人工标签</span></span><input type="checkbox" className="jj-switch" checked={settings.dedupe} disabled={disabled} onChange={event => onChange({ dedupe: event.target.checked })} /></label>
      </div>
      {!canObserve && <p className="jj-emoji-help">启用观察前必须选择至少一个会话和一个方向，并连接兼容版本的微信。没有选中的会话就不会观察；清空范围或方向会同时关闭自动收藏与候选观察。</p>}
      {mismatch && <p className="jj-emoji-error" role="alert">联系人缓存帐号 {account} 与当前微信帐号 {capability?.account} 不一致。请先在控制中心更新缓存；此处不会主动读取通讯录。</p>}
      <fieldset className="jj-emoji-fieldset" disabled={disabled}>
        <legend>只观察这些方向</legend><div className="jj-emoji-actions"><label className="jj-emoji-check-label"><input type="checkbox" checked={settings.receive} onChange={event => onChange({ receive: event.target.checked })} />收到的新表情</label><label className="jj-emoji-check-label"><input type="checkbox" checked={settings.send} onChange={event => onChange({ send: event.target.checked })} />自己发出的新表情</label></div>
      </fieldset>
      <div className="jj-emoji-line"><span className="jj-emoji-section-title">仅选中会话 · {selected.size} 项</span><span className="jj-emoji-muted">仅使用已有缓存</span></div>
      <p className="jj-emoji-help jj-emoji-account">缓存帐号：{account || '未提供'} · 当前微信：{capability?.account || '未连接/未识别'}。本页不会请求联系人刷新。</p>
      <input className="jj-input" type="search" aria-label="搜索缓存会话" placeholder="搜索已有缓存中的会话" value={search} onChange={event => { setSearch(event.target.value); setContactPage(0); }} />
      <div className="jj-emoji-contact-tabs" aria-label="会话筛选">{(['all', 'group', 'friend', 'selected'] as const).map(id => <button key={id} type="button" className={`jj-tab${tab === id ? ' active' : ''}`} aria-pressed={tab === id} onClick={() => { setTab(id); setContactPage(0); }}>{({ all: '全部缓存', group: '群聊', friend: '私聊', selected: '已选' })[id]}</button>)}</div>
      <div className="jj-group jj-emoji-contacts">
        {visibleContacts.length === 0 && <div className="jj-empty">{contacts.length ? '没有符合条件的缓存会话。' : '暂无联系人缓存。请在控制中心准备缓存后返回；这里不会主动拉取通讯录。'}</div>}
        {visibleContacts.map(contact => <label key={contact.u} className="jj-row"><input type="checkbox" checked={selected.has(contact.u)} disabled={disabled || mismatch} onChange={() => selectContact(contact.u)} /><span className="jj-contact-meta"><span className="jj-row-title">{contact.g && <span className="jj-tag">群</span>}{contact.n || contact.u}</span><span className="jj-row-sub jj-emoji-block">{contact.u}</span></span></label>)}
      </div>
      {pages > 1 && <div className="jj-emoji-pagination"><button type="button" className="jj-pill-btn" disabled={currentPage === 0} onClick={() => setContactPage(currentPage - 1)}>上一页</button><span>{currentPage + 1} / {pages} · {filtered.length} 项</span><button type="button" className="jj-pill-btn" disabled={currentPage + 1 >= pages} onClick={() => setContactPage(currentPage + 1)}>下一页</button></div>}
      {busy && <p className="jj-emoji-help" role="status">正在保存并推送设置…</p>}
    </section>
    <section className="jj-emoji-section">
      <div><span className="jj-kicker">AI · EXPLICIT CONSENT</span><h4>AI 标签与隐私</h4></div>
      <p className="jj-emoji-help">本地仅解析表情元数据、保存人工标签，不安装本地视觉模型。启用 AI 后，会将必要的表情缩略图与固定打标指令发送到你配置的模型服务；不上传聊天内容或联系人。请先配置支持图片的模型。</p>
      <div className="jj-group">
        <label className="jj-row"><span><span className="jj-row-title">允许 AI 识别表情缩略图</span><span className="jj-row-sub jj-emoji-block">单次、批量与自动打标都需要此授权；关闭时同时关闭自动打标</span></span><input type="checkbox" className="jj-switch" checked={settings.aiConsent} disabled={disabled} onChange={event => onChange({ aiConsent: event.target.checked })} /></label>
        <label className="jj-row"><span><span className="jj-row-title">回复时发表情概率</span><span className="jj-row-sub jj-emoji-block">每轮回复掷一次骰子，命中才可能发一张；0 = 从不发，100 = 每轮都发。只在能真正发送时生效，预览模式不发</span></span>
          <input className="jj-emoji-num" type="number" min={0} max={100} value={settings.sendChance} disabled={disabled} onChange={event => onChange({ sendChance: Math.max(0, Math.min(100, Number(event.target.value) || 0)) })} />
        </label>
        <label className="jj-row"><span><span className="jj-row-title">模型没挑就兜底发一张</span><span className="jj-row-sub jj-emoji-block">命中概率但模型没主动发表情时，随机从表情库里挑一张发出去</span></span><input type="checkbox" className="jj-switch" checked={settings.sendFallback} disabled={disabled} onChange={event => onChange({ sendFallback: event.target.checked })} /></label>
        <label className="jj-row"><span><span className="jj-row-title">发表情调试日志</span><span className="jj-row-sub jj-emoji-block">在 logcat 打印 emoji_roll / emoji_fallback，排查「为什么不发/为什么发了」用</span></span><input type="checkbox" className="jj-switch" checked={settings.sendDebug} disabled={disabled} onChange={event => onChange({ sendDebug: event.target.checked })} /></label>
        <label className="jj-row"><span><span className="jj-row-title">新收藏自动 AI 打标</span><span className="jj-row-sub jj-emoji-block">仅对新收藏生效；人工编辑过的条目不会覆盖</span></span><input type="checkbox" className="jj-switch" checked={settings.tagAuto} disabled={disabled || !settings.aiConsent} onChange={event => onChange({ tagAuto: event.target.checked })} /></label>
      </div>
      <p className="jj-emoji-help">未授权时不会从本页发起 AI 打标。缺少图片、模型未配置或不支持视觉时会展示原因；批量任务可暂停、取消与重试失败项。手工保存或手工清空标签后，不再由 AI 覆盖。</p>
      <button type="button" className="jj-pill-btn" onClick={onModelSettings}>打开模型设置</button>
    </section>
    <section className="jj-emoji-section">
      <h4>本地图片与缓存</h4><p className="jj-emoji-help">导入使用系统图片选择器，只读取你选中的图片。原图与缩略图都存在本机 files/emoji_src 与 files/emoji_thumbs 下，按微信账号隔离；清理缩略图缓存不删除微信原图，也不删除已导入的原图。</p>
      <label className="jj-emoji-field"><span>表情名称（可留空，默认用文件名/「手动导入」）</span>
        <input className="jj-input" type="text" maxLength={80} value={importName} placeholder="例如：狗头 · 无语" disabled={busy} onChange={event => setImportName(event.target.value)} />
      </label>
      <div className="jj-emoji-actions"><button type="button" className="jj-pill-btn" disabled={busy} onClick={() => { onImport(importName.trim()); setImportName(''); }}>从系统选择图片</button><button type="button" className="jj-pill-btn jj-emoji-danger" disabled={busy} onClick={onCache}>清理图片缓存</button></div>
      <p className="jj-emoji-help">单张上限 12MB。同一张图重复导入只会补缩略图，不会覆盖你手工改过的标签。手动导入的表情在回复时可直接发出（本地有原图副本）。</p>
    </section>
  </div>;
}

function EmojiDetails({ md5, request, consent, jobRunning, imageEpoch, onClose, onMutate, onNotice, onConsent }: {
  md5: string; request: Request; consent: boolean; jobRunning: boolean; imageEpoch: number;
  onClose: () => void; onMutate: () => void; onNotice: (text: string, kind?: Notice['kind']) => void; onConsent: () => void;
}) {
  const alive = useAlive();
  const [data, setData] = useState<DetailData | null>(null);
  const [draft, setDraft] = useState({ tags: '', desc: '', albumIds: [] as number[] });
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [revision, setRevision] = useState(0);
  const [imageFailed, setImageFailed] = useState(false);
  const dialog = useRef<HTMLDivElement>(null);
  const actionController = useRef<AbortController | null>(null);
  const busyRef = useRef(false);
  const loadingRef = useRef(true);
  const dirtyRef = useRef(false);
  const forceReset = useRef(true);
  const closeRef = useRef<() => void>(() => {});
  const dirty = !!data && (draft.tags !== data.item.tags || draft.desc !== data.item.desc || !sameIds(draft.albumIds, data.albumIds));
  dirtyRef.current = dirty;
  loadingRef.current = loading;
  async function close() {
    if (busyRef.current) return;
    if (dirtyRef.current && !(await showConfirm('表情详情有未保存的修改。放弃修改并关闭？', { title: '放弃修改', confirmLabel: '放弃' }))) return;
    onClose();
  }
  closeRef.current = close;
  useEffect(() => {
    const previous = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    dialog.current?.focus();
    const keydown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') { event.preventDefault(); event.stopPropagation(); closeRef.current(); }
      if (event.key !== 'Tab' || !dialog.current) return;
      const controls = [...dialog.current.querySelectorAll<HTMLElement>('button:not(:disabled),input:not(:disabled),textarea:not(:disabled),select:not(:disabled),[tabindex="0"]')].filter(el => el.getClientRects().length > 0);
      const first = controls[0];
      const last = controls[controls.length - 1];
      if (!first) { event.preventDefault(); dialog.current.focus(); return; }
      if (event.shiftKey && (document.activeElement === first || document.activeElement === dialog.current)) { event.preventDefault(); last.focus(); }
      else if (!event.shiftKey && (document.activeElement === last || document.activeElement === dialog.current)) { event.preventDefault(); first.focus(); }
    };
    document.addEventListener('keydown', keydown, true);
    return () => { document.removeEventListener('keydown', keydown, true); actionController.current?.abort(); if (previous?.isConnected) previous.focus(); };
  }, []);
  useEffect(() => {
    const controller = new AbortController();
    setLoading(true); setError('');
    request('detail', { md5 }, controller.signal).then(toDetail).then(next => {
      if (controller.signal.aborted || !alive.current) return;
      setData(next);
      if (forceReset.current || !dirtyRef.current) {
        setDraft({ tags: next.item.tags, desc: next.item.desc, albumIds: next.albumIds });
        forceReset.current = false;
      }
    }).catch(reason => { if (!controller.signal.aborted && alive.current && !isAbort(reason)) setError(errorText(reason)); })
      .finally(() => { if (!controller.signal.aborted && alive.current) setLoading(false); });
    return () => controller.abort();
  }, [request, md5, revision, alive]);
  useEffect(() => {
    if (!jobRunning) return;
    const timer = window.setInterval(() => { if (!busyRef.current && !loadingRef.current && !dirtyRef.current) setRevision(v => v + 1); }, 2000);
    return () => window.clearInterval(timer);
  }, [jobRunning]);
  const wasRunning = useRef(jobRunning);
  useEffect(() => {
    if (wasRunning.current && !jobRunning && !dirtyRef.current && !busyRef.current) setRevision(v => v + 1);
    wasRunning.current = jobRunning;
  }, [jobRunning]);

  async function act(op: string, payload: Record<string, unknown>, fallback: string, closeAfter = false) {
    if (busyRef.current) return;
    busyRef.current = true; setBusy(true); setError('');
    actionController.current?.abort();
    const controller = new AbortController(); actionController.current = controller;
    try {
      const result = await request(op, payload, controller.signal);
      if (!alive.current || controller.signal.aborted) return;
      onNotice(messageOf(result, fallback), 'success'); onMutate();
      if (closeAfter) onClose();
      else { forceReset.current = true; setRevision(v => v + 1); }
    } catch (reason) {
      if (alive.current && !isAbort(reason)) setError(errorText(reason));
    } finally { busyRef.current = false; if (alive.current) setBusy(false); }
  }
  async function save(event: FormEvent) {
    event.preventDefault();
    if (!data || !dirty || busyRef.current) return;
    const tagsChanged = draft.tags !== data.item.tags || draft.desc !== data.item.desc;
    const albumsChanged = !sameIds(draft.albumIds, data.albumIds);
    busyRef.current = true; setBusy(true); setError('');
    actionController.current?.abort();
    const controller = new AbortController(); actionController.current = controller;
    let savedTags = false;
    try {
      if (tagsChanged) {
        await request('tags', { md5, tags: draft.tags, desc: draft.desc }, controller.signal);
        if (!alive.current || controller.signal.aborted) return;
        savedTags = true;
        setData(current => current ? { ...current, item: { ...current.item, tags: draft.tags, desc: draft.desc, manual: true } } : current);
        onMutate();
      }
      if (albumsChanged) {
        await request('memberships', { md5, albumIds: draft.albumIds }, controller.signal);
        if (!alive.current || controller.signal.aborted) return;
        setData(current => current ? { ...current, albumIds: [...draft.albumIds] } : current);
        onMutate();
      }
      forceReset.current = true; dirtyRef.current = false; setRevision(v => v + 1);
      onNotice(tagsChanged ? '人工标签与描述已保存（允许清空），AI 不会覆盖。' : '专辑归属已保存。', 'success');
    } catch (reason) {
      if (alive.current && !isAbort(reason)) setError(`${savedTags && albumsChanged ? '标签已保存，但专辑归属未保存：' : ''}${errorText(reason)}`);
    } finally { busyRef.current = false; if (alive.current) setBusy(false); }
  }
  async function favorite() {
    if (!data || dirty || busyRef.current) return;
    if (data.item.favorite) {
      const ok = await showConfirm('将这张表情移出鲸鲸收藏库？会移除收藏库中的专辑关联，但不会删除微信原图。', { title: '移出收藏', danger: true, confirmLabel: '移出' });
      if (!ok) return;
      void act('unfavorite', { md5, confirm: true }, '已移出鲸鲸收藏库，不影响微信原图。', true);
    } else void act('favorite', { md5 }, '已加入鲸鲸收藏库。');
  }
  function tagOne() {
    if (!data || data.item.manual || !data.item.hasImage || imageFailed || !/^[a-fA-F0-9]{32}$/.test(md5) || dirty || busyRef.current || jobRunning) return;
    if (!consent) { onConsent(); return; }
    void act('tag.one', { md5 }, '单张 AI 打标请求已受理，请查看状态与任务进度。');
  }
  async function refresh() {
    if (busyRef.current) return;
    if (dirty && !(await showConfirm('刷新详情会放弃尚未保存的修改，是否继续？', { title: '刷新详情', confirmLabel: '继续' }))) return;
    forceReset.current = true; dirtyRef.current = false; setImageFailed(false); setRevision(v => v + 1);
  }
  const item = data?.item;
  const noImage = !!item && (!item.hasImage || imageFailed || !/^[a-fA-F0-9]{32}$/.test(item.md5));
  return <div className="jj-emoji-backdrop" onMouseDown={event => { if (event.target === event.currentTarget) void close(); }}>
    <div className="jj-emoji-dialog" ref={dialog} role="dialog" aria-modal="true" aria-labelledby="jj-emoji-detail-title" tabIndex={-1}>
      <header className="jj-emoji-dialog-header"><div><span className="jj-kicker">EMOJI / DETAIL</span><h3 id="jj-emoji-detail-title">表情详情</h3></div><div className="jj-emoji-actions"><button type="button" className="jj-pill-btn" disabled={busy || loading} onClick={refresh}>刷新详情</button><button type="button" className="jj-icon" aria-label="关闭表情详情" disabled={busy} onClick={close}><UiIcon name="close" size={18} /></button></div></header>
      <div className="jj-emoji-dialog-scroll" aria-busy={loading || busy}>
        {loading && <p className="jj-emoji-help" role="status">正在读取详情…</p>}
        {error && <div className="jj-emoji-notice error" role="alert"><span>{error}</span></div>}
        {!item && !loading && <button type="button" className="jj-pill-btn" onClick={refresh}>重试读取详情</button>}
        {item && data && <>
          <div className="jj-emoji-detail-summary"><EmojiThumb item={item} size={112} epoch={imageEpoch + revision} onError={() => setImageFailed(true)} onReady={() => setImageFailed(false)} /><div><h4>{item.name || '未命名表情'}</h4><span className={`jj-emoji-badge ${item.status === 'failed' ? 'failed' : ''}`}>{statusLabel(item)}</span><p className="jj-emoji-help">{item.favorite ? '已在鲸鲸收藏库' : '尚未加入鲸鲸收藏库'}<br />{sourcesOf(item)}<br />{bytesLabel(item.bytes)}</p></div></div>
          <dl className="jj-emoji-meta"><dt>MD5</dt><dd className="jj-emoji-mono">{item.md5}</dd><dt>加入时间</dt><dd>{timeLabel(item.added)}</dd></dl>
          {item.error && <p className="jj-emoji-error" role="alert">最近处理原因：{errorText(item.error)}</p>}
          <div className="jj-emoji-actions"><button type="button" className={`jj-pill-btn${item.favorite ? ' jj-emoji-danger' : ''}`} disabled={busy || dirty} onClick={favorite}>{item.favorite ? '移出收藏库' : '加入收藏库'}</button><button type="button" className="jj-pill-btn" disabled={busy || dirty || item.manual || noImage || jobRunning} onClick={tagOne}>{consent ? 'AI 单张打标' : '授权后 AI 打标'}</button></div>
          <p className="jj-emoji-help">{item.manual ? '此条目已人工确认（包括手动清空），禁止 AI 重试覆盖。' : noImage ? '没有可用的本地缩略图，不能 AI 打标；请先导入图片或刷新微信可访问目录。' : jobRunning ? '有打标任务正在运行，请先暂停或等待结束，再发起单张打标。' : !consent ? '尚未授权 AI。点击打标将引导到设置，不会直接上传图片。' : '使用已配置的视觉模型识别缩略图；结果可手工修订。'}{dirty ? ' 请先保存当前修改，再执行收藏或 AI 操作。' : ''}</p>
          <form onSubmit={save} className="jj-emoji-detail-form">
            <label className="jj-emoji-field"><span>标签（可清空，多个标签用逗号分隔）</span><textarea className="jj-textarea" rows={2} value={draft.tags} disabled={busy} maxLength={2000} onChange={event => setDraft(current => ({ ...current, tags: event.target.value }))} /></label>
            <label className="jj-emoji-field"><span>描述（可清空）</span><textarea className="jj-textarea" rows={3} value={draft.desc} disabled={busy} maxLength={4000} onChange={event => setDraft(current => ({ ...current, desc: event.target.value }))} /></label>
            <p className="jj-emoji-help">手工保存后会标记为人工确认，批量打标和失败重试均不覆盖。只调整专辑归属不会改动标签。</p>
            <fieldset className="jj-emoji-fieldset" disabled={busy || !item.favorite}><legend>归入专辑（可多选）</legend>
              {!item.favorite && <p className="jj-emoji-help">先加入收藏库，再整理专辑。</p>}
              {data.albums.length === 0 ? <p className="jj-emoji-help">暂无专辑，请先到专辑页创建。</p> : <div className="jj-emoji-memberships">{data.albums.map(album => <label key={album.id} className="jj-emoji-check-label"><input type="checkbox" checked={draft.albumIds.includes(album.id)} onChange={event => setDraft(current => ({ ...current, albumIds: event.target.checked ? [...new Set([...current.albumIds, album.id])] : current.albumIds.filter(id => id !== album.id) }))} /><span>{album.name}<small>{album.count} 张</small></span></label>)}</div>}
            </fieldset>
            <button type="submit" className="jj-primary-btn" disabled={busy || !dirty}>{busy ? '正在保存 / 处理…' : dirty ? '保存修改' : '已保存，无修改'}</button>
          </form>
        </>}
      </div>
    </div>
  </div>;
}

export function EmojiPanel({ contacts, account }: { contacts: { u: string; n: string; g: boolean }[]; account: string }) {
  // Account changes tear down pending promises and prevent cross-account response reuse.
  return <EmojiLibrary key={account} contacts={contacts} account={account} />;
}

function EmojiLibrary({ contacts, account }: { contacts: Contact[]; account: string }) {
  const request = useEmojiBridge();
  const alive = useAlive();
  const [view, setView] = useState<View>('favorites');
  const [albumId, setAlbumId] = useState<number | null>(null);
  const [search, setSearch] = useState('');
  const [query, setQuery] = useState('');
  const [filter, setFilter] = useState<Filter>('all');
  const [offset, setOffset] = useState(0);
  const [reload, setReload] = useState(0);
  const [page, setPage] = useState<{ key: string; readKey: string; data: PageData } | null>(null);
  const [meta, setMeta] = useState<PageData | null>(null);
  const [loading, setLoading] = useState(true);
  const [pageError, setPageError] = useState('');
  const [notice, setNotice] = useState<Notice | null>(null);
  const [busy, setBusy] = useState<string | null>(null);
  const [settings, setSettings] = useState<Settings>({ ...EMPTY_SETTINGS, scopes: [] });
  const [settingsReady, setSettingsReady] = useState(false);
  const [detailMd5, setDetailMd5] = useState<string | null>(null);
  const [imageEpoch, setImageEpoch] = useState(0);
  const pageGeneration = useRef(0);
  const pageInFlight = useRef(false);
  const settingsRef = useRef(settings);
  const settingsEpoch = useRef(0);
  const busyRef = useRef<string | null>(null);
  const navView = view === 'catalog' ? 'catalog' : view === 'inbox' ? 'inbox' : 'favorites';
  const selectedAlbum = view === 'albums' ? albumId : null;
  const key = JSON.stringify([navView, selectedAlbum, query, filter, offset]);
  const pageReadKey = JSON.stringify([key, reload]);
  const rawQuery = search.trim();
  const notify = useCallback((value: string, kind: Notice['kind'] = 'info') => { if (alive.current) setNotice({ text: value, kind }); }, [alive]);
  const invalidate = useCallback(() => { pageGeneration.current += 1; if (alive.current) setReload(v => v + 1); }, [alive]);
  useEffect(() => {
    const timer = window.setTimeout(() => setQuery(rawQuery), 250);
    return () => window.clearTimeout(timer);
  }, [rawQuery]);
  useEffect(() => {
    const generation = ++pageGeneration.current;
    const controller = new AbortController();
    const settingsAtStart = settingsEpoch.current;
    setPageError(''); setLoading(true);
    if (query !== rawQuery) { pageInFlight.current = false; return () => controller.abort(); }
    pageInFlight.current = true;
    const payload: Record<string, unknown> = { q: query, filter, offset, limit: PAGE_SIZE, view: navView };
    if (selectedAlbum !== null) payload.albumId = selectedAlbum;
    request('page', payload, controller.signal).then(toPage).then(next => {
      if (!alive.current || controller.signal.aborted || pageGeneration.current !== generation) return;
      setPage({ key, readKey: pageReadKey, data: next }); setMeta(next);
      if (settingsEpoch.current === settingsAtStart && busyRef.current !== 'settings') {
        settingsRef.current = next.settings; setSettings(next.settings); setSettingsReady(true);
      }
      const lastOffset = next.total === 0 ? 0 : Math.floor((next.total - 1) / PAGE_SIZE) * PAGE_SIZE;
      if (offset > lastOffset) setOffset(lastOffset);
    }).catch(reason => {
      if (alive.current && !controller.signal.aborted && pageGeneration.current === generation && !isAbort(reason)) setPageError(errorText(reason));
    }).finally(() => {
      if (!controller.signal.aborted && pageGeneration.current === generation) {
        pageInFlight.current = false;
        if (alive.current) setLoading(false);
      }
    });
    return () => { controller.abort(); pageInFlight.current = false; };
  }, [request, key, pageReadKey, navView, selectedAlbum, query, rawQuery, filter, offset, reload, alive]);
  const running = isRunning(meta?.job);
  useEffect(() => {
    if (!running) return;
    const timer = window.setInterval(() => { if (!pageInFlight.current && !busyRef.current) invalidate(); }, 2000);
    return () => window.clearInterval(timer);
  }, [running, invalidate]);

  function navigate(next: View, nextAlbum: number | null = null) {
    setView(next); setAlbumId(nextAlbum); setSearch(''); setQuery(''); setFilter('all'); setOffset(0);
  }
  function requireConsent() {
    navigate('settings'); setDetailMd5(null);
    notify('请先阅读 AI 隐私说明并开启「允许 AI 识别表情缩略图」，再发起打标。');
  }
  function modelSettings() {
    const native = window.Native as any;
    if (typeof native?.openSettings === 'function') native.openSettings();
    else notify('模型设置入口不可用，请从模块主界面配置支持图片的模型。', 'error');
  }
  async function action(label: string, op: string, payload: Record<string, unknown>, fallback: string): Promise<boolean> {
    if (busyRef.current) return false;
    busyRef.current = label; setBusy(label);
    try {
      const result = await request(op, payload);
      if (!alive.current) return false;
      notify(messageOf(result, fallback), 'success');
      const resultRecord = record(result);
      const returnedJob = resultRecord.job ?? (op.startsWith('tag.') && typeof resultRecord.state === 'string' ? resultRecord : null);
      if (returnedJob) setMeta(current => current ? { ...current, job: toJob(returnedJob) } : current);
      if (!returnedJob && (op === 'tag.start' || op === 'tag.resume')) setMeta(current => current ? { ...current, job: { ...current.job, state: 'running' } } : current);
      invalidate(); return true;
    } catch (reason) {
      if (alive.current && !isAbort(reason)) notify(errorText(reason), 'error');
      return false;
    } finally { busyRef.current = null; if (alive.current) setBusy(null); }
  }
  async function task(op: 'tag.start' | 'tag.pause' | 'tag.resume' | 'tag.cancel', retry = false) {
    if ((op === 'tag.start' || op === 'tag.resume') && !settingsRef.current.aiConsent) { requireConsent(); return; }
    if (op === 'tag.start' && (running || isPaused(meta?.job))) { notify('已有打标任务，请继续原任务或先取消。'); return; }
    const payload = op === 'tag.start' ? { retryFailed: retry } : {};
    const fallback = op === 'tag.pause' ? '已请求暂停任务。' : op === 'tag.cancel' ? '已请求取消任务；已完成的标签会保留。' : op === 'tag.resume' ? '已请求继续任务。' : retry ? '已请求重试失败项，人工标签不会覆盖。' : '已请求批量 AI 打标，人工标签不会覆盖。';
    await action('task', op, payload, fallback);
  }
  async function saveSettings(patch: Partial<Settings>) {
    if (!settingsReady || busyRef.current) return;
    const previous = settingsRef.current;
    const next: Settings = { ...previous, ...patch, scopes: patch.scopes ? [...new Set(patch.scopes)] : [...previous.scopes] };
    if (!next.aiConsent) next.tagAuto = false;
    if (!next.scopes.length || (!next.receive && !next.send)) { next.autoOn = false; next.observe = false; }
    const enabling = (next.autoOn && !previous.autoOn) || (next.observe && !previous.observe);
    const mismatch = !!account && !!meta?.capability.account && account !== meta.capability.account;
    if (enabling && (!meta?.capability.connected || !meta.capability.compatible || mismatch || !next.scopes.length || (!next.receive && !next.send))) {
      notify('请先连接兼容版本的微信，确认帐号一致，并明确选择会话与收发方向。', 'error'); return;
    }
    if (next.tagAuto && !next.aiConsent) { requireConsent(); return; }
    settingsEpoch.current += 1;
    settingsRef.current = next; setSettings(next);
    const ok = await action('settings', 'settings', { ...next }, !next.autoOn && previous.autoOn ? '已关闭自动收藏并推送到微信。' : '表情库设置已保存并推送。');
    if (!alive.current) return;
    if (!ok) { settingsRef.current = previous; setSettings(previous); }
    // Read back authoritative settings even after an ambiguous timeout/failure.
    invalidate();
  }
  async function importImage(name = '') {
    const ok = await action('import', 'import', name ? { name } : {},
      '已导入图片，正在重新读取收藏库。');
    if (ok) setImageEpoch(v => v + 1);
  }
  async function clearCache() {
    if (!(await showConfirm('清理本地表情图片缓存？收藏记录、标签和专辑保留，不会删除微信原图；清理后部分缩略图可能暂不可用。', { title: '清理缓存', danger: true, confirmLabel: '清理' }))) return;
    if (await action('cache', 'cache.clear', {}, '图片缓存已清理，正在重新读取图片可用状态。')) setImageEpoch(v => v + 1);
  }
  async function deleteAlbum(album: Album) {
    if (!(await showConfirm(`删除专辑「${album.name}」？只删除专辑与表情的关联，不删除收藏图，也不删除微信原图。`, { title: '删除专辑', danger: true, confirmLabel: '删除' }))) return;
    if (await action('albums', 'albums.delete', { albumId: album.id, confirm: true }, '已删除专辑与关联，收藏图仍然保留。')) {
      if (albumId === album.id) navigate('albums');
    }
  }
  const pageMatches = page?.key === key && rawQuery === query;
  const visible = pageMatches ? page.data : null;
  const listLoading = loading || !pageError && (!pageMatches || page?.readKey !== pageReadKey);
  const items = visible?.items || [];
  const total = visible?.total || 0;
  const album = meta?.albums.find(value => value.id === albumId);
  const listView = view !== 'settings' && !(view === 'albums' && albumId === null);
  const title = view === 'albums' ? album?.name || '专辑详情' : view === 'catalog' ? '微信可访问表情' : view === 'inbox' ? '聊天候选箱' : '鲸鲸收藏库';
  const helper = view === 'catalog' ? '只显示模块当前可访问的微信表情；缺少本地图片时显示占位。可将条目加入鲸鲸收藏库。' : view === 'inbox' ? '只收集显式开启观察后、选中会话里的新表情，不扫描历史；由你挑选加入收藏库。' : view === 'albums' ? '同一张收藏表情可属于多个专辑；在详情中勾选或移除关联。' : '在这里管理本地收藏、标签与描述。移出本库不会删除微信原图；本页不提供发送表情功能。';
  const capability = meta?.capability;
  return <section className="jj-emoji" aria-labelledby="jj-emoji-title">
    <header className="jj-emoji-header"><div><span className="jj-kicker">JINGJING / EMOJI LIBRARY</span><h3 id="jj-emoji-title">收藏表情标签</h3></div><div className="jj-emoji-actions"><button type="button" className="jj-pill-btn jj-emoji-accent" disabled={!!busy || running || isPaused(meta?.job) || !settingsReady} onClick={() => { void task('tag.start'); }}>{busy === 'task' ? '处理中…' : 'AI 批量打标'}</button><button type="button" className="jj-pill-btn" disabled={!!busy} onClick={() => { void action('refresh', 'refresh', {}, '刷新请求已完成，正在读取本地列表。'); }}>{busy === 'refresh' ? '刷新中…' : '刷新'}</button></div></header>
    <div className="jj-emoji-capability"><span className={`jj-dot${capability?.connected && capability.compatible ? ' connected' : ''}`} /><span>{!capability ? '正在读取表情能力…' : !capability.connected ? '微信未连接，仍可管理本地收藏' : !capability.compatible ? `微信 ${capability.wxver || ''} 暂不兼容` : `微信 ${capability.wxver || ''} 已连接`}</span><span className="jj-emoji-cap-account">{capability?.account || account || '帐号待识别'}</span></div>
    {capability && (!capability.compatible || capability.note) && <p className={`jj-emoji-help${!capability.compatible ? ' jj-emoji-error' : ''}`}>{capability.note || '当前微信版本不兼容，目录读取与新表情观察可能不可用；可继续管理本地收藏或手动导入。'}</p>}
    <nav className="jj-emoji-nav" aria-label="表情库视图">{VIEWS.map(tab => <button key={tab.id} type="button" className={`jj-tab${view === tab.id ? ' active' : ''}`} aria-current={view === tab.id ? 'page' : undefined} onClick={() => navigate(tab.id)}>{tab.label}</button>)}</nav>
    {notice && <NoticeBox notice={notice} onClose={() => setNotice(null)} />}
    {meta && <TaskProgress job={meta.job} busy={!!busy} consent={settings.aiConsent} onTask={(op, retry) => { void task(op, retry); }} onRefresh={invalidate} onSettings={modelSettings} />}
    {pageError && <div className="jj-emoji-notice error" role="alert"><span>{pageError}</span><button type="button" className="jj-emoji-text-btn" onClick={invalidate}>重新读取</button></div>}
    {view !== 'settings' && meta && <div className="jj-emoji-stats" aria-label="本地表情库统计"><span><strong>{meta.stats.total}</strong>总计</span><span><strong>{meta.stats.tagged}</strong>已打标</span><span><strong>{meta.stats.untagged}</strong>无描述</span><span><strong>{meta.stats.pending}</strong>待处理</span><span><strong>{meta.stats.failed}</strong>失败</span></div>}
    {view === 'settings' ? <SettingsPane settings={settings} ready={settingsReady} busy={!!busy} contacts={contacts} account={account} capability={capability} onChange={patch => { void saveSettings(patch); }} onImport={name => { void importImage(name); }} onCache={() => { void clearCache(); }} onModelSettings={modelSettings} /> : view === 'albums' && albumId === null ? <>
      {loading && !meta && <p className="jj-emoji-help" role="status">正在读取专辑…</p>}
      <AlbumManager albums={meta?.albums || []} busy={!!busy || !meta} onOpen={id => navigate('albums', id)} onCreate={name => action('albums', 'albums.create', { name }, '专辑已创建。')} onRename={(id, name) => action('albums', 'albums.rename', { albumId: id, name }, '专辑已重命名。')} onDelete={value => { void deleteAlbum(value); }} />
    </> : null}
    {listView && <div className="jj-emoji-library">
      <div className="jj-emoji-line"><div>{view === 'albums' && <button type="button" className="jj-emoji-text-btn jj-emoji-back" onClick={() => navigate('albums')}>‹ 全部专辑</button>}<h4>{title}</h4></div><button type="button" className="jj-pill-btn" disabled={!!busy} onClick={() => { void importImage(); }}>{busy === 'import' ? '等待选图…' : '导入图片'}</button></div>
      <p className="jj-emoji-help">{helper}</p>
      <div className="jj-emoji-search"><UiIcon name="search" size={17} /><input className="jj-input" type="search" placeholder="搜索标签、描述或 MD5" aria-label="搜索标签、描述或 MD5" value={search} maxLength={300} onChange={event => { setSearch(event.target.value); setOffset(0); }} />{search && <button type="button" className="jj-emoji-text-btn" aria-label="清空表情搜索" onClick={() => { setSearch(''); setOffset(0); }}>×</button>}</div>
      <div className="jj-emoji-filters" aria-label="表情筛选">{FILTERS.map(value => <button key={value.id} type="button" className={`jj-tab${filter === value.id ? ' active' : ''}`} aria-pressed={filter === value.id} onClick={() => { setFilter(value.id); setOffset(0); }}>{value.label}</button>)}</div>
      <div className="jj-emoji-list" aria-busy={listLoading} aria-label={`${title}列表`}>
        {listLoading && <p className="jj-emoji-loading" role="status">{query !== rawQuery ? '正在准备搜索…' : items.length ? '正在更新当前页…' : '正在读取表情…'}</p>}
        {!listLoading && !pageError && items.length === 0 && <div className="jj-empty"><UiIcon name="image" size={26} /><p>{query || filter !== 'all' ? '没有符合搜索或筛选条件的表情。' : view === 'inbox' ? '暂无聊天候选。请在设置中明确选择会话、方向并开启候选观察。' : view === 'catalog' ? '暂无可访问条目。请检查微信连接与兼容状态后刷新。' : view === 'albums' ? '此专辑还没有收藏表情。请在表情详情中勾选本专辑。' : '收藏库还是空的。可手动导入图片，或从微信可访问/聊天候选中添加。'}</p></div>}
        {items.map(item => <article className="jj-emoji-card" key={item.md5}>
          <button type="button" className="jj-emoji-item-open" aria-label={`查看表情详情：${item.name || item.md5}`} onClick={() => setDetailMd5(item.md5)}>
            <EmojiThumb item={item} epoch={imageEpoch} />
            <span className="jj-emoji-item-body"><span className="jj-emoji-item-title"><strong>{item.name || '未命名表情'}</strong><span className={`jj-emoji-badge${item.status === 'failed' || item.status === 'error' ? ' failed' : ''}`}>{statusLabel(item)}</span></span><span className="jj-emoji-tags">{tagsOf(item.tags).slice(0, 4).map((tag, index) => <span key={`${index}-${tag}`} className="jj-tag">{tag}</span>)}{tagsOf(item.tags).length > 4 && <span className="jj-emoji-muted">+{tagsOf(item.tags).length - 4}</span>}</span><span className={`jj-emoji-desc${!item.desc ? ' empty' : ''}`}>{item.desc || '暂无描述，可人工编辑或授权 AI 打标'}</span><span className="jj-emoji-source">{sourcesOf(item)}{item.favorite ? ' · 已收藏' : ''}</span>{item.error && <span className="jj-emoji-error jj-emoji-item-error">{errorText(item.error)}</span>}</span><UiIcon name="chevron-left" className="jj-emoji-chevron" size={16} />
          </button>
          <div className="jj-emoji-card-footer"><span className="jj-emoji-mono">{item.md5.slice(0, 12)}… · {bytesLabel(item.bytes)}</span>{!item.hasImage && <span>无本地图片</span>}{!item.favorite && <button type="button" className="jj-emoji-text-btn jj-emoji-accent" disabled={!!busy} onClick={() => { void action('favorite', 'favorite', { md5: item.md5 }, '已加入鲸鲸收藏库。'); }}>加入收藏</button>}<button type="button" className="jj-emoji-text-btn" onClick={() => setDetailMd5(item.md5)}>详情</button></div>
        </article>)}
      </div>
      <div className="jj-emoji-pagination" aria-label="表情列表分页"><button type="button" className="jj-pill-btn" disabled={listLoading || offset === 0} onClick={() => setOffset(value => Math.max(0, value - PAGE_SIZE))}>上一页</button><span>{visible ? total ? `${offset + 1}–${Math.min(offset + items.length, total)} / ${total}` : '0 / 0' : '—'}<small>每页 {PAGE_SIZE} 张，仅保留当前页</small></span><button type="button" className="jj-pill-btn" disabled={listLoading || !visible || offset + PAGE_SIZE >= total} onClick={() => setOffset(value => value + PAGE_SIZE)}>下一页</button></div>
    </div>}
    {detailMd5 && <EmojiDetails key={detailMd5} md5={detailMd5} request={request} consent={settings.aiConsent} jobRunning={running} imageEpoch={imageEpoch} onClose={() => setDetailMd5(null)} onMutate={invalidate} onNotice={notify} onConsent={requireConsent} />}
  </section>;
}
