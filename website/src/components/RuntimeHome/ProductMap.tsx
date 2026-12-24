import Link from '@docusaurus/Link'
import { docs, Icon, useCopy } from './shared'
import styles from './productMap.module.css'

export default function ProductMap() {
  const t = useCopy()
  const guides = [
    [t('Runtime 概览', 'Runtime overview'), '/'],
    [t('核心架构', 'Architecture'), '/runtime/architecture'],
    [t('接入框架与 Harness', 'Frameworks and harnesses'), '/runtime/harnesses'],
  ] as const
  const products = [
    {
      icon: 'cloud',
      name: 'Cloud Agents',
      detail: t('在自己的环境中托管 Pi，为团队发布 Agent，管理模型、工具、工作区和权限。', 'Host Pi on your infrastructure. Publish agents and manage models, tools, workspaces and access.'),
      action: t('为团队托管 Agent', 'Host an agent'),
      href: '/cloud/overview',
    },
    {
      icon: 'devices',
      name: t('多端接入与协作', 'Clients & Collaboration'),
      detail: t('从终端、浏览器和编辑器参与同一会话，或通过客户端 SDK 接入业务应用。', 'Join a session from the CLI, browser or editor. Use a client SDK to bring it into your app.'),
      action: t('连接一个会话', 'Connect a client'),
      href: '/sdk/overview',
    },
  ] as const
  return (
    <div className={styles.map}>
      <div className={styles.kernel}>
        <div>
          <strong><Icon name="server" size={25} />Durable Runtime</strong>
          <p>{t('用 Spring AI、AgentScope、Pi 或 Codex 运行 Agent。Runtime 保存会话和执行进度，调度可用的实例继续未完成的任务。', 'Run agents with Spring AI, AgentScope, Pi or Codex. Runtime saves sessions and progress so another worker can pick up unfinished tasks.')}</p>
        </div>
        <div className={styles.guides}>
          {guides.map(([label, path]) => (
            <Link key={path} to={docs + path}>{label}<Icon name="arrow" size={17} /></Link>
          ))}
        </div>
      </div>
      <div className={styles.products}>
        {products.map(product => (
          <Link key={product.href} to={docs + product.href} className={styles.product}>
            <span className={styles.icon}><Icon name={product.icon} size={23} /></span>
            <strong>{product.name}</strong>
            <span className={styles.detail}>{product.detail}</span>
            <span className={styles.action}>{product.action}<Icon name="arrow" size={16} /></span>
          </Link>
        ))}
      </div>
    </div>
  )
}
