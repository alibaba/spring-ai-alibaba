import { useState } from 'react'
import { PageMetadata, SkipToContentFallbackId } from '@docusaurus/theme-common'
import { useKeyboardNavigation } from '@docusaurus/theme-common/internal'
import Link from '@docusaurus/Link'
import useBrokenLinks from '@docusaurus/useBrokenLinks'
import SkipToContent from '@theme/SkipToContent'
import LayoutProvider from '@theme/Layout/Provider'
import { HomeFooter, Navigation } from '../components/RuntimeHome/Navigation'
import RuntimeArt from '../components/RuntimeHome/RuntimeArt'
import RuntimeMetadata from '../components/RuntimeHome/RuntimeMetadata'
import ProductMap from '../components/RuntimeHome/ProductMap'
import ClientExamples from '../components/RuntimeHome/ClientExamples'
import { docs, Icon, useCopy } from '../components/RuntimeHome/shared'
import { RUNTIME_VERSION } from '../hooks/useRuntimeModules'
import styles from './index.module.css'

function Hero() {
  const t = useCopy()
  return (
    <section className={styles.hero}>
      <div className={styles.heroCopy}>
        <Link className={styles.release} to={docs + '/'}>
          <span /> {t('产品文档', 'Documentation')} · v{RUNTIME_VERSION} <Icon name="arrow" size={14} />
        </Link>
        <h1>Agent <span>Runtime</span></h1>
        <p>
          {t('让 Agent 在断线、重启和长时间等待后，继续完成同一个任务。', 'Keep agent tasks running across disconnects, restarts and long waits.')}
          <br />{' '}
          {t('用熟悉的框架构建 Agent，在本地运行，或为团队提供托管服务。', 'Build with your preferred framework. Run locally or host agents for your team.')}
        </p>
        <div className={styles.buttons}>
          <Link className={styles.primary} to={docs + '/quick-start'}>{t('快速开始', 'Get started')} <Icon name="arrow" /></Link>
          <Link className={styles.secondary} to="#products"><Icon name="book" /> {t('查看指南', 'Explore guides')}</Link>
        </div>
      </div>
      <div className={styles.landscape}><RuntimeArt /></div>
    </section>
  )
}

function Products() {
  useBrokenLinks().collectAnchor('products')
  const t = useCopy()
  return (
    <section id="products" className={styles.products}>
      <h2>{t('从运行一个 Agent 开始', 'Start by running an agent')}</h2>
      <p className={styles.lead}>{t('先在本地验证任务恢复，再按需托管 Agent，或从不同终端加入同一会话。', 'Try task recovery locally, then host an agent for your team or join the same session from another client.')}</p>
      <ProductMap />
      <Link to={docs + '/choose'} className={styles.textLink}>{t('比较接入方式与 SDK', 'Compare integrations and SDKs')} <Icon name="arrow" /></Link>
    </section>
  )
}

