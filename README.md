# 鲸鲸智能体 · JingJing Agent（重写版）

一台手机里的微信侧 Agent 模块：以 LSPosed 模块注入微信进程，自己接模型、自己存取记忆、自己收发消息，全部计算在本机完成。

本仓库是**重新整理**的实现，代码围绕五个设计支柱展开，文档逐条说明"为什么这么做、边界在哪、怎么验"。

## 五个设计支柱

| 编号 | 名称 | 一句话 |
|---|---|---|
| P0 | 静态前缀缓存 | system 逐字节稳定，动态资料全部挪到 user 尾部，命中服务商的前缀缓存 |
| P1 | 文档发送 | 结构化工具 `send_document`，经本地桥把内容交给微信进程，用自己的原生发送入口投递 |
| P2 | 结构化交付 | `send_messages(bubbles[])` / `no_reply` 取代"模型裸文本直接发"，未交付自动补收尾轮 |
| P3 | 权限冻结 | 入队时按真实发送者 wxid 算一次管理员快照，工具表按快照分级 |
| P4 | 文档接收 | 捕获文件消息、定位落盘位置、解析文本；拿不到本体时明确告诉用户该怎么做 |
| P5 | 诊断开关 | 排查用的日志集中到一个配置键，默认关 |

## 能力一览

- **收发**：文本（支持多气泡）、图片、表情、语音、文件（发送结构化、接收解析）
- **工具**：时间/计算、记忆与知识库、文件读写、联网搜索与网页读取、天气、B 站、聊天历史、群成员、拍一拍、@人、撤回、发图、生图、发表情、发文档、本地技能
- **群聊**：显式触发（@ / 引用 / 拍一拍）与未点名旁听，按策略决定是否接话
- **权限**：管理员（`wechat_admin` 名单）与普通成员两档；门禁基于真实 wxid，不看昵称
- **记忆**：滚动对话历史 + 长期记忆条 + 知识库

## 运行前提

| 项 | 要求 |
|---|---|
| 系统 | Android 11+ |
| 权限 | Root（Magisk / KernelSU / APatch 任一） |
| 框架 | Zygisk + LSPosed（模块入口 `fun.sdansku.jingjing.WechatHook`） |
| 微信 | 8.0.79（版本不匹配时模块 **fail-closed 直接停用**） |
| 模型 | 任意 OpenAI 兼容 `chat/completions`，需支持 function tools |

## 安装

1. 安装 APK，在 LSPosed 里启用模块并勾选**微信**作用域
2. 首次打开 App，配置模型地址与密钥、白名单会话、管理员名单
3. 重启微信；模块日志出现 `消息方法挂载数量 9` 与 `已连接本地桥 127.0.0.1:38999` 即注入成功

## 构建

离线链路，不依赖 Gradle：

```bash
# 依赖：android.jar、xposed-api.jar、pdfbox-android 的 classes.jar、r8（D8）、aapt2、apksigner
sh build.sh
```

脚本按 `javac → D8 → aapt2 compile/link → 签名` 顺序执行，产物在 `dist/`。
仓库不包含 `assets/rootfs-ubuntu.tar.xz`（约 18 MB，用于本地 Linux 工具箱），需要时自行放入。

## 目录

```
src/main/java/fun/sdansku/jingjing/
  WechatHook.java        微信侧入口：注入、消息捕获、出站发送
  HookCapture.java       入站总闸：类型分流、引用/文件/拍一拍
  HookLink.java          本地桥下行帧分发
  HookQuery.java         本地库查询、附件读取
  HookImageSend.java     图片/媒体出站（含 CDN 初始化）
  HookFile.java          发送文档：落盘 + 原生发送
  BridgeServer.java      127.0.0.1:38999 桥（token 鉴权）
  MessagePipeline.java   入站策略：白名单/去重/群判定/冷却
  ReplyEngine.java       任务队列
  ReplyTurn.java         一轮任务的装配与收尾
  ReplyPreparation.java  上下文与门禁准备
  ReplyModel.java        模型调用与主备切换
  ModelClient.java       提示词装配、工具循环、usage 统计
  ToolRegistry.java      工具声明与能力判定
  ToolGroupRegistry.java 工具分组（core / media / wechat / files / ubuntu）
  ReplyToolActions.java  工具动作实现
  ReplyDelivery.java     出站：结构化优先，裸文本兜底
  ReplyBoundaryHost.java 身份门禁 + 管理员快照
  Diag.java              诊断日志开关
```

## 文档

- [docs/01-架构.md](docs/01-架构.md)：进程、桥、数据流
- [docs/02-提示词与缓存.md](docs/02-提示词与缓存.md)：静态前缀怎么拼、动态资料放哪
- [docs/03-工具与权限.md](docs/03-工具与权限.md)：工具表、分组、管理员分级
- [docs/04-文档收发.md](docs/04-文档收发.md)：发送链路与接收现实
- [docs/05-诊断与构建.md](docs/05-诊断与构建.md)：日志开关、离线构建、版本适配
- [docs/06-房间隔离.md](docs/06-房间隔离.md)：一个会话一个房间、知识库按 scope、面板群聊窗口

## 安全边界（有意为之）

- 版本不匹配即停用；token 缺失即拒连
- 桥只绑回环，token 常数时间比较
- API Key 用 AndroidKeyStore 加密，不落明文
- 门禁判定只用真实 wxid：群昵称、引用文本、消息正文都不能冒充身份
- 出站前二次校验身份与白名单；生成超时（默认 80 秒）放弃发送

## 已知限制

- 强依赖微信 8.0.79 的混淆名（如 `k0.D`、`pa0.w`），升级需重新定位（方法见 docs/05）
- 收到的文件若未"保存到手机"，模块读不到本体（微信只做在线预览），会明确提示用户保存