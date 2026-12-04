import type { ContactItem } from './control-types';

export function parseAllowTokens(raw: string): string[] {
  return raw.trim().split(/[\s,，]+/).map((x) => x.trim()).filter(Boolean);
}

export function talkerOf(token: string): string {
  const bar = token.lastIndexOf('|');
  return bar >= 0 ? token.slice(bar + 1) : token;
}

export type RuleEntry = { mode: string; persona: string };

export function parseRules(raw: string): Record<string, RuleEntry> {
  try {
    const obj = JSON.parse(raw || '{}');
    if (obj && typeof obj === 'object') return obj as Record<string, RuleEntry>;
  } catch {}
  return {};
}

export function modeLabel(mode: string): string {
  if (mode === 'auto') return '自动发送';
  if (mode === 'preview') return '仅预览';
  if (mode === 'off') return '静音';
  return '跟随全局';
}

export function displayTalker(raw: string, contacts: Map<string, ContactItem>): string {
  const t = talkerOf(raw);
  const hit = contacts.get(t);
  if (hit) return (hit.g ? '群 · ' : '') + hit.n;
  return t;
}

export function contactsMap(items: ContactItem[]): Map<string, ContactItem> {
  const m = new Map<string, ContactItem>();
  for (const c of items) m.set(c.u, c);
  return m;
}

export function clamp(n: number, min: number, max: number): number {
  return Math.max(min, Math.min(max, n));
}

export function saveConfig(patch: Record<string, unknown>) {
  window.Native?.saveWechatConfig?.(JSON.stringify(patch));
}
