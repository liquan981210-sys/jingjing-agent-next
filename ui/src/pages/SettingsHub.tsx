import { useEffect, useState, type ReactNode } from 'react';
import type { ControlData } from '../lib/control-types';
import { SkillsPage } from './SkillsPage';
import { Tabs } from '../components/hyperos/Tabs';
import { clamp, saveConfig } from '../lib/control-utils';
import { showConfirm } from '../lib/confirm';

export type SettingsSub = 'hub' | 'behavior' | 'capabilities' | 'safety' | 'skills' | 'tools';

function SliderRow({
  title,
  sub,
  value,
  min,
  max,
  unit,
  onCommit,
}: {
  title: string;
  sub?: string;
  value: number;
  min: number;
  max: number;
  unit?: string;
  onCommit: (n: number) => void;
}) {
  const [v, setV] = useState(value);
  useEffect(() => setV(value), [value]);
  const commit = () => onCommit(clamp(v, min, max));
  return (
    <div className="hx-row" style={{ flexWrap: 'wrap' }}>
      <span style={{ flex: 1, minWidth: 140 }}>
        <div className="hx-row-title">{title}</div>
        {sub ? <div className="hx-row-sub">{sub}</div> : null}
      </span>
      <span className="hx-slider-val">{v}{unit || ''}</span>
      <input
        className="hx-slider"
        type="range"
        min={min}
        max={max}
        value={v}
        onChange={(e) => setV(Number(e.target.value))}
        onPointerUp={commit}
        onKeyUp={commit}
        onBlur={commit}
      />
    </div>
  );
}

