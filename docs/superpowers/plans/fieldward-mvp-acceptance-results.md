# Fieldward MVP acceptance results

## 可直接使用的电脑端版本

在运行项目的 Mac 打开 [工作台](http://127.0.0.1:5180/) 或[注册](http://127.0.0.1:5180/register)。关闭服务后可双击项目中的 `打开 Fieldward.command` 再启动。程序运行在本机，业务数据在项目服务器原 PostgreSQL 数据库。升级前已备份该库，Flyway 已应用到 V67。

验收通过普通学生页面，使用自行上传的虚构项目简历、按量 MiMo 和服务器数据库。Chrome 虚拟麦克风向实际本机识别服务提供中文录音。测试覆盖用户核对要点、自适应追问、诊断报告与个人路线、按题复习的面经、SQL 文字旁聊和独立核验。岗位列表显示两条来自已授权来源的在招岗位记录；DOCX 上传型简历已能正常用于岗位分析。正式网页复验的 SQL 旁聊得到完整的模型讲解与三道练习，已同时确认浏览器显示、会话回合完成以及供应商用量。

19 次模型调用均返回用量，输入 17,549、输出 10,455 个 token，本次学生的折后模型消费分摊约 ¥0.112331。现金账单按账号出具。遗忘真实历史文件的破坏性用例在独立测试库中运行，覆盖普通账号入口、确认、清除、当前版本保护、跨账号隔离。[费用明细](fieldward-realtime-cost-evaluation.md) · [普通学生诊断](../../../api/src/test/java/com/fieldward/mentor/StudentDiagnosisBrowserIT.java) · [面试](../../../api/src/test/java/com/fieldward/mentor/StudentInterviewBrowserIT.java) · [语音学习](../../../api/src/test/java/com/fieldward/mentor/StudentTopicCallBrowserIT.java)

最终构建通过 Vue 类型检查、生产构建及 OpenSpec 严格校验。组合 Java/Chrome 回归发现 498 项，495 项通过，3 项条件用例跳过，零失败与错误。跳过项为移动端和两项需显式启用的旧版付费合成素材用例；普通学生的真实付费路径另外完成了上述网页验收。岗位刷新定时任务另行独立运行通过。Python 265 项、网页与实时客户端 142 项全部通过。Mac 桌面的快捷方式已实际执行并打开系统。

最终岗位源复验中，Java 通过项目配置的本机代理对 Veeva 公开招聘源发起压缩分页请求，读完 9 页共 881 个公开职位，筛出 34 条。真实管理员在已启动的工作台完成同步。服务器保存 Veeva 34 条、WeRide 2 条在招记录，随后普通学生在 Chrome 登录并看到 36 张岗位卡片。岗位传输专项测试与真实源探测共 20 项通过。

## 此前电脑端实验（12 月 2 日）

本期交付电脑端网页。移动端适配及真机联调延期。下文的移动端记录属于此前的实验。

最终桌面回归在 `77148e4` 上执行。Java/Chrome 共发现 461 项，458 项通过，3 项条件用例跳过，失败和错误均为 0。此轮关闭付费供应商与移动端开关。Python 259 项、前端与实时客户端 130 项全部通过，Vue 生产构建及 OpenSpec 严格校验通过。付费模式的独立验收结果见下表。

```sh
mvn -f api/pom.xml -Dfieldward.browser-product=true -Dfieldward.browser-pcm=true \
  '-Dtest=*Test,BeginnerBrowserJourneyIT,ExperiencedBrowserJourneyIT,DirectionChatBrowserIT,TopicLearningBrowserIT,ReturningStudentBrowserIT,ForgetChatBrowserIT' test
```

| 场景 | 桌面 Chrome 验收结果 | 边界 |
| --- | --- | --- |
| 首次诊断 | 已登录用户用虚构 Spring Boot 简历和两段合成回答接通 MiMo，从五个候选模块中选中 SQL 和 HTTP/Spring Boot。联合索引的回答引出最左前缀追问，校验的回答引出请求对象追问。报告引用对应轮次，学生可打开学习路线，会话仅结算一次。 | 仅在本地验收模式传送固定虚构素材。服务端在至少一轮成功传回客户端后才允许完成。 |
| 模拟面试 | 岗位电话和方向视频两条路径均曾接通 MiMo 并保存面经，按题进入复习旁聊。另一次真实视频复测在第二轮超时。模拟语音播报超时时，文本反馈和面经仍可使用。 | 真实学生语音和简历尚未启用，视频复测的超时原因未确认。 |
| 遗忘 | 临时数据库中，学生在主对话预览、取消、重新确认。确认前可下载附件、旧简历及当前简历。确认后前两项返回 404，当前简历返回 200。检查了聊天、OCR、全文检索、模型上下文和其他账号的同字节原件。预览后恢复出新版本或草稿副本，会阻止旧确认。 | 仅测试启动器提供限定资料的清理能力，生产账号尚未开放。 |
| 岗位匹配 | 可核验的百分比降序排列，其余岗位有待核验提示。两页虚构来源共 102 条，8 个岗位符合收录条件。修改其中 1 条，Chrome 两次分别在 14.87 秒和 15.37 秒显示修订后的排序。更新能力证据后的两次耗时为 15.04 秒和 13.98 秒。即使新分析额度为零或选项接口返回 503，已缓存的分数仍可打开对应证据。 | 使用真实分页解析、同步与后台任务。本次来源调度 1 秒、后台处理 5 秒、页面刷新 15 秒。来源 HTTP 响应及分析模型均在本机模拟。 |
| 清理与费用 | 媒体结束和断线时释放，公开进度接口只保存服务端定义的进度标签。恢复库启动或定期重试会清除已过 24 小时的暂存报告，保留费用核对标识。 | 成本基准来自 22 次有用量记录的请求，按公布费率估算为 ¥0.0266266。账号账单、供应商留存仍待核对。 |

[桌面通话测试](../../../api/src/test/java/com/fieldward/realtime/ProductDiagnosisBrowserTest.java) · [遗忘测试](../../../api/src/test/java/com/fieldward/mentor/ForgetChatBrowserIT.java) · [岗位刷新测试](../../../api/src/test/java/com/fieldward/jobs/JobRefreshLatencyIT.java) · [费用测算](fieldward-realtime-cost-evaluation.md)

## Local acceptance on December 2

At 22:59 (UTC+08:00), the final application sources at `ece3171` passed **448 Java tests** with zero failures, errors or skips. This combined run included Spring HTTP, PostgreSQL, Python and Chrome. It covered beginner, experienced and returning students, direction changes, local phone/video diagnosis and interviews, topic learning, privacy, billing recovery and marketplace refresh. **242 Python tests** and **125 web and realtime-client tests** passed. The Vue production build and strict OpenSpec validation also passed.

From the repository root, reproduce the combined Java/Chrome run with:

```sh
mvn -f api/pom.xml -Dfieldward.browser-product=true -Dfieldward.browser-pcm=true \
  "-Dfieldward.job-browser-root=$PWD" \
  '-Dtest=*Test,BeginnerBrowserJourneyIT,ExperiencedBrowserJourneyIT,DirectionChatBrowserIT,TopicLearningBrowserIT,ReturningStudentBrowserIT,JobRefreshLatencyIT' test
```

The separate PostgreSQL 17.6 clean-install check applied all 63 migrations, including pgvector 0.8.1, validated them and applied zero migrations on restart. Physical phones, production media calls, provider retention and the account bill remain outside this acceptance. See the [delivery boundaries below](#local-acceptance-boundary).

## Earlier verification runs

On December 2, Chrome completed three local student flows with a synthetic microphone and provider: phone diagnosis from a prepared workspace, a two-turn job interview with report and review chat (`ef2834f`), and a new student journey from registration through verified job scores (`99626d5`). The new student supplied only a name and school, explored a general learning topic, chose Java backend, completed phone diagnosis and independently answered a SQL question. Two jobs showed no percentage before diagnosis, then 100% and 50% evidence coverage after the SQL answer. Live media, real devices and account billing have separate acceptance criteria.

## Automated verification

Times below are local (UTC+08:00). Results are from saved December 2 runs, except for the OpenSpec check rerun during this review. Reproduction commands start at the repository root unless otherwise specified.

| Date and time | Check and reproduction command | Observed result |
| --- | --- | --- |
| Dec 2, 21:52 | Java 21 and embedded PostgreSQL. `mvn -f api/pom.xml -Dfieldward.browser-pcm=true -Dfieldward.browser-product=true test` | 398 tests passed with zero failures, errors or skips. The diagnosis and interview product flows and the lower-level Chrome check ran. This fixture baselines V1. The independent empty PostgreSQL 17 migration test below exercises V1. |
| Dec 2, 21:48 | Python realtime service. From `realtime-service/`, run `python3 -m unittest discover -s tests` | 239 tests passed in 17.800 seconds. Python emitted a ResourceWarning about implicit cleanup of an HTTPError. The transport cases require loopback sockets. |
| Dec 2, 21:48 | Web and realtime browser-client unit tests. `node --experimental-transform-types --test web/tests/*.test.mjs realtime-service/browser-test/*.test.js` | 112 tests passed with zero skips. |
| Dec 2, 21:48 | Vue type-check and Vite production build. `npm --prefix web run build` | Build succeeded. |
| Dec 2, 21:47 | OpenSpec documents. `openspec validate redesign-mvp --strict` | CLI reported that the change is valid. |

The saved run logs include `/private/tmp/fieldward-interview-product-final.log`, `/private/tmp/interview-full-python.log`, `/private/tmp/interview-web-regression.log` and `/private/tmp/interview-web-build.log`. They are ephemeral. The source tests and reproduction commands are available in the repository.

## Task 15 acceptance evidence

| Plan / OpenSpec | What was exercised | Product verification and remaining work |
| --- | --- | --- |
| 15.1 / 7.1, beginner | The synthetic user enters exploration, opens a learning topic, selects a direction and receives a diagnosis report and route. The test checks the job market response before and after diagnosis. It supplies report findings directly to the report service. [BeginnerJourneyIntegrationTest](../../../api/src/test/java/com/fieldward/mentor/BeginnerJourneyIntegrationTest.java) | The continuous Chrome journey also passed, including registration, exploration chat, phone diagnosis, the route and two visible job scores. Run `mvn -f api/pom.xml -Dtest=BeginnerBrowserJourneyIT test`. [Browser journey](../../../api/src/test/java/com/fieldward/mentor/BeginnerBrowserJourneyIT.java) |
| 15.2 / 7.2, user with a project | A synthetic DOCX is uploaded and converted. The test completes diagnosis and a job-specific interview with supplied findings, reopens a review thread, processes the resume update and checks the new version, original bytes and notification. [ExperiencedJourneyIntegrationTest](../../../api/src/test/java/com/fieldward/mentor/ExperiencedJourneyIntegrationTest.java) | Passed through Chrome in `db0369c`. A signed-in user uploaded a DOCX, converted it, chose an older version for a cross-direction source link, finished a job interview on the editable version, opened its review chat and independently verified SQL. Chrome later downloaded the original from the version history; its bytes matched the fixture. The source navigation was intercepted locally. Run `mvn -f api/pom.xml -Dtest=ExperiencedBrowserJourneyIT test`. [Product test](../../../api/src/test/java/com/fieldward/mentor/ExperiencedBrowserJourneyIT.java) [Interview setup](../../../web/src/views/InterviewSetupView.vue) |
| 15.3 / 7.3, recovery and isolation | Focused Java tests cover confirmation, credit reservations, route versioning, migration and realtime account isolation. In the browser probe Chrome generates a 440 Hz tone, streams it over a loopback WebSocket to Python and requests completion through a Java test HTTP bridge. The tests check track cleanup, one report, one credit consumption and settlement. [Java integration test](../../../api/src/test/java/com/fieldward/realtime/PythonJavaHttpIntegrationTest.java) · [Python harness](../../../realtime-service/tests/browser_pcm_http_probe.py) | The main-chat direction comparison and single confirmation passed in Chrome. A dropped phone call resumed at the saved follow-up after logout and login; an intervening account could not access it. Only one report and one settlement were saved. Chrome verified that a returning student with no spendable credits could read the historical report, browse jobs, record an application and see it after signing in again. The updated base route and historical pending evidence coexisted. [Returning student acceptance](../../../api/src/test/java/com/fieldward/account/ReturningStudentBrowserIT.java) Check real device permission denial, reconnect and end-of-call cleanup on desktop and mobile. |
| 15.4 / 7.4, operational measurements | A connected 22-request synthetic phone trial across diagnosis, learning, verification, interview and three job analyses cost an estimated ¥0.0266266 at published rates. One serial synthetic speech-understanding and TTS turn took 14.711 s. Three runs with one account, two jobs, a synthetic model and 5-second workers measured the interval from the change transaction returning to the first HTTP list response with updated scores and ordering. New scores and sorting appeared in 4.994–5.128 s after a job edit and 4.931–4.972 s after an evidence change. In three Chrome runs the signed-in page showed the updated scores and order after 14.857–14.868 seconds for job edits and 14.978–15.017 seconds for evidence changes, using its ordinary polling. Public Lever sources and scheduled imports are configured. [Refresh measurements](fieldward-job-refresh-latency.md) · [Cost probes](fieldward-realtime-cost-evaluation.md) · [Billing evidence](mimo-usage-and-billing-evidence.md) | Measure the interval from external source change to visible browser update under representative load, including external source discovery and real model latency. Measure a representative full trial across diagnosis, multi-turn learning, verification, interview and job analysis, including media, batch matching and retries. Reconcile usage against the test account's bill before setting stage reserves or assessing the approximate ¥20 target. Record desktop and mobile audio/video behavior and verify provider-side retention after normal completion, interruption and timeout. |

## Authenticated workspace diagnosis

In the local diagnosis profile, Chrome signed in through the login form, opened the phone diagnosis page from the student workspace, sent PCM chunks through Python, finished the turn and saw a report acknowledgement. The browser verified that its audio track ended. The Java test verified the account-bound completed session, the saved synthetic report, one credit consumption and a settled reservation. The test uses a real Spring Boot HTTP server, session cookie, CSRF checks and isolated PostgreSQL. [ProductDiagnosisBrowserTest](../../../api/src/test/java/com/fieldward/realtime/ProductDiagnosisBrowserTest.java) · [Chrome driver](../../../realtime-service/browser-test/product-diagnosis-e2e.mjs)

Run `mvn -f api/pom.xml -Dfieldward.browser-product=true -Dtest=ProductDiagnosisBrowserTest test` to reproduce the workspace test. The lower-level PCM bridge has its own test, `mvn -f api/pom.xml -Dfieldward.browser-pcm=true -Dtest=PythonJavaHttpIntegrationTest test`. The production realtime profile stays disabled at the reviewed revision. Real microphones, cameras, live supplier charges and account-specific retention require separate evidence. [Realtime test instructions](../../../realtime-service/README.md)

## Returning student and mobile layout

At 22:17 on December 2, six Chrome scenarios passed with touch emulation and a 390 × 844 CSS-pixel viewport. The probe checked page width at sign-in, workspace entry, call setup and the final screen. It exercised both student journeys, direction-change confirmation and all three local diagnosis/interview product cases. In the beginner journey the student shared a unique preference in a side chat, logged out, signed in again and asked about it in the main chat. The test model could produce the expected answer only if the earlier preference reached its server-side context. The browser used synthetic media. Physical device cameras, microphones, audio routing and mobile OS permission prompts still need testing.

Run `FIELDWARD_TEST_MOBILE=1 mvn -f api/pom.xml -Dfieldward.browser-product=true -Dtest=BeginnerBrowserJourneyIT,ExperiencedBrowserJourneyIT,DirectionChatBrowserIT,ProductDiagnosisBrowserTest test`.

## Recovery, privacy and job synchronization

At 22:26 on December 2, the V60 checkout passed 418 Java tests with no failures, errors or skips. The run included real Spring HTTP, embedded PostgreSQL, the Python service and Chrome with synthetic devices. Run `mvn -f api/pom.xml -Dfieldward.browser-product=true -Dfieldward.browser-pcm=true '-Dtest=*Test,BeginnerBrowserJourneyIT,ExperiencedBrowserJourneyIT,DirectionChatBrowserIT' test`. Scoped grants, ordered callbacks and one-time settlement are covered by [Java service and HTTP tests](../../../api/src/test/java/com/fieldward/realtime). Disconnect, sign-in and report recovery through the student interface are covered by [the browser journey](../../../realtime-service/browser-test/paused-diagnosis.mjs). Video diagnosis only sampled lighting on the client. V62 subsequently added on-device shoulder framing. Physical-device acceptance remains open.

Students can still access their own resume versions and cited files. Legacy requests to list or edit hidden notes return 404. A direct request to forget something receives an availability notice and does not copy the supplied fact into chat or memory. Historical erasure is unavailable from the product. [HTTP privacy tests](../../../api/src/test/java/com/fieldward/mentor/MentorHttpStreamTest.java)

On a paginated Lever replay, initial import, identical refresh, one changed job and a later-page failure caused two, zero, one and zero requirement extractions respectively. The source still delivers pages of postings. Local writes update changed job versions and the verification time of rechecked versions. The last successful snapshot remains available if a page fails. [Lever snapshot test](../../../api/src/test/java/com/fieldward/jobs/LeverSnapshotSyncTest.java)

## Clean PostgreSQL installation

On December 2, a separate local PostgreSQL 17.6 cluster started with an empty database and no `vector` extension. With pgvector 0.8.1 available to PostgreSQL, the project's Flyway libraries applied V1 through V63 in sequence. Validation passed, a second migration applied zero scripts, and a native vector distance query returned zero for identical vectors. The cluster was then shut down. This tests the fresh schema path independently of the regular embedded fixture that baselines V1. [V1 extension migration](../../../api/src/main/resources/db/migration/V1__enable_pgvector.sql)


## First interview question and topic learning

A synthetic Spring Boot lending project with a cache consistency issue and eight eligible modules was submitted to the real pay-as-you-go MiMo planner. MiMo selected three modules and opened with one Chinese question about how the student investigated the inconsistent inventory. The planner limits the initial interview to three modules and presents one question at a time. The ordinary local media fixture still uses synthetic feedback. [Planner tests](../../../realtime-service/tests/test_mimo_diagnosis_planner.py)

A student continued the same topic by text, phone and video in touch-emulated Chrome. A newly added course used its own topic and recent teaching to generate an exercise. Saving a no-model review with zero credits left the balance unchanged. A restarted service recovered stale reservations without double charging. [Topic journey](../../../api/src/test/java/com/fieldward/mentor/TopicLearningBrowserIT.java) · [Local billing tests](../../../api/src/test/java/com/fieldward/realtime/LocalLearningSessionTest.java)

For a list of three active posts, the shared requirement-snapshot and account-evidence paths each performed one read. Two concurrent requests enqueued one snapshot per post. New evidence arriving mid-read appeared together on the next refresh. [Marketplace batch tests](../../../api/src/test/java/com/fieldward/jobs/JobMatchBatchTest.java)


## Video feedback and resuming after device denial

A fixed self-hosted MediaPipe model analyzes one frame locally. Positive and empty-image cases ran in Chrome, along with missing-model and missing-runtime cases. A failed load yields an unassessed result. Lighting and shoulder framing are advisory. A completion callback carrying a different classification did not change the report or job score. With V63, both phone and video diagnosis can resume the original question after signing in again. A second account cannot access that session; denying the camera leaves the saved video call available for retry. The new constraint accepts the prior phone checkpoints. [Video classification evidence](fieldward-local-video-framing.md) · [Call recovery in Chrome](../../../api/src/test/java/com/fieldward/realtime/ProductDiagnosisBrowserTest.java)

## Local acceptance boundary

First diagnosis, guided calls and simulated interviews use separate loopback profiles. Their browser tests use generated audio or a reference frame. Ordinary production builds do not offer real phone or video sessions. The live AI planner and Chinese audio probes used fictional input separately. An evidence-linked score is available for assessable jobs; unresolved requirements can remain unscored. No provider-specific retention agreement, itemized test bill or physical mobile-device results were available for this review. The student-facing historical deletion path remains disabled.


## Student-facing memory and mobile navigation

New replies, saved message history and SSE replays omit internal note IDs and unlinked summaries. A note with a source can cite the student's own original message. Existing citation numbers remain stable when a private source is withheld. Authorized resume and file links are preserved. The real HTTP tests include foreign accounts and an earlier message containing an older citation snapshot. [Privacy regression tests](../../../api/src/test/java/com/fieldward/mentor/MentorHttpStreamTest.java)

At a 390 × 844 viewport, visual review found consecutive workspace links running together and a scored job card also saying no score was available. The workspace now has separated touch targets and the card presents its current personal score when available. The beginner browser journey exercises this alongside an additional job that legitimately has no score. [Mobile journey](../../../realtime-service/browser-test/beginner-journey.mjs)
