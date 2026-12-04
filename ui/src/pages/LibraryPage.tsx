import { useMemo, useState } from 'react';
import type { ControlData } from '../lib/control-types';
import { EmojiPanel } from '../EmojiPanel';
import { parseAllowTokens, talkerOf, displayTalker, contactsMap } from '../lib/control-utils';
import { showConfirm } from '../lib/confirm';
import { Tabs } from '../components/hyperos/Tabs';

type LibTab = 'emoji' | 'kb' | 'media' | 'backup';

export function LibraryPage({ data }: { data: ControlData }) {
  const native = window.Native;
  const [tab, setTab] = useState<LibTab>('emoji');
  const [kbQ, setKbQ] = useState('');
  const [kbA, setKbA] = useState('');
  const [mediaTag, setMediaTag] = useState('');
  const [pickFor, setPickFor] = useState<null | { kind: 'media' | 'emoji'; id: string; label: string }>(null);

  const allowTokens = useMemo(() => parseAllowTokens(data.wechat.allow), [data.wechat.allow]);
  const cmap = useMemo(() => contactsMap(data.contacts.items), [data.contacts.items]);

  const sendTo = async (kind: 'media' | 'emoji', id: string, label: string, talker: string) => {
    const name = displayTalker(talker, cmap);
    const ok = await showConfirm(`发送「${label}」到 ${name} ？`, { title: '试发到微信', confirmLabel: '发送' });
    if (!ok) return;
    if (kind === 'media') native?.testSendMediaImage?.(id, talker);
    else native?.sendEmoji?.(id, talker);
    setPickFor(null);
  };

  return (
    <div className="hx-scroll">
      <h1 className="hx-title">资料</h1>
      <p className="hx-subtitle">知识、素材、表情库与备份</p>
      <Tabs
        items={[
          { id: 'emoji', label: '表情' },
          { id: 'kb', label: '知识' },
          { id: 'media', label: '素材' },
          { id: 'backup', label: '备份' },
        ]}
        value={tab}
        onChange={setTab}
      />

      {tab === 'emoji' && (
        <EmojiPanel contacts={data.contacts.items} account={data.contacts.account} />
      )}

      {tab === 'kb' && (
        <>
          <div className="hx-section-label">导入资料</div>
          <div className="hx-card" style={{ padding: '12px 0 16px' }}>
            <div className="hx-row-sub" style={{ padding: '0 16px 12px' }}>
              支持 PDF 与 .docx Word，最多 20 MB / 20,000 字；按页码或段落分段并保留来源。扫描版 PDF 暂不支持 OCR。
            </div>
            <div className="hx-sheet-pad">
              <button type="button" className="hx-primary" onClick={() => native?.pickKnowledgeDocument?.()}>
                选择 PDF / Word 文件
              </button>
            </div>
          </div>
          <div className="hx-section-label">添加问答对</div>
          <div className="hx-card" style={{ padding: '12px 0 16px' }}>
            <div className="hx-field">
              <input className="hx-input" placeholder="问题 / 触发关键词（最多 200 字）" value={kbQ} onChange={(e) => setKbQ(e.target.value)} maxLength={200} />
            </div>
            <div className="hx-field">
              <textarea className="hx-textarea" placeholder="参考答案（最多 1000 字）" value={kbA} onChange={(e) => setKbA(e.target.value)} maxLength={1000} />
            </div>
            <div className="hx-sheet-pad">
              <button
                type="button"
                className="hx-primary"
                disabled={!kbQ.trim() || !kbA.trim()}
                onClick={() => {
                  native?.kbAdd?.(kbQ.trim(), kbA.trim());
                  setKbQ('');
                  setKbA('');
                }}
              >
                添加到知识库
              </button>
            </div>
          </div>
          <div className="hx-section-label">条目 · {data.kb.length}</div>
          <div className="hx-card">
            {data.kb.length === 0 ? (
              <div className="hx-empty">暂无知识条目，也可以在微信发 /加知识 问题|答案</div>
            ) : (
              data.kb.map((item) => (
                <div key={item.id} className="hx-row">
                  <div style={{ flex: 1, minWidth: 0 }}>
                    <div className="hx-row-title">{item.q}</div>
                    <div className="hx-row-sub">{item.a}</div>
                  </div>
                  <button
                    type="button"
                    className="hx-pill hx-danger-text"
                    onClick={async () => {
                      const ok = await showConfirm(`删除知识 #${item.id}「${item.q}」？`, { title: '删除知识', danger: true, confirmLabel: '删除' });
                      if (ok) native?.kbDelete?.(item.id);
                    }}
                  >
                    删除
                  </button>
                </div>
              ))
            )}
          </div>
        </>
      )}

      {tab === 'media' && (
        <>
          <div className="hx-section-label">添加图片素材</div>
          <div className="hx-card" style={{ padding: '12px 0 16px' }}>
            <div className="hx-field">
              <input className="hx-input" placeholder="图片标签/关键词（如：摸鱼表情、早安图）" value={mediaTag} onChange={(e) => setMediaTag(e.target.value)} />
            </div>
            <div className="hx-sheet-pad">
              <button
                type="button"
                className="hx-primary"
                onClick={() => {
                  native?.pickMediaImage?.(mediaTag.trim());
                  setMediaTag('');
                }}
              >
                从相册选图添加
              </button>
            </div>
          </div>
          <div className="hx-section-label">素材库 · {(data.media || []).length}</div>
          <div className="hx-card">
            {(data.media || []).length === 0 ? (
              <div className="hx-empty">暂无图片素材。添加后 AI 可调用 send_image(tag) 发图。</div>
            ) : (
              (data.media || []).map((m) => (
                <div key={m.id} className="hx-row">
                  <div style={{ flex: 1, minWidth: 0 }}>
                    <div className="hx-row-title">{m.tag}</div>
                    <div className="hx-row-sub">{Math.max(1, Math.round(m.bytes / 1024))} KB</div>
                  </div>
                  {allowTokens.length > 0 && (
                    <button type="button" className="hx-pill" onClick={() => setPickFor({ kind: 'media', id: m.id, label: m.tag })}>试发</button>
                  )}
                  <button
                    type="button"
                    className="hx-pill hx-danger-text"
                    onClick={async () => {
                      const ok = await showConfirm(`删除图片素材「${m.tag}」？`, { title: '删除素材', danger: true, confirmLabel: '删除' });
                      if (ok) native?.deleteMediaImage?.(m.id);
                    }}
                  >
                    删除
                  </button>
                </div>
              ))
            )}
          </div>
        </>
      )}

      {tab === 'backup' && (
        <div className="hx-card">
          <div className="hx-row">
            <span>
              <div className="hx-row-title">本机 SQLite 数据</div>
              <div className="hx-row-sub">长期记忆 {data.memoCount} 条 · 知识库 {data.kb.length} 条（升级自动无损迁移）</div>
            </span>
          </div>
          <button type="button" className="hx-row hx-row-btn" onClick={() => native?.exportBackup?.()}>
            <span>
              <div className="hx-row-title">导出备份 JSON</div>
              <div className="hx-row-sub">保存到 Download 等目录</div>
            </span>
            <span className="hx-chev">›</span>
          </button>
          <button type="button" className="hx-row hx-row-btn" onClick={() => native?.importBackup?.(false)}>
            <span>
              <div className="hx-row-title">合并恢复（跳过重复）</div>
              <div className="hx-row-sub">从备份文件补回缺失的记忆与知识</div>
            </span>
            <span className="hx-chev">›</span>
          </button>
          <button
            type="button"
            className="hx-row hx-row-btn"
            onClick={async () => {
              const ok = await showConfirm('覆盖恢复会先清空当前全部记忆与知识库，再导入备份，确认继续？', {
                title: '覆盖恢复',
                danger: true,
                confirmLabel: '覆盖导入',
              });
              if (ok) native?.importBackup?.(true);
            }}
          >
            <span>
              <div className="hx-row-title hx-danger-text">覆盖恢复（先清空再导入）</div>
              <div className="hx-row-sub">换机或回滚到指定备份快照</div>
            </span>
            <span className="hx-chev">›</span>
          </button>
        </div>
      )}

      {pickFor && (
        <div className="hx-mask" onClick={() => setPickFor(null)}>
          <div className="hx-sheet" onClick={(e) => e.stopPropagation()}>
            <div className="hx-sheet-handle" />
            <h3>选择试发对象</h3>
            <div className="hx-card" style={{ margin: '0 16px' }}>
              {allowTokens.map((tok) => {
                const u = talkerOf(tok);
                return (
                  <button key={tok} type="button" className="hx-row hx-row-btn" onClick={() => sendTo(pickFor.kind, pickFor.id, pickFor.label, u)}>
                    <span>
                      <div className="hx-row-title">{displayTalker(tok, cmap)}</div>
                      <div className="hx-row-sub">{u}</div>
                    </span>
                    <span className="hx-chev">›</span>
                  </button>
                );
              })}
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
