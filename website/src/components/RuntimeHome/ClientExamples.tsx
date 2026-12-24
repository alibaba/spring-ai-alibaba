import { useEffect, useRef, useState } from 'react'
import Link from '@docusaurus/Link'
import { Highlight, themes } from 'prism-react-renderer'
import { docs, Icon, useCopy } from './shared'
import styles from '../../pages/index.module.css'

const examples = [
  {
    name: 'TypeScript',
    language: 'typescript',
    guide: '/sdk/typescript',
    code: `import { AgentClient } from "@agentrt/agent-sdk";

const client = await AgentClient.connect({
  mode: "local",
  endpoint: "http://127.0.0.1:8100",
  token: process.env.AGENTRT_TOKEN!,
});

const session = client.open(process.env.SESSION_ID!);
const receipt = await session.receipt("demo-1");
if (receipt.found) {
  console.log(receipt.result.turnId);
}`,
  },
  {
    name: 'Java',
    language: 'java',
    guide: '/sdk/java',
    code: `import io.ma.managed.client.AgentConnection;

var client = AgentConnection.local(
    "http://127.0.0.1:8100",
    () -> System.getenv("AGENTRT_TOKEN"));

var session = client.open(System.getenv("SESSION_ID"));
var turnId = session.findTurn("demo-1");
if (turnId != null) {
    System.out.println(turnId);
}`,
  },
  {
    name: 'CLI',
    language: 'bash',
    guide: '/sdk/cli',
    code: `agentrt --session "$SESSION_ID" receipt demo-1
agentrt --session "$SESSION_ID" status
agentrt --session "$SESSION_ID" watch`,
  },
]
export default function ClientExamples() {
  const t = useCopy()
  const [example, setExample] = useState(examples[0])
  const [feedback, setFeedback] = useState('')
  const timer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined)

  useEffect(() => () => clearTimeout(timer.current), [])

  async function copy() {
    try {
      await navigator.clipboard.writeText(example.code)
      setFeedback(t('已复制', 'Copied'))
    } catch {
      setFeedback(t('请手动复制', 'Select code to copy'))
    }
    clearTimeout(timer.current)
    timer.current = setTimeout(() => setFeedback(''), 1800)
  }

  return (
    <section className={styles.examples} id="clients">
      <div className={styles.exampleLayout}>
        <div>
          <div className={styles.kicker}>{t('多端接入与协作', 'Clients & Collaboration')}</div>
          <h2>{t('换个终端，', 'Switch clients.')}<br /><em>{t('继续同一段会话', 'Keep the session.')}</em></h2>
          <p>
            {t('在 CLI 发起任务，在 Web Chat 审批工具调用，再从编辑器或应用里读回结果。每个客户端都能订阅同一条事件流。', 'Start a task in the CLI, approve a tool call in Web Chat and read the result in your editor or application. Each client can subscribe to the same event stream.')}
          </p>
          <p>
            {t('完成', 'Follow the ')}
            <Link to={docs + '/quick-start'}>{t('快速开始', 'quickstart')}</Link>
            {t('后，把会话 ID 写入环境变量 SESSION_ID，用请求号 demo-1 查回原任务。使用 SDK 时还需设置 AGENTRT_TOKEN。', ', then set SESSION_ID to the session ID and look up request demo-1. For the SDKs, also set AGENTRT_TOKEN.')}
          </p>
          <Link className={styles.textLink} to={docs + example.guide}>
            {t('查看', 'Read the ')} {example.name} {t('接入指南', 'guide')} <Icon name="arrow" />
          </Link>
        </div>
        <div className={styles.editor}>
          <div className={styles.languages}>
            {examples.map(item => (
              <button type="button" key={item.name} aria-pressed={example === item}
                onClick={() => { setExample(item); setFeedback('') }}>
                {item.name}
              </button>
            ))}
            <button type="button" aria-label={t('复制代码', 'Copy code')} onClick={copy}>
              <span role="status">{feedback}</span><Icon name="copy" size={16} />
            </button>
          </div>
          <Highlight theme={themes.vsDark} code={example.code} language={example.language}>
            {({ tokens, getLineProps, getTokenProps }) => (
              <pre tabIndex={0} aria-label={example.name}>
                {tokens.map((line, i) => (
                  <div key={i} {...getLineProps({ line })}>
                    {line.map((token, key) => <span key={key} {...getTokenProps({ token })} />)}
                  </div>
                ))}
              </pre>
            )}
          </Highlight>
        </div>
      </div>
    </section>
  )
}
