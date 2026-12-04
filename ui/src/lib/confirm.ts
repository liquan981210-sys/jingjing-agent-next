export type ConfirmOptions = {
  title?: string;
  message: string;
  confirmLabel?: string;
  cancelLabel?: string;
  danger?: boolean;
};

export type ConfirmRequest = ConfirmOptions & { resolve: (ok: boolean) => void };

let handler: ((req: ConfirmRequest) => void) | null = null;
const queued: ConfirmRequest[] = [];

export function bindConfirmHost(fn: ((req: ConfirmRequest) => void) | null) {
  handler = fn;
  if (fn) {
    while (queued.length) fn(queued.shift() as ConfirmRequest);
  }
}

export function showConfirm(message: string, opts: Omit<ConfirmOptions, "message"> = {}): Promise<boolean> {
  return new Promise((resolve) => {
    const req: ConfirmRequest = { message, ...opts, resolve };
    if (handler) handler(req);
    else queued.push(req);
  });
}
