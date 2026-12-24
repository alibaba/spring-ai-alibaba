import type { ReactNode } from 'react'
import { TitleFormatterProvider } from '@docusaurus/theme-common/internal'
import Head from '@docusaurus/Head'
import { PageMetadata } from '@docusaurus/theme-common'
import { useCopy } from './shared'

export default function RuntimeMetadata({ children }: { children: ReactNode }) {
  const t = useCopy()
  return (
    <TitleFormatterProvider formatter={params => params.defaultFormatter({ ...params, siteTitle: 'Agent Runtime' })}>
      {children}
      <PageMetadata image={t('/img/docs-3.0/share-zh.png', '/img/docs-3.0/share-en.png')} />
      <Head>
        <meta property="og:site_name" content="Agent Runtime" />
        <meta name="keywords" content="Agent Runtime, Durable Runtime, Cloud Agents, Spring AI, AgentScope, Pi, Codex, ACP, Client SDK" />
      </Head>
    </TitleFormatterProvider>
  )
}
