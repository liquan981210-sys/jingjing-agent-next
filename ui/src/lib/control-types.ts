export interface ContactItem {
  u: string;
  n: string;
  g: boolean;
  r?: boolean;
}

export interface KbItem {
  id: number;
  q: string;
  a: string;
}

export interface MediaItem {
  id: string;
  tag: string;
  bytes: number;
}

export interface EmojiItem {
  md5: string;
  name?: string;
}

export interface InboxEntry {
  id: number;
  t: string;
  sender?: string;
  trigger?: string;
  ts: number;
  text: string;
  state: 'replied' | 'failed' | 'preview' | 'queued' | 'skip' | string;
  reason?: string;
  errorDetail?: string;
  reply?: string;
  model?: string;
  src?: string;
  promptTokens?: number;
  completionTokens?: number;
  totalTokens?: number;
  durationMs?: number;
  tools?: string[];
  sendStatus?: string;
}

export interface StreamLogItem {
  seq: number;
  t: string;
  lv: 'Info' | 'Warn' | 'Error' | string;
  text: string;
}

export interface LogStats {
  day?: string;
  todayPrompt?: number;
  todayCompletion?: number;
  todayTotal?: number;
  todayOk?: number;
  todayFail?: number;
  todaySkip?: number;
  todayCalls?: number;
  totalPrompt?: number;
  totalCompletion?: number;
  totalTotal?: number;
  totalOk?: number;
  totalFail?: number;
  totalSkip?: number;
  totalCalls?: number;
}

export interface Skill {
  id: string;
  name: string;
  desc: string;
  type: 'prompt' | 'shell';
  body: string;
  enabled: boolean;
}

export interface ControlData {
  wechat: {
    enabled: boolean;
    fastMode?: boolean;
    autoSend: boolean;
    image: boolean;
    voice?: boolean;
    ttsReply?: boolean;
    emoji?: boolean;
    pat?: boolean;
    patBack?: boolean;
    keepAlive?: boolean;
    quoteReply?: boolean;
    allow: string;
    trigger: string;
    selfNames: string;
    admin: string;
    cooldown: number;
    patBackChance?: number;
    replyChance?: number;
    replyDelayMin?: number;
    replyDelayMax?: number;
    splitReply?: boolean;
    splitMax?: number;
    debounceMode?: 'off' | 'fast' | 'natural' | 'steady' | string;
    logLevel?: number;
    quietOn?: boolean;
    quietStart?: number;
    quietEnd?: number;
    webOn?: boolean;
    webDaily?: number;
    weatherProvider?: string;
    weatherKeySet?: boolean;
    ambientOn?: boolean;
    ambientLines?: number;
    groupQuoteTrigger?: boolean;
    emojiSendChance?: number;
    emojiSendFallback?: boolean;
    emojiSendDebug?: boolean;
    proactiveOn?: boolean;
    proactiveAfterMin?: number;
    proactiveDaily?: number;
    proactiveChance?: number;
    embeddingModel?: string;
    embeddingEndpoint?: string;
    remoteToolsOn?: boolean;
    remoteToolsUrl?: string;
    remoteToolsToken?: string;
    remoteToolsStatus?: string;
    quota: number;
    blockWords: string;
    connected: boolean;
    wxver: string;
    detectedNick: string;
    state: string;
    lastChat: string;
    preview: string;
    previewSession: string;
    inbox?: InboxEntry[];
    inboxDelta?: InboxEntry[];
    inboxReset?: boolean;
    logStats?: LogStats;
    syncHeartbeatSec?: number;
    chatRules: string;
  };
  skillShellOn?: boolean;
  skillRootfs?: string;
  tools?: { name: string; label?: string; desc: string; on: boolean }[];
  contacts: {
    account: string;
    updatedAt: number;
    items: ContactItem[];
  };
  kb: KbItem[];
  media?: MediaItem[];
  emoji?: EmojiItem[];
  skills?: Skill[];
  memoCount: number;
  model: {
    ready: boolean;
    model: string;
    endpoint: string;
    hasBackup: boolean;
    backupModel: string;
    hasToken: boolean;
    hasStt?: boolean;
    hasTts?: boolean;
    appVersion: string;
  };
}