function Recovery() {
  const t = useCopy()
  const [selected, setSelected] = useState(0)
  const scenarios = [
    {
      icon: 'restart',
      title: t('执行实例重启', 'A worker restarts'),
      body: t('Runtime 保存每一步已提交的结果。新实例认领原任务，读回检查点，继续处理剩下的步骤。', 'Runtime saves committed results. A compatible worker claims the original task, reads its checkpoint and continues with the next step.'),
      href: '/runtime/recovery',
      events: [
        ['10:04:10', t('保存模型输出和工具结果', 'Model output and tool result saved'), 'Worker A'],
        ['10:04:13', t('执行进程意外退出', 'Worker process stopped'), 'Worker A'],
        ['10:04:42', t('接管任务，恢复检查点', 'Claimed task and restored checkpoint'), 'Worker B'],
        ['10:04:43', t('读回工具结果，继续推理', 'Tool result loaded for inference'), 'Worker B'],
      ],
    },
    {
      icon: 'devices',
      title: t('客户端断开连接', 'A client disconnects'),
      body: t('任务在服务端独立运行。从另一台设备打开同一会话，先读当前快照，再订阅后续变化。', 'Work continues on the server. Reopen the session on another device, read a current snapshot and subscribe to new events.'),
      href: '/sdk/events',
      events: [
        ['10:04:10', t('关闭终端，停止订阅', 'Terminal disconnected'), 'CLI'],
        ['10:04:11', t('后台继续调用工具', 'Tool continues in the background'), 'Runtime'],
        ['10:04:42', t('在浏览器打开原会话', 'Session opened in browser'), 'Web Chat'],
        ['10:04:43', t('读取快照，恢复事件订阅', 'Snapshot loaded and stream resumed'), 'Web Chat'],
      ],
    },
    {
      icon: 'pause',
      title: t('等待审批或工具结果', 'An approval takes time'),
      body: t('等待条件和调用标识一并保存。执行实例可以释放资源，等审批通过或工具回传结果，再由可用实例继续推理。', 'The runtime saves the wait condition and call ID. Workers can release compute until an approval or tool result arrives.'),
      href: '/runtime/tools',
      events: [
        ['10:04:10', t('工具调用等待人工审批', 'Tool call awaiting approval'), 'Runtime'],
        ['10:04:11', t('释放执行资源', 'Released worker resources'), 'Worker A'],
        ['11:23:06', t('审批人核对参数并批准', 'Reviewer approved the arguments'), 'Web Chat'],
        ['11:23:17', t('保存工具回执，唤醒任务', 'Tool receipt saved and task resumed'), 'Runtime'],
      ],
    },
  ] as const
  const scenario = scenarios[selected]
  return (
    <section className={styles.section} id="execution">
      <div className={styles.kicker}>Durable Runtime</div>
      <h2>{t('中断后，', 'After an interruption, ')}<em>{t('从上次的进度继续', 'pick up where you left off.')}</em></h2>
      <p className={styles.lead}>{t('一次请求对应一个任务（Turn）。即使连接和执行实例发生变化，任务 ID 依然不变。', 'Each request becomes a Turn. Its ID stays the same across connections and worker changes.')}</p>
      <div className={styles.recovery}>
        <div>
          {scenarios.map((item, index) => (
            <button type="button" className={styles.choice} key={item.icon} onClick={() => setSelected(index)}
              aria-pressed={selected === index} aria-controls="turn-example">
              <Icon name={item.icon} size={23} />
              <span>{item.title}{selected === index && <small>{item.body}</small>}</span>
              <Icon name="arrow" />
            </button>
          ))}
        </div>
        <div className={styles.journal} id="turn-example" aria-live="polite" aria-atomic="true">
          <div className={styles.journalHeader}>
            <span><Icon name="terminal" /> {t('执行记录示意', 'Example execution log')}</span>
            <code>Turn #042</code>
          </div>
          <ol key={scenario.icon}>
            {[
              ['10:04:08', t('请求已受理', 'Request accepted'), 'Runtime'],
              ...scenario.events,
              [selected === 2 ? '11:23:19' : '10:04:46', t('结果已保存，任务完成', 'Result saved and task completed'), 'Runtime'],
            ].map(([time, event, actor], index) => (
              <li key={time} data-interrupt={index === (selected === 0 ? 2 : 1)}>
                <time>{time}</time><i /><span>{event}</span><small>{actor}</small>
              </li>
            ))}
          </ol>
          <Link className={styles.textLink} to={docs + scenario.href}>{t('了解工作原理', 'See how it works')} <Icon name="arrow" size={16} /></Link>
        </div>
      </div>
    </section>
  )
}

function Deployment() {
  const t = useCopy()
  const modes = [
    ['terminal', 'App Server', t('在本机运行', 'On your machine'), t('内嵌 Pi 或 TypeScript，或启动 Codex 子进程。用 SQLite 保存进度，重启后继续。', 'Embed Pi or TypeScript, or launch Codex as a subprocess. SQLite keeps your work across restarts.'), '/runtime/app-server'],
    ['server', 'Durable Runtime', t('独立部署', 'On your infrastructure'), t('多个应用共用执行服务和 PostgreSQL。推理与工具执行可以分别扩容，也能部署到不同网络。', 'Share execution and PostgreSQL across applications. Scale model and tool workers separately, even across networks.'), '/runtime/deployment'],
    ['cloud', 'Cloud Agents', t('为团队托管', 'For your team'), t('在自己的环境里托管 Pi，发布多个 Agent，统一管理工具、工作区和成员权限。', 'Host Pi in your own environment. Publish multiple agents and manage their tools, workspaces and access.'), '/cloud/overview'],
  ] as const
  return (
    <section className={styles.section} id="deployment">
      <div className={styles.kicker}>Deployment</div>
      <h2>{t('选择适合你的', 'Choose where your agents ')}<em>{t('运行方式', 'run')}</em></h2>
      <div className={styles.modes}>
        {modes.map(([icon, title, label, description, href]) => (
          <Link key={title} className={styles.mode} to={docs + href}>
            <div><Icon name={icon} size={25} />{label}<Icon name="external" /></div>
            <h3>{title}</h3>
            <p>{description}</p>
          </Link>
        ))}
      </div>
    </section>
  )
}

