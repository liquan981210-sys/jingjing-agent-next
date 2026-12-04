import { useEffect, useRef, useState } from 'react';
import { bindConfirmHost, type ConfirmRequest } from '../../lib/confirm';

export function ConfirmHost() {
  const [req, setReq] = useState<ConfirmRequest | null>(null);
  const waiting = useRef<ConfirmRequest[]>([]);

  useEffect(() => {
    bindConfirmHost((next) => {
      setReq((current) => {
        if (current) {
          waiting.current.push(next);
          return current;
        }
        return next;
      });
    });
    return () => bindConfirmHost(null);
  }, []);

  const close = (ok: boolean) => {
    const done = req;
    const queued = waiting.current.shift() || null;
    setReq(queued);
    done?.resolve(ok);
  };

  if (!req) return null;

  return (
    <div className="hx-mask center" role="dialog" aria-modal="true" onClick={() => close(false)}>
      <div className="hx-dialog" onClick={(e) => e.stopPropagation()}>
        <h3>{req.title || (req.danger ? '请确认' : '提示')}</h3>
        <p>{req.message}</p>
        <div className="hx-dialog-actions">
          <button type="button" className="hx-btn-quiet" onClick={() => close(false)}>
            {req.cancelLabel || '取消'}
          </button>
          <button type="button" className={`hx-btn-ok${req.danger ? ' danger' : ''}`} onClick={() => close(true)}>
            {req.confirmLabel || (req.danger ? '删除' : '确定')}
          </button>
        </div>
      </div>
    </div>
  );
}
