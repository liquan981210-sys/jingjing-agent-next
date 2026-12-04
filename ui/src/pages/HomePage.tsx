import type { ControlData, InboxEntry } from '../lib/control-types';
import { parseAllowTokens, parseRules, talkerOf, displayTalker, contactsMap, modeLabel, saveConfig } from '../lib/control-utils';

export function HomePage({
  data,
  onOpenChat,
  onOpenSessions,
  onOpenSettings,
  onOpenModel,
}: {
  data: ControlData;
  onOpenChat: () => void;
  onOpenSessions: () => void;
  onOpenLogs?: () => void;
  onSelectLog?: (it: InboxEntry) => void;
  onOpenSettings: () => void;
  onOpenModel: () => void;
}) {
  const w = data.wechat;
  const allow = parseAllowTokens(w.allow);
  const rules = parseRules(w.chatRules);
  const cmap = contactsMap(data.contacts.items);
  const checks = [
    { ok: data.model.ready, title: '模型与密钥', sub: data.model.model || '尚未配置接口', go: onOpenModel },
    { ok: data.model.hasToken, title: '握手凭证', sub: data.model.hasToken ? 'Token 已就绪' : '重装或清数据后需要同步', go: onOpenSettings },
    { ok: !!w.connected, title: '微信已连接', sub: w.connected ? `微信 ${w.wxver || '8.0.79'} 已连接` : (w.state || '等待微信握手'), go: undefined },
    { ok: allow.length > 0, title: '白名单会话', sub: allow.length > 0 ? `已选 ${allow.length} 个会话` : '未配置则默认不回', go: onOpenSessions },
  ];
  const readyCount = checks.filter((c) => c.ok).length;
  const previewTalker = w.previewSession ? talkerOf(w.previewSession) : '';
  const previewRule = previewTalker ? rules[previewTalker] : undefined;

  return (
    <div className="hx-scroll jj-home">
      <header className="jj-home-header">
        <div className="jj-home-copy">
          <div className="jj-home-kicker">WECHAT COMPANION</div>
          <h1 className="hx-title">鲸鲸</h1>
          <p className="hx-subtitle">你的微信智能体</p>
        </div>
        <span className="jj-version-pill">{(data.model.appVersion || 'DEV').toUpperCase()}</span>
      </header>

      <div className={`hx-card jj-status-card ${w.connected ? 'connected' : 'waiting'}`}>
        <div className="hx-banner">
          <span className={`hx-dot ${w.connected ? 'ok' : 'warn'}`} />
          <div>
            <div className="hx-row-title">{w.connected ? `微信 ${w.wxver || '8.0.79'} 已连接` : '等待微信握手'}</div>
            <div className="hx-row-sub">
              {data.model.hasToken ? 'Token 就绪' : '缺少 Token'}
              {data.model.ready ? ` · ${data.model.model}` : ' · 模型未配置'}
              {data.model.hasBackup ? ` · 备用 ${data.model.backupModel}` : ''}
            </div>
          </div>
        </div>
      </div>

      {readyCount < checks.length && (
        <>
          <div className="hx-section-label">就绪检查 · {readyCount}/{checks.length}</div>
          <div className="hx-card">
            {checks.map((c) => (
              <button
                key={c.title}
                type="button"
                className="hx-row hx-row-btn"
                onClick={c.go}
                disabled={!c.go}
              >
                <div className="hx-check-item" style={{ flex: 1, minWidth: 0 }}>
                  <span className={`hx-check-mark${c.ok ? ' on' : ''}`}>{c.ok ? '✓' : ''}</span>
                  <div>
                    <div className="hx-row-title">{c.title}</div>
                    <div className="hx-row-sub">{c.sub}</div>
                  </div>
                </div>
                {c.go ? <span className="hx-chev">›</span> : null}
              </button>
            ))}
          </div>
        </>
      )}

      <div className="hx-section-label">快捷开关</div>
      <div className="hx-card">
        <label className="hx-row">
          <span>
            <div className="hx-row-title">自动回复总开关</div>
            <div className="hx-row-sub">关闭后仅保留管理员 / 指令响应</div>
          </span>
          <input className="hx-switch" type="checkbox" checked={!!w.enabled} onChange={(e) => saveConfig({ enabled: e.target.checked })} />
        </label>
        <label className="hx-row">
          <span>
            <div className="hx-row-title">自动发送回复</div>
            <div className="hx-row-sub">{w.autoSend ? '生成后直接提交微信发送队列' : '仅生成预览，不往微信发'}</div>
          </span>
          <input className="hx-switch" type="checkbox" checked={!!w.autoSend} onChange={(e) => saveConfig({ autoSend: e.target.checked })} />
        </label>
      </div>

      {previewTalker ? (
        <div className="hx-card">
          <div style={{ padding: '14px 16px 0' }}>
            <div className="hx-row-title">会话规则</div>
            <div className="hx-row-sub hx-ellipsis">会话：{displayTalker(w.previewSession || '', cmap)}</div>
            <div className="hx-row-sub" style={{ marginTop: 2 }}>切换这条会话的回复方式</div>
          </div>
          <div className="hx-mode-grid" style={{ margin: '12px 16px 16px' }}>
            {(['default', 'auto', 'preview', 'off'] as const).map((m) => (
              <button
                key={m}
                type="button"
                className={(previewRule?.mode || 'default') === m ? 'active' : ''}
                onClick={() => window.Native?.saveChatRule?.(previewTalker, m, previewRule?.persona || '')}
              >
                {modeLabel(m)}
              </button>
            ))}
          </div>
        </div>
      ) : null}

      <div className="hx-card">
        <button type="button" className="hx-row hx-row-btn" onClick={onOpenChat}>
          <span>
            <div className="hx-row-title">本机试聊</div>
            <div className="hx-row-sub">{data.model.ready ? '用当前模型验证回复与知识库' : '请先在设置中连接模型'}</div>
          </span>
          <span className="hx-chev">›</span>
        </button>
      </div>
    </div>
  );
}