export function SettingsHub({
  data,
  sub,
  dark,
  onSub,
  onToggleTheme,
  onOpenModel,
}: {
  data: ControlData;
  sub: SettingsSub;
  dark: boolean;
  onSub: (s: SettingsSub) => void;
  onToggleTheme: () => void;
  onOpenModel: () => void;
}) {
  const native = window.Native;
  const w = data.wechat;
  const m = data.model;
  const skills = Array.isArray(data.skills) ? data.skills : [];
  const [abilityTab, setAbilityTab] = useState<'tools' | 'skills' | 'features'>('tools');

  if (sub === 'tools' || sub === 'skills' || sub === 'capabilities') {
    const ts = data.tools || [];
    const featureRows: { key: string; title: string; sub: string; checked: boolean; patch: Record<string, unknown> }[] = [
      { key: 'image', title: '图片理解', sub: '收图时优先拉高清原图，失败退回缩略图', checked: !!w.image, patch: { image: !w.image } },
      { key: 'voice', title: '语音消息识别', sub: m.hasStt ? '已配外部 STT' : '用微信自带转文字兜底', checked: w.voice !== false, patch: { voice: !(w.voice !== false) } },
      { key: 'emoji', title: '表情包识别与发送', sub: '识别收到的表情，命中概率后可发表情', checked: w.emoji !== false, patch: { emoji: !(w.emoji !== false) } },
      { key: 'emojiSendFallback', title: '表情兜底发送', sub: '模型没挑表情时，从表情库随机发一张', checked: w.emojiSendFallback !== false, patch: { emojiSendFallback: !(w.emojiSendFallback !== false) } },
      { key: 'pat', title: '拍一拍回复', sub: '被拍时把这件事交给模型回应', checked: w.pat !== false, patch: { pat: !(w.pat !== false) } },
      { key: 'patBack', title: '自动回拍', sub: '被拍后回拍一次（有间隔保护）', checked: w.patBack !== false, patch: { patBack: !(w.patBack !== false) } },
      { key: 'keep', title: '微信进程保活', sub: '尽量让微信在后台也能及时收到消息', checked: w.keepAlive !== false, patch: { keepAlive: !(w.keepAlive !== false) } },
      { key: 'quote', title: '回复时引用原消息', sub: '文本回复以引用卡片发出', checked: w.quoteReply !== false, patch: { quoteReply: !(w.quoteReply !== false) } },
    ];
    const cur = sub === 'skills' ? 'skills' : abilityTab;
    return (
      <SubPage title="能力中心" onBack={() => onSub('hub')}>
        <Tabs
          items={[
            { id: 'tools', label: '工具' },
            { id: 'skills', label: '技能' },
            { id: 'features', label: '功能' },
          ]}
          value={cur}
          onChange={(id) => {
            setAbilityTab(id);
            onSub(id === 'skills' ? 'skills' : 'capabilities');
          }}
          stretch
        />
        {cur === 'tools' && (
          <>
            <p className="hx-subtitle">每个工具独立开关。关掉后模型看不到也不能调用；开着还得满足会话条件。</p>
            <div className="hx-card">
              {ts.length === 0 ? <div className="hx-empty">加载中…</div> : ts.map((t) => (
                <label className="hx-row" key={t.name}>
                  <span style={{ flex: 1, minWidth: 0 }}>
                    <div className="hx-row-title">{t.label || t.name} <span style={{ opacity: 0.5, fontSize: 12 }}>{t.name}</span></div>
                    <div className="hx-row-sub">{t.desc}</div>
                  </span>
                  <input className="hx-switch" type="checkbox" checked={t.on}
                    onChange={(e) => native?.setToolEnabled?.(t.name, e.target.checked)} />
                </label>
              ))}
            </div>
          </>
        )}
        {cur === 'skills' && <SkillsPage data={data} onSubChange={onSub} />}
        {cur === 'features' && (
          <>
            <div className="hx-card">
              {featureRows.map((r) => (
                <label key={r.key} className="hx-row">
                  <span>
                    <div className="hx-row-title">{r.title}</div>
                    <div className="hx-row-sub">{r.sub}</div>
                  </span>
                  <input className="hx-switch" type="checkbox" checked={r.checked} onChange={() => saveConfig(r.patch)} />
                </label>
              ))}
            </div>
            <div className="hx-section-label">频率</div>
            <div className="hx-card">
              <SliderRow title="回复时发表情概率" sub="每轮掷一次骰子；0 为从不发" value={w.emojiSendChance ?? 40} min={0} max={100} unit="%" onCommit={(n) => saveConfig({ emojiSendChance: n })} />
              <SliderRow title="自动回拍概率" sub="100 每次都回，0 不回" value={w.patBackChance ?? 100} min={0} max={100} unit="%" onCommit={(n) => saveConfig({ patBackChance: n })} />
            </div>
          </>
        )}
      </SubPage>
    );
  }

  if (sub === 'hub') {
    const ts = data.tools || [];
    return (
      <div className="hx-scroll jj-settings jj-settings-hub">
        <h1 className="hx-title">设置</h1>
        <p className="hx-subtitle">大脑、行为、能力与系统</p>

        <div className="hx-section-label">大脑</div>
        <div className="hx-card">
          <button type="button" className="hx-row hx-row-btn" onClick={onOpenModel}>
            <span>
              <div className="hx-row-title">模型 · 密钥 · 人格库</div>
              <div className="hx-row-sub">{m.model || '未配置'}{m.hasBackup ? ` · 备用 ${m.backupModel}` : ''} · 最多 20 套人格</div>
            </span>
            <span className="hx-chev">›</span>
          </button>
        </div>

        <div className="hx-section-label">行为</div>
        <div className="hx-card">
          <button type="button" className="hx-row hx-row-btn" onClick={() => onSub('behavior')}>
            <span>
              <div className="hx-row-title">回复行为</div>
              <div className="hx-row-sub">极速模式 · 概率 · 延迟 · 免打扰</div>
            </span>
            <span className="hx-chev">›</span>
          </button>
          <button type="button" className="hx-row hx-row-btn" onClick={() => onSub('safety')}>
            <span>
              <div className="hx-row-title">安全与指令</div>
              <div className="hx-row-sub">触发词 {w.trigger} · 冷却 {w.cooldown}s · 配额 {w.quota}</div>
            </span>
            <span className="hx-chev">›</span>
          </button>
        </div>

        <div className="hx-section-label">能力</div>
        <div className="hx-card">
          <button type="button" className="hx-row hx-row-btn" onClick={() => onSub('capabilities')}>
            <span>
              <div className="hx-row-title">能力中心</div>
              <div className="hx-row-sub">工具 {ts.filter((t) => t.on).length}/{ts.length} · 技能 {skills.filter((sk) => sk.enabled).length}/{skills.length} · 图片/表情/拍一拍</div>
            </span>
            <span className="hx-chev">›</span>
          </button>
        </div>

        <div className="hx-section-label">系统</div>
        <div className="hx-card">
          <button type="button" className="hx-row hx-row-btn" onClick={async () => {
            const ok = await showConfirm('将把握手凭证同步到微信侧。需要 Root 授权，重装模块或清过微信数据后使用。', {
              title: '同步握手凭证', confirmLabel: '同步',
            });
            if (ok) native?.syncToken?.();
          }}>
            <span>
              <div className="hx-row-title">同步握手凭证</div>
              <div className="hx-row-sub">{m.hasToken ? 'Token 已存在，点此同步到微信' : '尚未检测到 Token'}</div>
            </span>
            <span className="hx-chev">›</span>
          </button>
          <label className="hx-row">
            <span>
              <div className="hx-row-title">深色外观</div>
              <div className="hx-row-sub">跟随当前界面主题</div>
            </span>
            <input className="hx-switch" type="checkbox" checked={dark} onChange={onToggleTheme} />
          </label>
          <div className="hx-row">
            <span>
              <div className="hx-row-title">关于</div>
              <div className="hx-row-sub">鲸鲸智能体 · LSPosed 模块 · {(m.appVersion || 'DEV').toUpperCase()}</div>
            </span>
          </div>
        </div>
      </div>
    );
  }

  if (sub === 'behavior') {
    const delayMin = w.replyDelayMin ?? 0;
    const delayMax = w.replyDelayMax ?? 1;
    return (
      <SubPage title="回复行为" onBack={() => onSub('hub')}>
        <div className="hx-card">
          <label className="hx-row">
            <span style={{ flex: 1 }}>
              <div className="hx-row-title">极速模式</div>
              <div className="hx-row-sub">收到就先回一句「在想喵」，不再傻等打字延迟。关掉后按下面的延迟走。</div>
            </span>
            <input className="hx-switch" type="checkbox" checked={w.fastMode !== false}
              onChange={(e) => saveConfig({ fastMode: e.target.checked })} />
          </label>
          <SliderRow title="私聊回复概率" sub="群聊被 @ 时必回，不掷骰" value={w.replyChance ?? 75} min={0} max={100} unit="%" onCommit={(n) => saveConfig({ replyChance: n })} />
          <SliderRow title="随机延迟最小" sub="两端都为 0 即即时发送" value={delayMin} min={0} max={120} unit=" 秒" onCommit={(n) => saveConfig({ replyDelayMin: n, replyDelayMax: Math.max(n, delayMax) })} />
          <SliderRow title="随机延迟最大" value={delayMax} min={0} max={120} unit=" 秒" onCommit={(n) => saveConfig({ replyDelayMax: Math.max(n, delayMin) })} />
        </div>
        <div className="hx-section-label">回复节奏（分条与防抖）</div>
        <div className="hx-card">
          <label className="hx-row">
            <span style={{ flex: 1 }}>
              <div className="hx-row-title">分条发送</div>
              <div className="hx-row-sub">把一段话拆成多条短消息依次发，长答案、代码块和列表不拆</div>
            </span>
            <input className="hx-switch" type="checkbox" checked={w.splitReply !== false}
              onChange={(e) => saveConfig({ splitReply: e.target.checked })} />
          </label>
          {w.splitReply !== false && (
            <SliderRow title="最多拆成几条" value={w.splitMax ?? 3} min={2} max={3} unit=" 条" onCommit={(n) => saveConfig({ splitMax: n })} />
          )}
          <div className="hx-row" style={{ flexDirection: 'column', alignItems: 'stretch', gap: 8 }}>
            <div>
              <div className="hx-row-title">连发合并（防抖）</div>
              <div className="hx-row-sub">对方连着发几句，攒成一批再跑一次模型，省钱也连贯</div>
            </div>
            <div className="hx-chip-row" style={{ marginTop: 0 }}>
              {([
                ['off', '关'],
                ['fast', '快 · 1s'],
                ['natural', '自然 · 2.5s'],
                ['steady', '稳 · 5s'],
              ] as const).map(([id, label]) => (
                <button
                  key={id}
                  type="button"
                  className={`hx-chip${(w.debounceMode || 'natural') === id ? ' active' : ''}`}
                  onClick={() => saveConfig({ debounceMode: id })}
                >
                  {label}
                </button>
              ))}
            </div>
          </div>
          <div className="hx-row" style={{ flexDirection: 'column', alignItems: 'stretch', gap: 8 }}>
            <div>
              <div className="hx-row-title">诊断日志级别</div>
              <div className="hx-row-sub">控制送进 logcat 与 LSPosed 文件的级别，默认 Warn（不影响面板流水）</div>
            </div>
            <div className="hx-chip-row" style={{ marginTop: 0 }}>
              {([
                [0, 'Debug'],
                [1, 'Info'],
                [2, 'Warn'],
                [3, 'Error'],
                [4, 'Off'],
              ] as const).map(([lv, label]) => (
                <button
                  key={lv}
                  type="button"
                  className={`hx-chip${(w.logLevel ?? 2) === lv ? ' active' : ''}`}
                  onClick={() => saveConfig({ logLevel: lv })}
                >
                  {label}
                </button>
              ))}
            </div>
          </div>
        </div>
        <div className="hx-section-label">免打扰与联网</div>
        <div className="hx-card">
          <label className="hx-row">
            <span>
              <div className="hx-row-title">夜间免打扰</div>
              <div className="hx-row-sub">该时段完全不回（含 @ 和拍一拍）</div>
            </span>
            <input className="hx-switch" type="checkbox" checked={w.quietOn !== false} onChange={(e) => saveConfig({ quietOn: e.target.checked })} />
          </label>
          <SliderRow title="静默开始" value={w.quietStart ?? 1} min={0} max={23} unit=" 时" onCommit={(n) => saveConfig({ quietStart: n })} />
          <SliderRow title="静默结束" value={w.quietEnd ?? 8} min={0} max={23} unit=" 时" onCommit={(n) => saveConfig({ quietEnd: n })} />
          <label className="hx-row">
            <span>
              <div className="hx-row-title">联网看世界</div>
              <div className="hx-row-sub">能搜必应、能查天气；关掉后模型拿不到这些工具</div>
            </span>
            <input className="hx-switch" type="checkbox" checked={w.webOn !== false} onChange={(e) => saveConfig({ webOn: e.target.checked })} />
          </label>
          <SliderRow title="每日联网次数上限" sub="0 表示不限" value={w.webDaily ?? 200} min={0} max={5000} onCommit={(n) => saveConfig({ webDaily: n })} />
          <label className="hx-row">
            <span>
              <div className="hx-row-title">天气数据源</div>
              <div className="hx-row-sub">{(w.weatherProvider ?? 'open-meteo') === 'wttr' ? 'wttr.in（免 Key，国外公益服务）' : 'Open-Meteo（免 Key，无需注册）'}</div>
            </span>
            <select
              value={w.weatherProvider ?? 'open-meteo'}
              onChange={(e) => saveConfig({ weatherProvider: e.target.value })}
              style={{ border: 0, background: 'transparent', color: 'var(--hx-accent)', fontSize: 13 }}
            >
              <option value="open-meteo">Open-Meteo</option>
              <option value="wttr">wttr.in</option>
            </select>
          </label>
          <label className="hx-row">
            <span>
              <div className="hx-row-title">群聊上下文</div>
              <div className="hx-row-sub">记住群里没点名我的最近发言，被 @ 时当作背景</div>
            </span>
            <input className="hx-switch" type="checkbox" checked={w.ambientOn !== false} onChange={(e) => saveConfig({ ambientOn: e.target.checked })} />
          </label>
          <SliderRow title="上下文最多几条" sub="0 为关闭，最多 20" value={w.ambientLines ?? 8} min={0} max={20} onCommit={(n) => saveConfig({ ambientLines: n })} />
          <label className="hx-row">
            <span>
              <div className="hx-row-title">群里引用我直接回</div>
              <div className="hx-row-sub">关掉后只有带 @ 或触发词才回，防群友引用吐槽时乱插嘴</div>
            </span>
            <input className="hx-switch" type="checkbox" checked={w.groupQuoteTrigger === true} onChange={(e) => saveConfig({ groupQuoteTrigger: e.target.checked })} />
          </label>
        </div>
        <div className="hx-section-label">主动与记忆</div>
        <div className="hx-card">
          <label className="hx-row">
            <span>
              <div className="hx-row-title">主动找人说话</div>
              <div className="hx-row-sub">静默够久后主动发一条；只对私聊白名单，连着两次没人回就停</div>
            </span>
            <input className="hx-switch" type="checkbox" checked={w.proactiveOn === true}
              onChange={(e) => saveConfig({ proactiveOn: e.target.checked })} />
          </label>
          {w.proactiveOn === true && (
            <div>
              <SliderRow title="静默多少分钟后开口" value={w.proactiveAfterMin ?? 90} min={10} max={1440} unit=" 分" onCommit={(n) => saveConfig({ proactiveAfterMin: n })} />
              <SliderRow title="每人每天最多几次" value={w.proactiveDaily ?? 2} min={0} max={10} unit=" 次" onCommit={(n) => saveConfig({ proactiveDaily: n })} />
              <SliderRow title="触发概率" value={w.proactiveChance ?? 30} min={0} max={100} unit="%" onCommit={(n) => saveConfig({ proactiveChance: n })} />
            </div>
          )}
        </div>
        <EmbeddingRows w={w} />
        <RemoteToolsRows w={w} />
      </SubPage>
    );
  }

  return <SafetyPage data={data} onBack={() => onSub('hub')} />;
}

