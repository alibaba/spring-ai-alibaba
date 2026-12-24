import { useVersions } from '@docusaurus/plugin-content-docs/client'
import useDocusaurusContext from '@docusaurus/useDocusaurusContext'

export const RUNTIME_VERSION = '3.0'

const sections = [
  { id: 'runtimeSidebar', zh: 'Runtime', en: 'Runtime' },
  { id: 'cloudSidebar', zh: 'Cloud Agents', en: 'Cloud Agents' },
  { id: 'sdkSidebar', zh: '多端协作', en: 'Clients & Collaboration' },
]

// The first link is the fallback for older plugins that have no 3.0 equivalent.
export default function useRuntimeModules() {
  const { i18n } = useDocusaurusContext()
  const version = useVersions('default').find(item => item.name === RUNTIME_VERSION)
  return sections.map(({ id, zh, en }) => ({
    id,
    label: i18n.currentLocale === 'en' ? en : zh,
    to: version?.sidebars?.[id]?.link?.path,
  }))
}
