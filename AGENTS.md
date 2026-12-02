# Agent notes

You are running on an instabox sandbox, a Linux VM in the cloud. Nobody is at
its screen and it has no public address. Read ~/MACHINE.md for its ID, size,
what survives a stop, and the tools installed. Work in /data/workspace.

People watch this machine's desktop on the dashboard's Computer tab. While
it runs, browsers Playwright or Puppeteer launch from a new shell show there
(DISPLAY=:1, headed); INSTABOX_HEADLESS=1 keeps them headless.

## 共享账号与服务接口配置（脱敏模板 / Sanitized Template）

> 本文件是脱敏副本：所有真实账号、密码、授权令牌均已替换为占位符。
> 使用前请复制 `.env.example` 为 `.env`（权限 600），填入你自己的凭据。

### 1. 专属发信/收信邮箱 (Outlook)

- **邮箱地址**：`your-email@example.com`
- **登录密码**：`<YOUR_EMAIL_PASSWORD>`
- **密保辅助邮箱**：`your-backup@example.com`
- **会话持久化存储**：`data/email/session.json`
- **开箱即用命令行调用**：
  ```bash
  # 发送邮件
  send_email "收件人@example.com" "邮件主题" "邮件正文"

  # 查收最新邮件列表
  check_email
  ```
- **Node.js 模块引入**：
  ```javascript
  import { sendEmail } from './scripts/send_mail.js';
  import { getLatestEmails } from './scripts/check_inbox.js';
  ```

首次使用需先用 Playwright 登录邮箱并保存 `data/email/session.json`（脚本通过该
storageState 复用登录态，不在代码中保存密码）。

### 2. X (Twitter) 接管账号

- **账号用户名 (Handle)**：`@your_handle`
- **用户昵称**：`<YOUR_DISPLAY_NAME>`
- **登录邮箱**：`your-x-email@example.com`
- **登录密码**：`<YOUR_X_PASSWORD>`
- **Auth Token**：`<YOUR_X_AUTH_TOKEN>`
- **会话持久化存储**：`data/x_account/session.json`
- **开箱即用命令行调用**：
  ```bash
  # 自动发布推文
  x_post "Hello World from ZCode!"

  # 获取当前账号状态
  x_info
  ```
- **Node.js 模块引入**：
  ```javascript
  import { postTweet, getProfileInfo, getTimeline } from './scripts/x_action.js';
  ```

首次使用需先用 Playwright 登录 X 并保存 `data/x_account/session.json`；脚本只读取
该会话文件，不读取上面的授权令牌。

### 3. 实时共享浏览器（与 Android App 同步画面）

当用户要求打开网页、登录、点击、填写表单、读取网页内容或“看着你操作”时，**优先调用内置的浏览器协同脚本**，不要自行启动独立 Chromium / Playwright 进程（内置脚本复用 Bot HTTP API 的同一个浏览器会话，用户在手机 App「浏览器」页可实时观看并随时接管验证码/登录）：

```bash
# 打开网页（可省去 https://；支持 --profile 复用加密登录态档案，自动继承并同步 /proxy 网络代理）
node "${AGENT_BOT_BROWSER_HELPER:-scripts/browser-agent.mjs}" open --profile default https://example.com

# 读取页面正文、标题大纲与所有可见可交互元素（返回元素 index 编号、CSS selector 及坐标 x, y）
node "${AGENT_BOT_BROWSER_HELPER:-scripts/browser-agent.mjs}" snapshot

# 按元素 index / CSS 选择器精准点击、填表、上传 inbox/outbox 文件与多标签/登录态管理
node "${AGENT_BOT_BROWSER_HELPER:-scripts/browser-agent.mjs}" click-ref 1
node "${AGENT_BOT_BROWSER_HELPER:-scripts/browser-agent.mjs}" fill 2 "搜索词" --submit
node "${AGENT_BOT_BROWSER_HELPER:-scripts/browser-agent.mjs}" upload 3 inbox/doc.pdf
node "${AGENT_BOT_BROWSER_HELPER:-scripts/browser-agent.mjs}" downloads
node "${AGENT_BOT_BROWSER_HELPER:-scripts/browser-agent.mjs}" profile save default
node "${AGENT_BOT_BROWSER_HELPER:-scripts/browser-agent.mjs}" tabs
node "${AGENT_BOT_BROWSER_HELPER:-scripts/browser-agent.mjs}" tab new https://example.org
node "${AGENT_BOT_BROWSER_HELPER:-scripts/browser-agent.mjs}" screenshot
```

- 全部子命令：`open [--profile <name>] [url]`、`state`、`downloads`、`profiles`、`profile save [name]`、`profile delete <name>`、`snapshot [selector] [--max N]`、`elements [selector]`、`text [selector] [--max N]`、`navigate <url>`、`click-ref <index|selector> [left|right|middle]`、`fill <index|selector> <text> [--submit]`、`upload <index|selector> <file...>`、`click <x> <y> [left|right|middle]`、`type <text>`、`key <Enter|Backspace|Tab|Escape|...>`、`scroll <deltaY> [deltaX]`、`tabs`、`tab new [url]`、`tab <index>`、`tab close [index]`、`back`、`forward`、`reload`、`frame-rate <1-10>`、`takeover`、`screenshot`、`close`。
- 若需要把当前网页画面发给聊天用户，运行 `screenshot` 后在回复末尾另起一行附上 `[[image:outbox/文件名.jpg]]`。
- 若返回 `409` 提示当前由用户控制，仅在用户要求继续操作时执行 `takeover`；遇到登录密码或人机验证码时，请提示用户在 Android App「浏览器」页面点「接管」手动完成。

*全局共享配置文件为部署环境自定义，本项目副本不包含任何真实凭据。*
