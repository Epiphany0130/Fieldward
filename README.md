# 循职 Fieldward

面向准备实习或校招的大学生的求职工作台。当前桌面版的功能和验收记录见[产品规格](openspec/changes/redesign-mvp/specs)及[桌面验收](docs/superpowers/plans/fieldward-mvp-acceptance-results.md)。

## 打开电脑端系统

打开 [Fieldward 工作台](http://127.0.0.1:5180/)，使用已有邮箱登录，或在[注册页](http://127.0.0.1:5180/register)创建学生账号。Mac 上也可双击仓库根目录的 **打开 Fieldward.command**。服务已运行时直接打开网页；冷启动时会启动本地 API、Web 和语音服务。需要重新连接数据库时，SSH 会通过终端提示登录。冷启动的终端保持打开即可。

### 搭建相同的桌面环境

桌面语音宿主为 Apple Silicon Mac，使用 Python 3.11、Java 21、Maven、Node.js 22.12+ 和系统中文声音。Web、API 和录音处理都运行在本机，业务数据使用服务器上的 PostgreSQL 17 和 pgvector。首次配置在项目根目录放置私有 `.env`，字段见 `.env.example`。MiMo 使用小米中国大陆按量 API。

```sh
python3.11 -m venv .fieldward-runtime/venv
.fieldward-runtime/venv/bin/python -m pip install -r realtime-service/requirements-desktop.txt
python3 scripts/install-desktop-voice.py
mvn -f api/pom.xml -DskipTests package
npm --prefix web ci
npm --prefix web run build
python3 scripts/start-desktop.py --connect-db --open-browser
```

若已有配置文件或 SSH 转发端口，可在首次启动时传入 `--env-file <配置文件>` 和 `--db-port <本地转发端口>`。启动器只在项目的私有运行目录记录路径及端口，模型密钥只交给后端。默认网页地址为 `http://127.0.0.1:5180`，接口健康检查为 [GET /api/health](http://127.0.0.1:5180/api/health)。

### Mentor 遗忘

在普通学生的主对话告诉 Mentor 想忘掉哪些资料。选择具体记录后预览范围，可以取消，也可以确认一次。确认会重新核对归属、引用和预览后的更改；当前简历、在用业务记录或另有未选副本的内容会说明保留原因。附件和历史版本的处理范围以确认页列出的实际对象为准。

## 账号入口

- 学生在 [注册页](http://127.0.0.1:5180/register) 用邮箱和密码注册，然后登录。刷新可恢复 PostgreSQL 中的会话。
- 管理员使用同一个 [登录页](http://127.0.0.1:5180/login)，登录后进入 [用户管理中心](http://127.0.0.1:5180/admin/users)，可以搜索、分页查看以及停用或恢复学生账号。停用会使已登录的学生会话失效。
- 首次初始化管理员时，在 `.env` 中填写 `FIELDWARD_ADMIN_EMAIL` 和 `FIELDWARD_ADMIN_PASSWORD`，再启动 API。初始密码至少 12 个字符且最多 72 字节。已有管理员重启时沿用原密码。
- 本地 HTTP 在 `.env` 中设 `FIELDWARD_SECURE_COOKIE=false`。HTTPS 环境使用默认的 `true`。所有写请求先从 `GET /api/auth/csrf` 获取本会话的令牌。

## 简历制作

学生首次登录进入 [简历制作页](http://127.0.0.1:5180/resume/edit)。填写姓名和学校即可点击「创建简历」，经历、技能和联系方式可以稍后补充。首次提交会保存正式简历并创建 Mentor 主对话，随后进入职业方向选择。编辑器提供可添加和调整顺序的栏目、实时 A4 预览、缩放及版式设置。栏目顺序、版式和间距会随草稿保存。点击「保存草稿」可暂存未完成的内容，重新登录后继续编辑。提交会保存当前草稿的独立版本，重复提交同一份草稿会返回同一版本。

已有简历可点击「上传已有简历」，选择或拖入 5 MB 以内的 PDF 或 Word（.docx）。在「查看成稿」可阅读提取出的文字和下载原件。扫描版 PDF 可通过下载原件查看，工作台的「上传新版本」可保存后续修改。

个人信息可补充求职意向、联系方式和照片，教育支持多段记录。经历与技能条目可排序，选填栏目可重命名和隐藏。三种简历版式支持字体、主题色、页眉对齐及 A4 边距设置。提交后点击「查看成稿」可浏览已提交版本，并通过浏览器打印或存为 PDF。

## 求职方向与 Mentor

首次提交简历后，可以选择平台维护的求职方向，也可以选「开始探索与通用学习」，先从感兴趣的话题和 Mentor 聊起。选择方向后，MiMo 根据当前简历给出初评。诊断前可以浏览方向的基础课程，完成当前方向诊断后才显示个人学习路线。报告汇总回答要点、待验证能力和建议任务。可以按推荐顺序学习，也可以自己选课，再用一道新题核验。[职业方向与诊断规格](openspec/changes/redesign-mvp/specs/career-diagnosis/spec.md)

在主对话中说「我想换到数据工程」，Mentor 会先比较新旧路线，说明已有能力能沿用多少、需要补哪些知识。点击「确认切换」才会更新目标。岗位市场可以跨方向浏览、收藏并选择简历版本前往来源网站。诊断后，岗位页面会根据可核验的能力和项目证据更新估算，未验证项会单独显示。

在工作台进入方向诊断或模拟面试，可使用自己的简历和本轮回答。桌面麦克风的录音在本机转成文字并提取要点，学生可修改后提交；视频只在本机预览和评估画面。MiMo 根据简历、方向或岗位与确认的要点进行追问。系统朗读问题，报告记录要点、反馈和待验证项。知识点旁聊也可切换为电话或视频讲练。

在项目根目录的 `.env` 设置按量付费的 `MIMO_API_KEY`，重启 API 后即可与 Mentor 对话。默认模型是 `mimo-v2.6-pro`，使用小米官方按量 `https://api.xiaomimimo.com/v1/chat/completions`。项目配置可用 `FIELDWARD_MENTOR_ENDPOINT` 与 `FIELDWARD_MENTOR_MODEL` 覆盖。每轮先保存学生消息，再通过 SSE 返回增量内容。完整回复提交后才进入历史。打开工作台可以恢复历史，失败时可重试同一条学生消息。

在工作台点击「复盘当前简历」即可让 Mentor 依据正式版本提问，也可以直接指定版本号或文件名。可按话题创建旁聊，主对话和旁聊各自保留记录、共用记忆和资料。Mentor 会自动保存符合提取规则的学生原话，例如明确说出的目标、参与经历、偏好或「请记住」指令。学生可通过「查看成稿」核对简历版本、下载原件，并从回复中的资料引用查看相关来源。长期记忆由 Mentor 在后台整理。

对话保存在 PostgreSQL。模型请求使用当前线程近期消息及检索出的相关旧对话、简历和文件。检索采用中文双字词和英文词索引。正式简历发给模型前去掉排版和照片，并遮盖常见联系方式。Mentor 会标注扫描件识别文本和缺失资料。

要启用扫描 PDF 的本地识别，先安装带 `chi_sim` 和 `eng` 语言包的 Tesseract，例如 macOS 上的 `brew install tesseract-lang`，再将 `FIELDWARD_OCR_ENABLED=true` 写入 `.env` 并重启 API。识别任务以账号和文件摘要去重，处理没有文本层的 PDF 的前 10 页。原件始终可以下载核对。[Tesseract 安装说明](https://tesseract-ocr.github.io/tessdoc/Installation.html)

AI 供应商用量记录在 `ai_provider_calls`：每次调用创建独立记录，收到完整且一致的 token 计数后标记 KNOWN；缺失、连接中断或进程退出时保留 UNKNOWN。记录与业务事务分开，不含提示词或响应内容；有上下文的调用会记录账号、操作和积分预留关联，旧记录可能没有这些关联。流式接口未保证返回用量，UNKNOWN 不代表零用量。

官方 MiMo V2.6 Pro 按量调用若返回有效缓存命中数，记录按可配置人民币标准价计算的未折扣估算及费率快照；缓存数缺失时金额未知。该估算不是实际账单，不能作为逐用户结算依据；供应商的折扣、赠金和按日账单仍需另行核对。现有按操作固定积分规则未更改。[费率来源与对账限制](docs/superpowers/plans/mimo-usage-and-billing-evidence.md)

### Public job source

The default configuration includes the public [WeRide](https://jobs.lever.co/weride) and [Veeva](https://jobs.lever.co/veeva) Lever boards. The importer selects postings whose title and source category suggest an early-career technical role in English or Chinese. It retains all source locations and does not infer a country from a city name; listings may include roles outside China, so check location and eligibility in the original listing. Keyword selection can miss relevant roles, and compensation and availability also require verification. Available country, workplace type, team, department and employment category text are retained. Set `FIELDWARD_LEVER_CHINA_ENABLED=false` to disable both boards. Each board is fetched independently and capped at eleven 100-posting pages; a failed or oversized read leaves its previous data for verification rather than claiming closure.

For a network that requires a proxy, set `FIELDWARD_LEVER_HTTP_PROXY` to its HTTP address (for example, `http://127.0.0.1:7890`) and restart the API. Only the public Lever postings client uses this setting. Proxy addresses with embedded credentials are rejected.

Set `FIELDWARD_LEVER_WING_ENABLED=true` to enable the public [Wing Assistant Lever board](https://jobs.lever.co/getwingapp). Lever's [Postings API documentation](https://github.com/lever/postings-api) states that published postings are publicly viewable and may be scraped by third parties. The adapter reads at most eleven pages of 100 postings per hourly sync and includes titles mentioning internships, graduates, or campus; each result links back to the original listing. It fetches listings rather than a change feed. Jobs absent from a successful board read are marked for verification, not closed, because Lever does not guarantee that a short page is a complete snapshot. Listings also need verification when they have not been seen for two hours. Users can check the original listing, and administrators can remove outdated listings. The board and its vacancies can change, so verify fit and current availability before use.

Each successful Lever read compares the posting ID, title, requirements, and source link with the latest stored version. Identical postings refresh their verification time in a batch and keep their existing match results. Conflicting copies of one posting across pages abort that read. Run `mvn -f api/pom.xml -Dtest=LeverSnapshotSyncTest,LeverJobSourceTest test` to replay paginated HTTP responses against an isolated PostgreSQL database.