function EmbeddingRows({ w }: { w: ControlData['wechat'] }) {
  const [model, setModel] = useState(w.embeddingModel ?? '');
  const [endpoint, setEndpoint] = useState(w.embeddingEndpoint ?? '');
  useEffect(() => {
    setModel(w.embeddingModel ?? '');
    setEndpoint(w.embeddingEndpoint ?? '');
  }, [w.embeddingModel, w.embeddingEndpoint]);
  return (
    <div>
      <div className="hx-section-label">记忆向量</div>
      <div className="hx-card">
        <div className="hx-row" style={{ flexDirection: 'column', alignItems: 'stretch', gap: 8 }}>
          <div>
            <div className="hx-row-title">向量模型</div>
            <div className="hx-row-sub">填 /embeddings 的模型名；留空则记忆只用关键词召回</div>
          </div>
          <input
            className="hx-input"
            value={model}
            placeholder="BAAI/bge-small-zh-v1.5"
            onChange={(e) => setModel(e.target.value)}
          />
          <div>
            <div className="hx-row-title">向量接口地址</div>
            <div className="hx-row-sub">留空则用主接口地址推导；例 https://sdansku.fun/embed/v1</div>
          </div>
          <input
            className="hx-input"
            value={endpoint}
            placeholder="https://..."
            onChange={(e) => setEndpoint(e.target.value)}
          />
          <button
            type="button"
            className="hx-btn-ok"
            style={{ padding: '10px 14px', borderRadius: 12 }}
            onClick={() => saveConfig({ embeddingModel: model.trim(), embeddingEndpoint: endpoint.trim() })}
          >
            保存向量设置
          </button>
        </div>
      </div>
    </div>
  );
}

