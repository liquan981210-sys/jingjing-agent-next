import { useEffect, useState } from 'react';
import type { ControlData, Skill } from '../lib/control-types';
import { showConfirm } from '../lib/confirm';

export function SkillsPage({
  data,
  onSubChange,
}: {
  data: ControlData;
  onSubChange?: (sub: 'safety') => void;
}) {
  const native = window.Native;
  const [list, setList] = useState<Skill[]>(Array.isArray(data?.skills) ? data.skills : []);
  const [shellOn, setShellOn] = useState<boolean>(!!data?.skillShellOn);
  const [rootfs, setRootfs] = useState<string>(data?.skillRootfs || '');
  const [linuxMsg, setLinuxMsg] = useState<string>('');
  const [editing, setEditing] = useState<Skill | null>(null);
  const [dirty, setDirty] = useState(false);

  useEffect(() => {
    if (!dirty) {
      setList(Array.isArray(data?.skills) ? data.skills : []);
      setShellOn(!!data?.skillShellOn);
      setRootfs(data?.skillRootfs || '');
    }
  }, [data?.skills, data?.skillShellOn, data?.skillRootfs, dirty]);

  useEffect(() => {
    const onLinux = (e: Event) => {
      const msg = (e as CustomEvent<string>).detail;
      if (typeof msg === 'string') setLinuxMsg(msg);
    };
    window.addEventListener('jingjing-linux', onLinux);
    native?.linuxOp?.('probe');
    return () => window.removeEventListener('jingjing-linux', onLinux);
  }, []);

  const commit = (next: Skill[]) => {
    setList(next);
    setDirty(true);
    try {
      native?.saveSkills?.(JSON.stringify(next));
    } catch {}
    setTimeout(() => setDirty(false), 1200);
  };

  const toggle = async (id: string, on: boolean) => {
    if (on && !shellOn) {
      const item = list.find((s) => s.id === id);
      if (item && item.type === 'shell') {
        await showConfirm('先打开上面的「允许执行命令」，才能启用命令类技能。', {
          title: '无法启用',
          confirmLabel: '知道了',
          cancelLabel: '关闭',
        });
        return;
      }
    }
    commit(list.map((s) => (s.id === id ? { ...s, enabled: on } : s)));
  };

  const remove = async (id: string) => {
    const ok = await showConfirm('删除这个技能？', { title: '删除技能', danger: true, confirmLabel: '删除' });
    if (!ok) return;
    commit(list.filter((s) => s.id !== id));
  };

  const saveEdit = async (item: Skill) => {
    const id = item.id.trim().toLowerCase().replace(/[^a-z0-9_-]/g, '');
    if (!id) {
      await showConfirm('id 只能用小写字母、数字、下划线、连字符。', {
        title: '格式不对',
        confirmLabel: '知道了',
        cancelLabel: '关闭',
      });
      return;
    }
    const exists = list.some((s) => s.id === id);
    const next = exists ? list.map((s) => (s.id === id ? { ...item, id } : s)) : [...list, { ...item, id }];
    if (next.length > 20) {
      await showConfirm('最多保留 20 个技能。', {
        title: '已达上限',
        confirmLabel: '知道了',
        cancelLabel: '关闭',
      });
      return;
    }
    commit(next);
    setEditing(null);
  };

  const linuxBtns: { op: string; label: string; primary?: boolean }[] = [
    { op: 'probe', label: '刷新状态' },
    { op: 'provision', label: '部署 Ubuntu', primary: true },
    { op: 'start', label: '挂载启动' },
    { op: 'stop', label: '停止' },
    { op: 'repair', label: '修复工具箱' },
    { op: 'clean', label: '清 apt 缓存' },
  ];

  return (
    <div>
      <div className="hx-section-label">本地 Linux 运行时</div>
      <div className="hx-card">
        <div className="hx-row" style={{ flexDirection: 'column', alignItems: 'stretch', gap: 10 }}>
          <div className="hx-row-sub" style={{ whiteSpace: 'pre-wrap', marginTop: 0 }}>
            {linuxMsg || '正在读取 Linux 状态…'}
          </div>
          <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 8 }}>
            {linuxBtns.map((b) => (
              <button
                key={b.op}
                type="button"
                className={b.primary ? 'hx-primary' : 'hx-pill'}
                style={b.primary ? { padding: '9px 12px', fontSize: 13 } : { padding: '9px 12px' }}
                onClick={() => native?.linuxOp?.(b.op)}
              >
                {b.label}
              </button>
            ))}
          </div>
        </div>
      </div>

      <div className="hx-section-label">命令执行环境</div>
      <div className="hx-card">
        <label className="hx-row">
          <span style={{ flex: 1 }}>
            <div className="hx-row-title">允许执行命令</div>
            <div className="hx-row-sub">打开后，命令类技能才交给模型调用；只有管理员本人 wxid 能触发。</div>
          </span>
          <input
            className="hx-switch"
            type="checkbox"
            checked={shellOn}
            onChange={(e) => {
              const v = e.target.checked;
              setShellOn(v);
              native?.setSkillShell?.(v, rootfs);
            }}
          />
        </label>
        <div className="hx-row" style={{ flexDirection: 'column', alignItems: 'stretch', gap: 8 }}>
          <div>
            <div className="hx-row-title">Linux 根目录（留空 = 直接用 Android shell）</div>
            <div className="hx-row-sub">
              部署 Ubuntu 后默认自动填好；填了走 chroot，留空走 su -c（均需 root）。
            </div>
          </div>
          <input
            className="hx-input"
            value={rootfs}
            placeholder="/data/local/linux/chroot-linux-ubuntu"
            onChange={(e) => setRootfs(e.target.value)}
            onBlur={() => native?.setSkillShell?.(shellOn, rootfs)}
          />
          {onSubChange ? (
            <div>
              <span className="hx-row-sub" style={{ display: 'inline' }}>
                管理员 wxid 在「安全与指令」里设置。群 ID 不会给群成员技能权限；未设时命令技能不可触发。
              </span>
              <button
                type="button"
                className="hx-pill"
                style={{ marginLeft: 8, padding: '4px 10px', fontSize: 12 }}
                onClick={() => onSubChange('safety')}
              >
                去设置
              </button>
            </div>
          ) : null}
        </div>
      </div>

      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
        <div className="hx-section-label">技能列表 · {list.length}/20</div>
        <button
          type="button"
          className="hx-pill"
          onClick={() => setEditing({ id: '', name: '', desc: '', type: 'prompt', body: '', enabled: false })}
        >
          ＋ 新增技能
        </button>
      </div>
      <div className="hx-card">
        {list.length === 0 ? (
          <div className="hx-empty">还没有技能。点右上角「新增技能」添加一个，比如 prompt 类或命令类。</div>
        ) : (
          list.map((s) => (
            <div className="hx-row" key={s.id}>
              <div style={{ flex: 1, minWidth: 0 }}>
                <div className="hx-row-title">
                  {s.name || s.id}
                  <span className="hx-tag" style={{ marginLeft: 6 }}>{s.type}</span>
                </div>
                <div className="hx-row-sub" style={{ wordBreak: 'break-all' }}>
                  {s.desc || s.body.slice(0, 60) || '（无描述）'}
                </div>
                <div className="hx-row-sub" style={{ opacity: 0.7 }}>id: {s.id}</div>
              </div>
              <div style={{ display: 'flex', gap: 6, alignItems: 'center', flexShrink: 0 }}>
                <input
                  className="hx-switch"
                  type="checkbox"
                  checked={s.enabled}
                  onChange={(e) => toggle(s.id, e.target.checked)}
                />
                <button type="button" className="hx-pill" style={{ padding: '5px 10px', fontSize: 12 }} onClick={() => setEditing(s)}>
                  改
                </button>
                <button type="button" className="hx-pill hx-danger-text" style={{ padding: '5px 10px', fontSize: 12 }} onClick={() => remove(s.id)}>
                  删
                </button>
              </div>
            </div>
          ))
        )}
      </div>

      {editing && (
        <div className="hx-card" style={{ padding: '12px 0 16px' }}>
          <div className="hx-row-title" style={{ padding: '0 16px 8px' }}>
            {list.some((s) => s.id === editing.id) ? '编辑技能' : '新增技能'}
          </div>
          <div className="hx-field">
            <label>id（小写字母、数字、_ -）</label>
            <input className="hx-input" value={editing.id} onChange={(e) => setEditing({ ...editing, id: e.target.value })} />
          </div>
          <div className="hx-field">
            <label>名称</label>
            <input className="hx-input" value={editing.name} onChange={(e) => setEditing({ ...editing, name: e.target.value })} />
          </div>
          <div className="hx-field">
            <label>描述（给模型看，说清什么时候用）</label>
            <input className="hx-input" value={editing.desc} onChange={(e) => setEditing({ ...editing, desc: e.target.value })} />
          </div>
          <div className="hx-field">
            <label>类型</label>
            <div className="hx-chip-row" style={{ marginTop: 0 }}>
              {(['prompt', 'shell'] as const).map((t) => (
                <button
                  key={t}
                  type="button"
                  className={`hx-chip${editing.type === t ? ' active' : ''}`}
                  onClick={() => setEditing({ ...editing, type: t })}
                >
                  {t === 'prompt' ? '提示片段' : '命令'}
                </button>
              ))}
            </div>
          </div>
          <div className="hx-field">
            <label>{editing.type === 'shell' ? '命令模板（用 {args} 占位参数）' : '提示内容（启用后注入系统提示）'}</label>
            <textarea
              className="hx-textarea"
              rows={6}
              value={editing.body}
              onChange={(e) => setEditing({ ...editing, body: e.target.value })}
            />
          </div>
          <label className="hx-row">
            <span>
              <div className="hx-row-title">启用</div>
              <div className="hx-row-sub">命令类还需要上面的总闸打开</div>
            </span>
            <input
              className="hx-switch"
              type="checkbox"
              checked={editing.enabled}
              onChange={(e) => setEditing({ ...editing, enabled: e.target.checked })}
            />
          </label>
          <div className="hx-sheet-pad" style={{ display: 'flex', gap: 8, marginTop: 8 }}>
            <button type="button" className="hx-primary" style={{ flex: 1 }} onClick={() => saveEdit(editing)}>
              保存技能
            </button>
            <button type="button" className="hx-pill" style={{ padding: '12px 16px' }} onClick={() => setEditing(null)}>
              取消
            </button>
          </div>
        </div>
      )}
    </div>
  );
}
