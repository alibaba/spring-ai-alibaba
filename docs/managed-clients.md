# Cloud Agents 多端接入与协作

本指南介绍 Cloud Agents 的平台扩展。[通用 CLI、ACP、Web Chat 与 SDK](../README.md#客户端与-sdk) 也支持本地 App Server。`tools/managed-native.sh cli` 和 `acp` 固定使用平台模式。

从[控制台的个人会话](http://127.0.0.1:18080/personal)、命令行、编辑器和服务端程序访问同一套 Managed Agents 平台。客户端通过 Gateway 的统一入口读写平台会话，每个端使用自己的凭据。会话和任务可以跨端继续，终端的本地文件和进程仍由该终端管理。

![从不同客户端接入同一会话](assets/modules-zh.svg)

首次打开长会话时，先加载近期内容和未完成的任务。历史记录沿 `historyCursor` 向前读取，新增事件从 `cursor` 继续订阅。各端分别保存阅读进度，打开第二个客户端无需重新提交任务。详见[事件订阅](zh/sdk/events.md)与[多副本恢复](zh/runtime/subscriptions.md)。

## 启动

先按 [平台部署指南](../cloud-agents/deploy/README.md) 初始化本地平台。在 Agent Runtime 仓库根目录使用 Node.js 22 和项目指定的 pnpm 版本安装工作区依赖。完整构建 `tools/managed-native.sh build` 会带上客户端。升级个人设备功能时需完整重建平台，随后运行 `tools/managed-native.sh up -d --wait`，确保控制面完成数据库迁移，并同步更新 Agent Service、Durable Runtime、Pi Worker 和 Tool Worker。仅更新客户端及控制面时可执行下面的命令。

```bash
pnpm install --frozen-lockfile
tools/managed-native.sh clients
export PATH="$PWD/bin:$PATH"
tools/managed-native.sh up -d --no-deps --wait control-plane
```

进入[控制台的个人会话](http://127.0.0.1:18080/personal) 后用平台账号登录。开发环境账号是 `admin`，本机密码保存在 `cloud-agents/deploy/local/.env` 的 `CONTROL_PLANE_BOOTSTRAP_PASSWORD` 中。个人会话和管理控制台共用同一站点的登录状态，切换页面时无需重复登录。旧的 `/personal.html` 会话链接仍可使用。在个人空间点击“创建个人 Agent”，平台会准备个人 Agent、默认执行环境、独立记忆库和已发布的工作区。打开“Agent 设置”可以修改名称、专属指令、模型和默认环境。新建会话时可以指定已发布版本或执行环境。

平台 Java 服务构建仍需 AgentScope Java 依赖，托管推理由独立 Pi Worker 执行。更新 Java 快照时，先从指定源码目录打包，再构建平台。`sdk` 会记录源码提交、工作区是否有改动和依赖的 SHA-256。`build` 会在构建镜像前校验服务包。运行中可随时用 `sdk-info` 核对两个 Java 服务真正使用的依赖。

```bash
tools/managed-native.sh sdk "$HOME/agentscope-3/agentscope-java"
tools/managed-native.sh build
tools/managed-native.sh up -d --wait
tools/managed-native.sh sdk-info
```

## 从 CLI 发起，在 Web Chat 接手

```bash
# 仅限本地开发环境。密码从标准输入传递。
sed -n 's/^CONTROL_PLANE_BOOTSTRAP_PASSWORD=//p' \
  cloud-agents/deploy/local/.env |
  tools/managed-native.sh cli login --user admin

tools/managed-native.sh cli init
tools/managed-native.sh cli agents
tools/managed-native.sh cli new '协作会话'
tools/managed-native.sh cli send '帮我检查这个项目'
tools/managed-native.sh cli watch
```

`send` 返回会话 ID 和任务 ID。终端按服务地址、登录凭据、工作空间和当前目录记住已打开的会话。退出 `watch` 会断开当前订阅，任务继续在平台运行。使用 `cli open <session-id>` 切换，或在单次命令中传 `--session <session-id>`。用 `--json` 获取机器可读输出。对同一次提交的重试请沿用 `--request <key>`。

在 Web Chat 刷新左侧会话列表，打开同名会话。可查看工具参数并批准或拒绝执行。新问题默认排队，点击“给当前任务补充指令”可调整正在进行的任务。复制链接只分享会话位置，其他端仍需登录并拥有对应权限。指令和取消被受理后，通过事件或任务状态确认最终结果。

```bash
tools/managed-native.sh cli status
tools/managed-native.sh cli steer <turn-id> '请先列出检查结果'
tools/managed-native.sh cli approve <turn-id> <interaction-id>
tools/managed-native.sh cli cancel <turn-id>
tools/managed-native.sh cli upload ./notes.txt
tools/managed-native.sh cli publish <file-id>
```

Web Chat 的“产物”可以下载已发布的文件。开发环境内置固定响应模型。为带有 `execute` 工具和 `always_ask` 策略的测试 Agent 发送 `durable-probe`，可以在另一端看到待审批的本地命令。连接实际模型需要配置平台模型绑定和凭据。

## 找回请求和管理会话

打开“会话管理”可以改名、归档、查询消息、任务和事件、上传文件、发布产物、查看模型调用次数和修改上限。归档会取消未完成的任务，恢复归档只恢复会话的可用状态。查看已归档会话时，从侧栏切换回最近会话即可继续。

| 需求 | CLI 操作，以下省略 `tools/managed-native.sh cli` |
| --- | --- |
| 确认一条请求是否已受理 | 提交前生成唯一 ID，用 `send '内容' --request <id>` 发出，用 `receipt <id>` 核对同一请求。回执中的 `result.runId` 对应 `turn <id>` 的任务 ID |
| 从另一端接续 | `list --agent <agent-id>`、`open <session-id>`、`bootstrap`、`messages`、`runs`、`events`，分页使用 `--cursor` |
| 调整任务 | `convert <排队任务> <当前任务> <输入版本>` 将排队问题改成补充指令。输入版本取自 `status` 的 `inputRevision` |
| 整理会话 | `rename '新标题'`、`archive --yes`、`list --archived`、`unarchive` |
| 分支和回退 | `checkpoints` 查看位置，`fork <位置>` 打开新分支，`restore <目标位置> <当前最新位置> --yes` 回退当前会话 |

只选择没有未完成操作的检查点。分支继承检查点上下文和 Agent 版本，有独立的任务记录。回退时如果另一端已推进任务，先刷新再决定是否继续。已经写入外部系统的内容不会随会话回退。

## 共享会话与多渠道协作

在个人空间用平台账号登录，点击“新建会话”，勾选“创建共享会话”。打开“成员与渠道”，按平台用户名邀请同事。受邀者用自己的账号在“与我共享”里打开会话，也可以使用复制的链接。**链接只定位会话，访问权来自成员授权。** 后加入的人可以看到这个共享会话的全部历史，以及每个任务的发起人和来源渠道。

| 角色 | 可以做什么 |
| --- | --- |
| 所有者 `owner` | 阅读、提交、补充指令、审批、取消任务，管理成员和渠道 |
| 查看者 `viewer` | 阅读会话、订阅进展 |
| 协作者 `contributor` | 阅读、提交新任务、给当前任务补充指令 |
| 审批者 `approver` | 阅读、同意或拒绝当前待办 |

共享会话从空白上下文开始，沿用所选 Agent 的模型。个人会话不能直接转为共享会话。个人指令、历史、记忆、工作区、Skill、MCP、凭据和设备均不载入。普通共享 Agent 仅开放 `request_review`，用于让有权限的人确认或否决一项提议。审批会继续原任务，不会执行外部业务操作。多人同时处理同一待办时，只有一个决定生效。

```bash
tools/managed-native.sh cli new '共同讨论' --shared
tools/managed-native.sh cli invite alice contributor --days 7
tools/managed-native.sh cli invite bob approver
tools/managed-native.sh cli members
tools/managed-native.sh cli revoke USER_ID --yes
```

请把账号和 `USER_ID` 换成实际值。`members` 返回用户 ID。授权默认 7 天，最长 90 天。再次邀请同一账号可以更改角色或期限。撤权会断开该成员的渠道，已打开的 Web Chat 停止接收更新并清空会话内容。撤权无法收回此前已下载或复制的内容。

### 钉钉和飞书私聊

在控制台配置个人空间的 Channel，启用对应的机器人和消息接收方式。在 Channel 页面生成绑定码，用本人账号私聊机器人发送 `/bind 绑定码`。每位参与者都需要绑定自己的个人渠道，并获得目标会话的成员权限。群聊、未绑定身份和跳过鉴权的 LocalDev 模式不能使用这些命令。

| 私聊命令 | 用途 |
| --- | --- |
| `/session SESSION_ID send 消息` | 提交个人或共享任务。等待审批期间保留投递记录，任务结束后原私聊收到状态和查询命令 |
| `/session SESSION_ID status [RUN_ID]` | 查看指定任务，省略任务 ID 时查看最新任务 |
| `/session SESSION_ID approve RUN_ID INTERACTION_ID` | 同意该次待办 |
| `/session SESSION_ID reject RUN_ID INTERACTION_ID` | 拒绝该次待办 |

在另一个端发起的工作，也可以用 `status` 查看并按提示审批。平台按已绑定的发送者身份检查权限，重复投递同一消息沿用原请求标识。结果回传前会再次核对身份和会话授权。

### 从私聊交给同事审批

先在 Web Chat 创建团队会话，邀请发起人为协作者、复核人为审批者。协作者从已配对的私聊提交任务，审批者在 Web 的「任务中心 → 待办」中打开子任务并核对参数。审批后由原任务继续运行。对外通知只含状态、任务标识和查询方式。配置 HTTPS 的 `MANAGED_AGENTS_OAUTH_PUBLIC_URL` 后，机器人还会附上会话深链。打开链接要重新登录或使用仍然有效的身份，查看详情始终校验当前权限。

在「任务中心 → 投递记录」查看原渠道、尝试次数和回执。飞书私聊重试复用同一投递 ID。钉钉发送结果不明确时，先到对应私聊核实，再由所有者决定是否重新投递。停用提醒后，尚未首次领取的通知会在领取时停发。发送前会核对配对和授权，已经发出的消息无法撤回。

```bash
tools/managed-native.sh cli deliveries --session SESSION_ID
tools/managed-native.sh cli retry-delivery RUN_ID --session SESSION_ID --yes
```

### 接入自建渠道

让渠道服务为每个已验证的外部身份保存独立的会话凭据。以下两种接法任选其一。凭据只在绑定时返回一次，权限受所属成员和当前会话限制。服务端须先验证渠道签名和发送者身份，不能直接信任消息正文中的用户 ID。不要把密钥、绑定文件或个人登录令牌放进分享链接。

```bash
tools/managed-native.sh cli channel connect inbox sender_42 --out "$HOME/inbox.json"
tools/managed-native.sh cli channel send "$HOME/inbox.json" sender_42 msg_1 '继续讨论'
tools/managed-native.sh cli channel watch "$HOME/inbox.json"
tools/managed-native.sh cli channel disconnect CHANNEL_ID --yes
```

TypeScript SDK 使用当前账号的 `session` 建立绑定。服务端安全保存 `binding`，转发时把渠道原始消息 ID 用作幂等标识。用审批者自己的绑定调用 `decide`。

```ts
const binding = await session.connectChannel("inbox", "sender_42");
const channel = new ManagedChannel(binding);
const task = await channel.receive("sender_42", "msg_1", "继续讨论");
for await (const event of channel.watch({ fromSnapshot: true, signal })) {
  render(event);
}
```

审批端调用 `channel.decide(subject, messageId, turnId, interactionId, approved)`。渠道连接不能邀请成员、变更权限或再签发凭据。解绑或成员到期后，原凭据失效。

自建渠道的连接器需要保存 `receive` 返回的 `turnId`，定期调用 `deliver`。由连接器把状态发给绑定的会话，使用 `id` 作为渠道幂等键。只有获得有效租约的调用会执行发送函数。

```ts
const { turnId } = await channel.receive(subject, messageId, text);
const state = await channel.deliver(turnId, async ({ id, summary, link }) => {
  const result = await provider.send({ id, summary, link });
  if (result.receipt) return { receipt: result.receipt };
  return result.rejected ? { failed: true } : { uncertain: true };
});
```

`WAITING` 表示任务仍在执行或等待审批。`RETRY` 按 `nextAttempt` 重新领取。`LEASED` 表示已有发送者，等待租约到期前不要并发补发。`UNCERTAIN` 和 `FAILED` 需要核对后手动处理。`DELIVERED`、`SUPPRESSED` 停止轮询。对于需要把外部回执先写入本地队列的接入方，可用 `claimDelivery` 和 `ackDelivery` 分步处理。重投禁止再次提交用户输入。

## Super Agent 与任务中心

在个人空间打开「Agent 设置 → 子 Agent」，为每个角色填写名称和定义，保存后「发布并应用」。新建会话使用发布时固定的角色、模型和工具权限。已有会话继续使用原版本。共享会话沿用独立上下文和安全工具集，不加载个人工作区中的子 Agent。

子 Agent 定义保存在工作区 `subagents/名称.md`。例如 `review.md` 可以写成下面这样。

```markdown
---
description: 检查候选结果是否符合验收条件
tools: [request_review]
workspace:
  mode: isolated
---
列出已经满足的条件和缺少的证据。需要人决定时调用 request_review。
```

`tools: []` 关闭业务工具。省略 `tools` 时子 Agent 继承可用的业务工具，建议按职责显式列出。`workspace.mode` 默认为 `isolated`，需要使用上级工作区时选择 `shared`。任意本机目录都不能通过这个字段挂载。可在同一工作区放入多个角色，最多 64 份定义。

```bash
tools/managed-native.sh cli subagent put review review.md
tools/managed-native.sh cli subagent put research research.md
tools/managed-native.sh cli subagent list
tools/managed-native.sh cli workspace apply
tools/managed-native.sh cli new '上线前检查'
tools/managed-native.sh cli send '并行委派 research 和 review 核对资料，本轮汇总两边的结论'
tools/managed-native.sh cli tasks
```

以上指令需要配置支持多工具调用的模型。本机自带的固定响应模型只用于验证预设场景。是否派工、如何拆分和汇总由主 Agent 的模型与指令决定。

| 委派方式 | 主会话如何继续 | 取消语义 |
| --- | --- | --- |
| `agent__角色名` | 主 Agent 可在一次推理中提出多个调用。每个角色使用独立的子 Session。各自结束后，原 Turn 收齐工具结果再推理。失败的子任务保留失败状态，其他子任务继续执行。 | 取消父 Turn 会向仍在执行的关联子任务传播取消。 |
| `start_job` | 返回后台任务 ID 后，主 Agent 可以先回答并继续处理其他请求。任务结束后，平台向原会话排入一次汇报 Turn。 | 后台任务独立运行，需单独取消。归档或删除会话也会停止其后台任务。 |

主 Agent 可通过 `list_jobs` 查看最近 32 个后台任务，用 `get_job` 读取某项任务的状态和结果。`update_job` 须先经用户确认，向仍在运行的子任务补充指令。后台完成事件包含状态和结果摘要，较长内容可回到任务树查看。

### 最近会话与统一待办

Web Chat 按最近活动分页显示会话，可按标题或会话 ID 搜索，切换未读、共享和归档视图。任务中心汇总主任务、子任务和审批。业务待办使用当前空间的控制台收件箱，点击后在控制台处理。两类待办各自分页，业务单号 `issueId` 可用于关联已确认的业务写入。索引在后台更新，刚完成的操作可能稍后才出现在列表里。

```bash
tools/managed-native.sh cli recent --search 发布 --limit 20
tools/managed-native.sh cli recent --unread
tools/managed-native.sh cli inbox --pending --limit 20
tools/managed-native.sh cli inbox business --after BUSINESS_CURSOR
tools/managed-native.sh cli inbox read-business BUSINESS_NOTICE_ID
```

`list` 返回一页数组，`recent` 返回含游标的页面。下一页沿用原筛选条件并传 `--after CURSOR`。即使页面没有可见项，只要还有游标就可继续。应用可调用 `client.recent`、`client.inboxPage` 和 `client.unifiedInbox`，后者保留任务页的 `nextCursor` 和 `business.nextCursor`，分别用 `after` 和 `businessCursor` 续读。业务待办从当前空间查询，任务侧的文本搜索只作用于任务。需要遍历全部历史时仍可使用 `sessions()`、`inbox()`。

Java 的 `ManagedSessionClient` 提供 `recent`、`inboxPage`、`businessInbox`、`unifiedInbox`、`deliveries` 和投递操作。ACP 使用 `session/list` 的 `cursor`，也可调用 `_managed/recent`、`_managed/inbox`、`_managed/unifiedInbox`、`_managed/businessInbox` 和 `_managed/readBusinessNotice`。加载会话后可用 `_managed/deliveries`、`_managed/retryDelivery`。

### 审批、通知和进度

Web Chat 侧栏的「任务中心」汇总当前空间各会话的待办和进度。点击待办可以返回原会话的任务树，查看每个角色的状态、结果和失败原因，处理确认请求，或给正在运行的子任务补充指令。工具在后台执行时的自动等待不会生成审批待办。

CLI、Web 和 SDK 共享同一账号的已读状态与站内通知偏好。已读保留未解决的待办，审批完成后待办消失。关闭提醒仍可主动查询待办。通知只提供定位任务的信息，打开任务后按当前会话权限读取详情。Web Chat 在页面打开期间轮询更新，刷新后也能取回离线期间的结果。

```bash
tools/managed-native.sh cli inbox
tools/managed-native.sh cli inbox watch
tools/managed-native.sh cli inbox read NOTICE_ID
tools/managed-native.sh cli inbox off
tools/managed-native.sh cli tasks ROOT_TURN --session SESSION_ID
tools/managed-native.sh cli task approve TASK_ID INTERACTION_ID --session SESSION_ID
tools/managed-native.sh cli task steer TASK_ID '以最新提交的要求为准' --session SESSION_ID
tools/managed-native.sh cli task cancel TASK_ID --yes --session SESSION_ID
```

`SESSION_ID` 始终是主会话 ID。`TASK_ID` 是收件箱的 `taskId` 或任务树子节点的 `sessionId`。拒绝审批使用 `task deny`。直接访问子 Session 无法绕过主会话的控制权限。

### 主动触发

在已打开的个人会话进入「任务中心 → 自动化」，可设置一次性时间、固定间隔、外部事件以及对应的指令。触发器使用创建者的账号和原会话的配置。客户端离线时服务端仍能触发。已有任务执行时，新的 Turn 按会话规则排队。详情会列出下次触发时间和最近的任务 ID。

```bash
tools/managed-native.sh cli trigger once '2030-01-01T09:00:00+08:00' '整理待办'
tools/managed-native.sh cli trigger interval 3600 '检查本小时的变化'
tools/managed-native.sh cli trigger event '根据本次变更生成复核清单'
tools/managed-native.sh cli trigger list
tools/managed-native.sh cli trigger fire TRIGGER_ID SOURCE_EVENT_ID '变更内容'
tools/managed-native.sh cli trigger disable TRIGGER_ID --yes
```

固定间隔以秒为单位。服务中断期间错过多次周期，恢复后合并补触发一次，再按原节奏计算下一次。外部事件由已认证的应用转发，同一触发器的同一来源事件 ID 使用同一份输入重试，返回原任务 ID。停用或归档会停止后续触发，已经受理的请求仍需按任务处理。恢复已归档会话不会自行重开触发器。

### SDK 与编辑器

```ts
const { items } = await client.inbox();
const todo = items.find(n => n.interactionId && n.canRespond && n.taskId !== n.sessionId);
if (todo) {
  const root = client.open(todo.sessionId);
  const tree = await root.taskTree(todo.rootRunId);
  const child = tree.tasks.find(t => t.sessionId === todo.taskId && t.runId === todo.runId);
  if (child && todo.interactionId) {
    const decision = await askUser(child.pending);
    await root.respondTask(child, todo.interactionId, decision);
    await client.inbox({ read: [todo.id] });
  }
}
```

Java 使用 `ServiceClient.managedSessions()` 的 `inbox`、`taskTree`、`respondTask`、`steerTask`、`cancelTask` 和触发器方法。ACP 在活动提示期间通过 `session/update` 展示子任务，通过 `session/request_permission` 请求确认。支持自定义方法的编辑器还可调用 `_managed/inbox`、`_managed/taskTree`、`_managed/steerTask`、`_managed/respondTask`、`_managed/cancelTask`、`_managed/triggers`、`_managed/trigger`、`_managed/fireTrigger` 和 `_managed/disableTrigger`。除个人收件箱外，先加载主会话再调用这些方法。

## 团队任务与受控写入

团队任务沿用共享会话的成员、审批、任务树和收件箱。所有者在 Workspace 发布 `team.json`，新建会话时选择“创建共享会话”和“启用已发布的团队任务”。平台只从已选版本提取团队指令、知识和角色。更新工作区只影响后来选用新版本的会话。不要把个人资料或密钥放在团队文件中。

```json
{
  "instructions": "将资料核对和工单复核分给不同的成员，收到两份结果后汇总。",
  "knowledge": "发布前需要完成变更检查和回滚评审。",
  "roles": {
    "research": { "instructions": "只使用团队知识核对检查项。" },
    "review": { "instructions": "提出一张复核工单，说明需要确认的事项。", "createIssue": true }
  },
  "maxParallel": 2,
  "maxModelCalls": 20,
  "timeoutSeconds": 3600,
  "reviewSeconds": 5,
  "approvalSeconds": 600
}
```

将文件保存在当前目录。登录并选中自己的 Agent 后，执行以下命令。将 `alice` 和 `bob` 替换为同一平台上的其他账号。

```bash
tools/managed-native.sh cli workspace write team.json ./team.json
tools/managed-native.sh cli workspace apply
tools/managed-native.sh cli new "发布复核" --team
tools/managed-native.sh cli invite alice approver
tools/managed-native.sh cli invite bob viewer
tools/managed-native.sh cli send "核对发布要求，创建复核工单并汇总结果"
tools/managed-native.sh cli tasks
tools/managed-native.sh cli team-audit
```

在本地固定响应模型上，可把上述输入换成 `team-agent-probe`。审批人在 Web Chat 打开“与我共享”中的会话，进入“任务中心 → 任务树”，核对标题和正文，选择“同意子任务”或“拒绝子任务”。只有显式启用 `createIssue` 的角色能提议写入。工单保存在会话所有者的个人空间，任务树返回工单号与来源。共享会话的阅读权限不附带工单管理权限。

**写入和恢复。** 每个复核子任务只授权一次工单操作。`reviewSeconds` 是批准后等待执行的时间，`approvalSeconds` 从批准时开始计时。平台在发出请求前再检查账号、成员授权和有效期。CLI 用 `team-audit` 查看发起人、审批记录、执行号、工单证据和根任务模型用量。所有者或审批人可以在任务树中处理以下状态。

| 任务状态 | 处理方法 |
| --- | --- |
| 等待查证 `UNKNOWN` | 可能已创建工单。系统按原执行号查证，恢复时复用已确认的工单。也可执行 `task reconcile CHILD_ID`。 |
| 未查到结果 `NOT_FOUND` | 至少 15 秒后仍未查到工单。先查证，确认需要继续再执行 `task reauthorize CHILD_ID REVISION --yes`。平台会复查，仍未找到时沿用相同的幂等标识。 |
| 需要重新授权 `REAUTH_REQUIRED` | 当前审批人失去权限或批准过期。仍有权限的审批人可以复核原参数后重新授权。发起人的权限也必须有效。 |
| 只读分支失败 | 所有者在任务树点击“仅重试此只读分支”，或执行 `task retry CHILD_ID FAILED_TURN_ID`。沿用原输入和原发起人，结果作为新分支保留，原汇总记录不改写。成功分支和业务写入不会由此重跑。 |

表内命令均在 `tools/managed-native.sh cli` 后使用。`CHILD_ID` 是子会话 ID，`REVISION` 取自最新的审批记录。每次重试消耗同一根任务的模型额度。超出并行上限的整批委派会被拒绝。截止时间覆盖人工等待和子任务，已完成的外部写入仍保留。

TypeScript 可以通过 `client.createSession({ agentId, teamwork: true })` 创建团队会话。`session.teamAudit()` 返回审批证据，`reconcileTask(decision)` 查证结果，`reauthorizeTask(decision)` 使用当前审批版本，`retryTask(task)` 重试只读分支。Java 的 `ManagedSessionClient` 提供同名方法。ACP 在 `session/load` 完成后使用 `_managed/teamAudit`、`_managed/reconcileTask`、`_managed/reauthorizeTask` 和 `_managed/retryTask`。操作都指向根会话，不能用子会话 ID 直接登录。

## 个人身份与跨会话记忆

`init` 在当前用户的个人空间取得或创建 `personal-default`，重复调用保留已有配置。创建会话时优先使用显式指定的 `--agent` 或 `AGENTRT_AGENT`，其次是个人默认 Agent 或唯一可用的 Agent。没有 Agent 的个人空间也可以直接执行 `new`。有多个候选且没有默认项时，显式选择一个。用 `agent show` 获取当前版本，用 `agent update FILE.json` 提交含 `version` 和修改字段的 JSON。版本冲突后重新读取，避免覆盖其他端的修改。

个人空间控制资源访问，Workspace 保存 Agent 的指令和工具草稿。多次对话共享同一个 Agent 的已绑定记忆库，各自保留独立的对话记录。

```bash
printf '%s' '优先用中文回复，保留 API 原名。' > profile.md
tools/managed-native.sh cli memory put profile.md ./profile.md 0
tools/managed-native.sh cli memory get profile.md
tools/managed-native.sh cli memory versions profile.md
tools/managed-native.sh cli memory list
```

- 个人默认库的 `profile.md` 最多 8192 字节，仅由用户维护。创建新会话时加载一次。Agent 可按需查阅或更新其他文档，读写取决于当前会话的挂载和权限。不会自动把每次对话都写入长期记忆。
- 新增文档使用版本 `0`，修改传上次读到的 `headVersion`。用 `memory delete profile.md --version <版本号> --yes` 删除文档和版本历史。已进入旧会话上下文、事件和工具回执的内容仍然保留。
- 用 `stores` 查看可用记忆库，`memory create-store <名称>` 新增库，`memory bind <库 ID>` 和 `memory unbind <库 ID> --yes` 更新新会话的挂载。用 `--store <库 ID>` 指定要编辑的库。默认私人库限本人直接使用该个人 Agent 的会话。

## 发布 Workspace、Skill 和 MCP

在“Agent 设置”中保存文件、Skill 或 MCP 配置后，选择“发布并应用”。该动作先发布工作区快照，再用当前 Agent 版本更新绑定。旧会话保留原配置。命令行也可以分步执行。

```bash
tools/managed-native.sh cli workspace write AGENTS.md ./AGENTS.md
tools/managed-native.sh cli skill put review ./review/SKILL.md
tools/managed-native.sh cli mcp set docs https://example.org/mcp
tools/managed-native.sh cli workspace publish
tools/managed-native.sh cli workspace revisions
tools/managed-native.sh cli workspace adopt <已发布版本>
tools/managed-native.sh cli agent tools
```

替换示例地址为平台可达的 MCP 地址。`SKILL.md` 的 YAML 头包含 `name` 和 `description`。新增 MCP 默认每次询问，只有明确指定 `--allow` 才默认允许调用。可在“工作区 → 沙箱工具权限”单独控制托管环境中的命令和文件操作。工作区有多个时使用 `--workspace <id>`。若发布成功但绑定冲突，重新核对 Agent 配置，再用已发布版本执行 `workspace adopt`。新版本保留 Agent 已声明的自定义覆盖项。

## 设备与执行位置

从浏览器切到 CLI 时，在同一个服务上打开会话即可。需要用自己的模型服务或访问本机文件时，可以单独选择执行位置。**云端仍然保存原会话、消息、任务、模型输出和允许返回的工具结果。** 设备上的工作目录不会自动同步到云端。

| 目标 | Pi 推理 | 文件工具 |
| --- | --- | --- |
| 设备随时可以关机 | 云端 | 云端 |
| 只使用本机资料 | 云端 | 选定设备上的 `read_file`，可选 `write_file` |
| 使用自己配置的模型服务 | 选定设备发起模型请求 | 仍可留在云端，或按工具分别选择设备 |

执行位置只允许已登录的私有会话所有者修改。使用启用身份验证的平台，打开新的个人会话，保持主会话处于空闲状态。共享会话、待审批、排队、运行中及结果待核实等情况可能阻止切换。先用 `agentrt placement` 查看实际限制。模型或工具目标离线时，在途任务等待原绑定恢复，避免切换设备后重复写入。

### 配对与确认

在设备端登录目标平台，选择只包含可共享文件的专用目录。配对返回设备 ID。在该设备保留运行窗口，为指定会话提供服务。

```sh
mkdir -p ./notes
agentrt device pair desk --root ./notes
agentrt device run "$DEVICE_ID" --session "$SESSION_ID"
```

默认只提供读取。加 `--allow-write` 后可创建新文件，不覆盖已有文件。需要由该设备执行模型请求时，在设备上配置 `OPENAI_BASE_URL`、`OPENAI_API_KEY`，启动时加 `--inference`。模型凭据留在设备上。请核对模型服务地址和允许发给它的对话内容。云端仍负责准备输入、压缩历史、审批及记录结果。

在另一终端查看当前会话，把准备调整的工具和设备写入命令。未带确认参数时只显示预览。检查 `current`、`next`、模型服务地址、工作区标识和 `blockers`。

```sh
agentrt placement --session "$SESSION_ID"
agentrt placement tool read_file "$DEVICE_ID" --session "$SESSION_ID"
```

预览通过后，取本次输出的 `revision` 和 `digest` 作为 `REVISION` 和 `DIGEST`。确认时可直接把输出中的 `apply` 参数追加到刚才的目标命令。

```sh
agentrt placement tool read_file "$DEVICE_ID" --session "$SESSION_ID" --revision "$REVISION" --confirm "$DIGEST" --yes
```

需要切换推理位置时用 `agentrt placement harness "$DEVICE_ID"`，同样先预览并核对新摘要。用 `cloud` 替换设备 ID 可把单项切回云端。多项依赖同一台已离线设备时，使用 `agentrt placement cloud` 一次性预览并确认全部切回云端。修改只作用于后续请求。若登录身份、会话、目标、设备目录或模型服务发生变化，旧摘要会失效。设备无法接收私有记忆、受限工具结果或不兼容的 Pi 检查点时，请保留云端执行。也可在 Web Chat 或个人工作台的“执行位置”面板检查并确认。

### 创建时绑定专用只读工具

默认情况下，推理和工具都在托管环境执行。需要读取自己电脑上的资料时，可以给**新建的个人会话**增加一台设备。推理、记忆和其他工具继续在平台执行。只有 `device_read_file` 由指定设备处理。每次读取前，请先核对设备和文件路径。批准后，文件内容会传回平台，进入任务记录和模型上下文。

配对需要启用身份验证，免登录的 `LocalDev` 模式不提供设备接入。在存放文件的设备上登录 CLI，选一个只存放可分享资料的专用目录。配对命令返回设备 ID，绝对路径留在本机。远程部署使用 HTTPS，本机调试可使用回环地址。

```bash
mkdir -p ./notes
tools/managed-native.sh cli device pair laptop --root ./notes
tools/managed-native.sh cli device list
# 填入配对结果中的设备 ID，在当前终端保持运行
DEVICE_ID='替换为设备 ID'
tools/managed-native.sh cli device run "$DEVICE_ID"
```

在 Web Chat 新建会话，选择“工具执行位置 → 托管环境 + laptop”。也可以从另一个终端新建，或者在 ACP 进程的环境变量中设置 `AGENTRT_DEVICE`。已有会话保持创建时的绑定。要更换设备或切回纯托管模式，请新建会话。

```bash
DEVICE_ID='替换为同一个设备 ID'
tools/managed-native.sh cli new '个人资料' --device "$DEVICE_ID"
tools/managed-native.sh cli send '请读取 note.txt 并概括主要内容'
```

- **目录边界**　仅支持专用目录下的 UTF-8 文本，扩展名为 `.txt` 或 `.md`，每个文件最多 64 KiB。使用相对路径。隐藏路径、软链接、硬链接、跨目录访问、写文件和执行命令均不开放。不要把凭据、密钥或敏感资料放进该目录。
- **离线和恢复**　退出设备进程后，已批准的读取可以等待设备上线。在同一台设备上重新运行 `device run` 即可接续，原任务无需重发。失去租约后可能重新读取文件，平台对同一次调用只采纳一份有效结果。取消生效后，迟到的读取结果会被拒绝。
- **解除配对**　在 Web Chat 新建会话的设备选择器中撤销，或运行 `tools/managed-native.sh cli device revoke <device-id> --yes`。撤销后，等待中的读取失败，设备凭据失效。撤销不会清除先前已提交的内容。`logout` 和关闭终端都不会撤销配对。设备凭据单独保存在 `~/.agentrt/managed/devices/`，可用 `AGENTRT_HOME` 调整位置。

开发环境使用内置测试模型时，可在专用目录的 `note.txt` 中写入测试文本 `paired-file-marker`，向新建的设备会话发送 `device-mixed-probe`。平台先访问个人记忆，再请求读取文件。批准后，看到 `Device result received` 即可确认结果已经回到原任务。自然语言请求需要配置支持工具调用的模型。

## 跨服务或框架迁移

`agentrt connect` 改变客户端默认连接。若要把部分历史带到另一个服务或不同 Harness，需要创建一段新会话。使用原会话所有者身份，在私有会话空闲后导出。以下命令假设已分别为本地与云端配置登录信息。清除会覆盖连接的全局地址、令牌环境变量，核对目标地址与账号。

```sh
agentrt transfer export "$SESSION_ID" --mode local --last 3 --out context.json
agentrt transfer inspect context.json
agentrt transfer import context.json --mode cloud --agent "$AGENT_ID" --confirm "$DIGEST" --request move-001
```

逐条检查预览中的来源、用户输入、回复和附带文本。把预览中的 `digest` 赋给 `DIGEST`，确认目标服务可接收这些数据后再导入。导出文件包含明文，请妥善保存。也可用多个 `--turn` 选择已完成的任务，用 `--summary-only --summary "…"` 只传摘要，或以 `--text NAME=FILE` 明确加入文本资源。最多 32 轮、16 项文本资源，合计不超过 96 KiB。

导入返回关联的新会话 ID，保留来源信息，首次提交新请求后才开始推理。目标服务使用自己的 Agent 版本、模型、工具和权限。原生检查点、设备绑定、工作目录、登录凭据、审批和在途执行记录不会随文本迁移。重试同一次导入请沿用请求号、目标 Agent 和原预览。

## 身份和编辑器接入

命令行和 ACP 使用同一个凭据目录，默认为 `~/.agentrt/managed`，可用 `AGENTRT_HOME` 指定父目录。凭据文件权限为 `0600`。也可用 `AGENTRT_TOKEN_FILE` 或 `AGENTRT_TOKEN` 提供平台访问令牌，服务地址由 `AGENTRT_URL` 指定。使用 `cli logout` 退出。工作空间默认取登录用户的个人空间，用 `cli spaces` 查看有权访问的空间。团队空间使用 `--tenant` 和 `--namespace` 或环境变量 `AGENTRT_TENANT`、`AGENTRT_NAMESPACE` 明确指定。

在支持 ACP 的编辑器中，把进程命令设为本项目 `tools/managed-native.sh` 的绝对路径，参数为 `["acp"]`。默认按 CLI 的规则选择 Agent，也可以用 `AGENTRT_AGENT` 指定 ID。编辑器可列出和加载已有会话、回放消息、发起文本任务、处理权限请求和取消任务。工具由平台管控，在编辑器中加载会话不会自动上传本地工作区。

编辑器可用 `/status`、`/watch [turnId]` 查看或继续跟踪已有请求，`/steer` 补充指令，`/cancel-turn` 取消，`/members` 和 `/share` 管理协作。用 `/placement` 查看位置，`/placement read_file=设备ID` 预览调整，核对后在一分钟内执行 `/confirm-placement 确认码`。恢复连接只需重新加载已有会话并跟踪任务，避免再次发送原问题。

## Agent SDK

Node.js 和浏览器使用 `@agentrt/agent-sdk` 导出的 `ManagedAgentClient`。也可从 `@agentrt/agent-sdk/managed` 引入。Java 使用平台的 [ManagedSessionClient](../sdk/agent/java/README_zh.md)，见 [Java 跨端续聊示例](../examples/managed/PersonalChat.java)。

```ts
import { ManagedAgentClient } from "@agentrt/agent-sdk";

const client = await ManagedAgentClient.connect(endpoint, token);
const session = client.open(sessionId);
const { snapshot, capabilities } = await session.bootstrap();
renderSession(snapshot);
const task = await session.submit("继续上次的工作", { requestId });

for await (const item of session.watch({
  cursor: snapshot.cursor,
  sequence: snapshot.sequence,
  signal,
})) {
  if (item.type === "snapshot") {
    renderSession(item.snapshot);
    const turn = item.snapshot.turns.find(t => t.turnId === task.turnId);
    if (turn && ["succeeded", "failed", "canceled"].includes(turn.status)) break;
  }
  if (item.type !== "committed") continue;
  applyEvent(item.event);
  if (item.event.turnId === task.turnId &&
      ["run.succeeded", "run.failed", "run.cancelled"].includes(item.event.type)) break;
}
```

初次打开时也可直接订阅 `session.watch({ fromSnapshot: true })`。断线自动从最后消费的游标读取，游标过期或检测到事件缺口时以新快照替换本地视图。恢复快照可能已经包含终态，等待特定任务的程序也应检查快照。仅临时显示的增量文本不推进游标。审批使用待处理项的逻辑 `turnId` 和 `interactionId`。平台的 `runId` 回执指向同一逻辑任务，工具记录内部的执行尝试 ID 可能随恢复而改变。

可用 `client.ensurePersonalAgent()` 取回 `{ agent, definition }`。`client.memory(storeId)` 和 `client.workspace(workspaceId)` 提供对应的资源操作。`session.listMessages()` 返回消息，`session.listEvents()` 返回事件。分支操作前可以检查 `capabilities.fork`，提交结果不确定时用 `session.receipt(requestId)` 核对。SDK 不会用新的请求 ID 自动重发。

### 使用 SDK 调整云端会话

读取 `placement()` 后把设备、目录、模型地址和限制展示给用户。用户确认后基于同一份视图提交配置。若版本或设备配置变化，请再次获取并确认。

```ts
const view = await session.placement();
if (view.blockers.length) throw new Error(view.blockers.join(", "));
// 确认后仅改变读取工具的位置，保留其他绑定
const next = await session.configurePlacement(
  view, { tools: { read_file: selectedDeviceId } }, requestId,
);
await session.submit(text, {
  requestId: nextRequestId, expectedPlacementRevision: next.revision,
});
```

`harnessDevice` 指定推理设备。将对应的字段设为 `null` 可恢复到云端。Node.js 设备进程通过 `@agentrt/agent-sdk/node` 的 `runSessionDevice` 按会话提供能力。

### 使用 SDK 绑定专用只读工具

```ts
const devices = await client.devices();
const device = devices.find(d => d.id === selectedDeviceId);
if (!device) throw new Error("设备不可用");
const session = await client.createSession({ agentId, deviceId: device.id });
```

Node.js 应用可从 `@agentrt/agent-sdk/node` 引入 `pairDirectory(client, name, directory)` 和 `runDevice(id, signal)`，复用 CLI 的本地目录限制和设备凭据。`client.revokeDevice(id)` 解除配对。自定义设备端用 `DeviceHandsClient` 认领、续租和提交回执，设备进程只需要配对返回的专用令牌。不要把用户登录凭据交给设备端。

## 离线部署与验证

准备好本地平台的运行依赖并安装工作区依赖后，可以用 `tools/managed-native.sh release /绝对路径/新目录` 完成构建、契约检查、初始化、运行版本检查、客户端回归和打包。用专用测试环境执行。已有构建可单独运行 `tools/managed-native.sh bundle /绝对路径/新目录`，打包前请确认镜像来自当前源码。发布清单记录两个仓库的提交、源码指纹、SDK 哈希、镜像 ID 和文件校验和。打包时不会复制数据库或本地登录凭据。

在与镜像架构相同的机器上准备 Docker Compose、Python 3、Bash 和 OpenSSL。启动 CLI 和 ACP 还需 Node.js 22。首次运行会生成独立的 `local/.env`，请妥善保存。默认监听本机 18081 端口，Compose 项目为 `agentrt-offline`，命令行配置目录默认为 `~/.agentrt-offline`。

```bash
cd /绝对路径/新目录
./run.py verify
./run.py up
./run.py ps
./run.py cli --help
./run.py down
```

`down` 保留数据卷。迁移已有环境前备份数据库并核对 Durable 存储格式、运行版本和在途任务。校验通过只说明包内容与记录匹配。空库启动不验证旧存储升级兼容性。

## 验证

在源码目录中使用 `tools/managed-native.sh test-team` 验证多人协作。`AGENTRT_TEST_TEAM_FAULTS=1 tools/managed-native.sh test-team` 仅限独占的本机开发栈，会替换 Agent Service 和 Tool Worker，临时加入测试代理，分别丢弃写入回执和拦下一次请求。运行中的离线包可用 `tools/managed-native.sh test-bundle /绝对路径/新目录` 检查。测试需要开发机上的 Java、Playwright、Node 和项目依赖。

单独验证渠道交付时运行 `tools/managed-native.sh test-delivery`。可用 `AGENTRT_TEST_SESSIONS=1000` 调整生成的历史会话数，用 `AGENTRT_TEST_SUBSCRIBERS=64` 调整并发订阅数。测试会在本机平台创建用户、会话和业务单，使用本地模型及渠道替身。要同时运行飞书调度器与本地 Java 服务的联调，设置 `AGENTRT_TEST_DM_LIVE=1`，并把 `CONTROL_PLANE_TEST_POSTGRES_DSN` 指向单独的、可丢弃的 PostgreSQL 测试数据库，避免使用平台自身或生产数据库。

在专用开发环境执行 `tools/managed-native.sh test-clients`。首次执行前在平台的 `cloud-agents/control-plane/console` 目录运行 `npx playwright install chromium`。验收使用真实 Control Plane、Durable Runtime、PostgreSQL、RocketMQ 和本地 Hands，创建测试 Agent、环境、会话和产物，使用本地测试模型。它覆盖 CLI、桌面和移动视口、ACP、TypeScript 与 Java SDK 的交叉操作。用 `tools/managed-native.sh test-management` 单独验证个人身份、记忆和工作区管理。测试会创建普通账号，结束时停用该账号，数据保留在本地开发库中。

`tools/managed-native.sh test-sharing` 单独验证四个账号的邀请、角色权限、渠道重投、审批竞争、撤权和过期。渠道消息在本地测试环境中模拟，无需配置外部机器人。独占测试环境可用 `AGENTRT_TEST_RESTART=1 tools/managed-native.sh test-sharing` 在审批期间替换 Agent Service 容器，检查会话授权、渠道凭据、原任务和待办能否恢复。

`tools/managed-native.sh test-devices` 单独验证设备配对、拒绝、混合调用、离线续接、取消和撤销。仅在独占的本地测试环境使用 `AGENTRT_TEST_RESTART=1 tools/managed-native.sh test-devices`，这会在等待设备时替换 Agent Service 容器。

`tools/managed-native.sh test-tasks` 验证并行委派、部分失败、跨端审批、异步汇报、取消、触发去重和通知。在独占本地环境运行 `AGENTRT_TEST_RESTART=1 tools/managed-native.sh test-tasks`，会在等待子任务审批时替换 Agent Service 实例。