function RemoteToolsRows({ w }: { w: ControlData['wechat'] }) {
  const [on, setOn] = useState(w.remoteToolsOn === true);
  useEffect(() => {
    setOn(w.remoteToolsOn === true);
  }, [w.remoteToolsOn]);
  const save = () => saveConfig({
    remoteToolsOn: on,
    remoteToolsUrl: 'http://127.0.0.1:38977',
    remoteToolsToken: w.remoteToolsToken ?? '',
  });
  return (
    <div>
      <div className="hx-section-label">本地工具箱</div>
      <div className="hx-card">
        <label className="hx-row">
          <span>
            <div className="hx-row-title">启用本机联网工具</div>
            <div className="hx-row-sub">
              调用手机上的 Ubuntu 工具箱，聊天记录留在手机 · {w.remoteToolsStatus || '未连接'}
            </div>
          </span>
          <input className="hx-switch" type="checkbox" checked={on}
            onChange={(e) => setOn(e.target.checked)} />
        </label>
        <div className="hx-row" style={{ flexDirection: 'column', alignItems: 'stretch', gap: 8 }}>
          <div>
            <div className="hx-row-title">本机服务地址</div>
            <div className="hx-row-sub">部署并启动「本地 Linux 运行时」后自动连接</div>
          </div>
          <div className="hx-input" style={{ opacity: 0.75 }}>http://127.0.0.1:38977</div>
          <button
            type="button"
            className="hx-btn-ok"
            style={{ padding: '10px 14px', borderRadius: 12 }}
            onClick={save}
          >
            保存本地工具箱设置
          </button>
        </div>
      </div>
    </div>
  );
}