function Questions() {
  const t = useCopy()
  const questions = [
    [t('使用 Spring AI 开发 Agent，需要部署 Cloud Agents 吗？', 'Does Spring AI require Cloud Agents?'),
      t('可以直接使用 Spring AI Starter 连接自部署的 Runtime。Cloud Agents 提供统一的 Pi 托管环境，适合通过指令、模型和工具配置来发布团队 Agent。', 'The Spring AI starter connects directly to a self-hosted runtime. Cloud Agents runs Pi and lets teams publish agents by configuring instructions, models and tools.'), '/choose'],
    [t('如何接入不同的 Agent 开发框架和 Harness？', 'How do I integrate an agent framework or harness?'),
      t('Spring AI 和 AgentScope 应用可用对应的 Starter。Pi 和 Codex 可由 App Server 启动，也能在原 CLI 中只委派选定任务。委派时，外层对话仍由原助手保存。', 'Use a starter for Spring AI or AgentScope. App Server can launch Pi or Codex, or you can delegate selected tasks from your existing CLI. In the latter case the original assistant keeps the outer conversation.'), '/runtime/harnesses'],
    [t('恢复时会重复调用模型或工具吗？', 'Can recovery repeat a model or tool call?'),
      t('已提交的结果可以复用。推理中断且没有完整结果时，可能重新请求模型。对已发出但回执不明的外部写入，需要先查询原操作或使用幂等键确认结果。', 'Committed results can be reused. Incomplete inference may require a new model request. For external writes with an unknown outcome, check the original operation or use an idempotency key before retrying.'), '/runtime/recovery'],
    [t('关掉电脑后，Agent 还能继续工作吗？', 'Can I turn off my laptop while an agent works?'),
      t('完全在本机运行时，关机会暂停执行，使用原数据目录重启服务即可恢复。如果由云端托管，推理和云端工具可以继续工作。涉及本机文件的操作仍然需要已配对的设备在线。', 'A local App Server pauses when the machine is off. Restart it with the same data directory to resume. Hosted inference and cloud tools can keep working. Reads from your laptop still require the paired device to be online.'), '/cloud/devices'],
    [t('怎样从另一个客户端接手同一任务？', 'How can I continue from another client?'),
      t('使用有权限的身份连接同一个服务，打开原会话。CLI、Web Chat、ACP 和 SDK 都能读取任务进展。切换服务地址不会迁移会话。', 'Connect to the same service with an authorized identity and reopen the session. Follow progress from CLI, Web Chat, ACP or the SDK. Switching endpoints does not migrate a session.'), '/sdk/overview'],
    [t('多个子 Agent 可以同时工作吗？', 'Can subagents work in parallel?'),
      t('可以。主 Agent 可将工作拆给多个子 Agent，等待各自的结果，也可以先回答用户，再由后台任务完成后向原会话汇报。', 'Yes. The primary agent can wait for parallel subtasks or respond immediately and have a background job report back to the same session later.'), '/cloud/tasks'],
  ]
  return (
    <section className={styles.questions}>
      <h2>{t('常见问题', 'Frequently asked questions')}</h2>
      {questions.map(([question, body, href]) => (
        <details key={question}>
          <summary>{question}<Icon name="plus" size={21} /></summary>
          <p>{body} <Link to={docs + href}>{t('了解更多', 'Learn more')} →</Link></p>
        </details>
      ))}
    </section>
  )
}

export default function Home() {
  useKeyboardNavigation()
  const t = useCopy()
  return (
    <LayoutProvider>
      <RuntimeMetadata>
        <PageMetadata title="Agent Runtime"
          description={t('Agent Runtime 为不同框架构建的 Agent 保存会话和执行进度，支持中断恢复、Cloud Agents 托管和多端协作。', 'Agent Runtime persists sessions and execution progress across frameworks. Resume interrupted work, host agents on Cloud Agents and collaborate across clients.')} />
      </RuntimeMetadata>
      <SkipToContent />
      <div className={styles.home}>
        <Navigation />
        <main id={SkipToContentFallbackId}>
          <Hero />
          <Products />
          <Recovery />
          <ClientExamples />
          <Deployment />
          <Questions />
          <section className={styles.cta}>
            <h2>{t('在本地试一次任务恢复', 'Resume your first agent task')}</h2>
            <p>{t('用内置演示模型验证重启前后的任务 ID。无需模型密钥。', 'Restart the demo and verify the same Turn ID. No model key required.')}</p>
            <Link className={styles.primary} to={docs + '/quick-start'}>{t('开始本地体验', 'Try it locally')} <Icon name="arrow" /></Link>
          </section>
        </main>
        <HomeFooter />
      </div>
    </LayoutProvider>
  )
}