function SubPage({ title, onBack, children }: { title: string; onBack: () => void; children: ReactNode }) {
  return (
    <div className="hx-shell jj-subpage">
      <div className="hx-toolbar">
        <button type="button" className="hx-icon-btn" aria-label="返回" onClick={onBack}>‹</button>
        <h1 className="hx-title" style={{ fontSize: 20, padding: 0, flex: 1 }}>{title}</h1>
      </div>
      <div className="hx-scroll">{children}</div>
    </div>
  );
}

function SafetyPage({ data, onBack }: { data: ControlData; onBack: () => void }) {
  const w = data.wechat;
  const [trigger, setTrigger] = useState(w.trigger);
  const [selfNames, setSelfNames] = useState(w.selfNames);
  const [admin, setAdmin] = useState(w.admin);
  const [cooldown, setCooldown] = useState(String(w.cooldown));
  const [quota, setQuota] = useState(String(w.quota));
  const [block, setBlock] = useState(w.blockWords);

  useEffect(() => {
    setTrigger(w.trigger);
    setSelfNames(w.selfNames);
    setAdmin(w.admin);
    setCooldown(String(w.cooldown));
    setQuota(String(w.quota));
    setBlock(w.blockWords);
  }, [w.trigger, w.selfNames, w.admin, w.cooldown, w.quota, w.blockWords]);

  const commit = (patch: Record<string, unknown>) => saveConfig(patch);

  return (
    <SubPage title="安全与指令" onBack={onBack}>
      <div className="hx-card" style={{ padding: '4px 0 12px' }}>
        <div className="hx-field">
          <label>群聊文字触发前缀</label>
          <input className="hx-input" value={trigger} onChange={(e) => setTrigger(e.target.value)} onBlur={() => commit({ trigger })} />
        </div>
        <div className="hx-field">
          <label>群聊 @ 识别别名{w.detectedNick ? `（已自动识别：${w.detectedNick}）` : ''}</label>
          <input className="hx-input" placeholder="逗号分隔，留空自动用微信昵称" value={selfNames} onChange={(e) => setSelfNames(e.target.value)} onBlur={() => commit({ selfNames })} />
        </div>
        <div className="hx-field">
          <label>管理员（格式：账号|真实发送者 wxid）</label>
          <input className="hx-input" placeholder="wxid_机器人账号|wxid_你本人" value={admin} onChange={(e) => setAdmin(e.target.value)} onBlur={() => commit({ admin })} />
          <div className="hx-row-sub">
            每条授权写成「机器人登录账号|发送者 wxid」，两者都要精确匹配才算数。
            旧版只填裸 wxid 或群 ID 的写法不再生效，需要按新格式重填；留空则任何人都不能执行管理命令。
          </div>
        </div>
        <div className="hx-field">
          <label>冷却秒数（0–3600）</label>
          <input className="hx-input" type="number" value={cooldown} onChange={(e) => setCooldown(e.target.value)} onBlur={() => commit({ cooldown: clamp(Number.parseInt(cooldown, 10) || 0, 0, 3600) })} />
        </div>
        <div className="hx-field">
          <label>每日配额（0–1000）</label>
          <input className="hx-input" type="number" value={quota} onChange={(e) => setQuota(e.target.value)} onBlur={() => commit({ quota: clamp(Number.parseInt(quota, 10) || 0, 0, 1000) })} />
        </div>
        <div className="hx-field">
          <label>内容安全屏蔽词（空格/逗号分隔；留空用内置词表，填 off 关闭）</label>
          <textarea className="hx-textarea" rows={3} value={block} onChange={(e) => setBlock(e.target.value)} onBlur={() => commit({ blockWords: block })} />
        </div>
      </div>
    </SubPage>
  );
}
