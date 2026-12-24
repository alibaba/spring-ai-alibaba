import useDocusaurusContext from '@docusaurus/useDocusaurusContext'
import { RUNTIME_VERSION } from '../../hooks/useRuntimeModules'
import projectConfig, { getGitHubUrls } from '../../../project.config'

export const docs = `/docs/${RUNTIME_VERSION}`
export const github = getGitHubUrls(projectConfig)
export const source = `${github.repo}/tree/feat/durable-runtime-standalone`

export function useCopy() {
  const { i18n } = useDocusaurusContext()
  return (zh: string, en: string) => i18n.currentLocale === 'en' ? en : zh
}

const paths = {
  arrow: 'M4 12h16m-6-6 6 6-6 6',
  external: 'M5 19 19 5M6 5h13v13',
  chevron: 'm6 9 6 6 6-6',
  menu: 'M3 6h18M3 12h18M3 18h18',
  close: 'm5 5 14 14m0-14L5 19',
  book: 'M12 6c-3-2-6-2-10-2v15c4 0 7 0 10 2 3-2 6-2 10-2V4c-4 0-7 0-10 2v15',
  globe: 'M22 12a10 10 0 1 1-20 0 10 10 0 1 1 20 0M2 12h20M12 2c-6 6-6 14 0 20 6-6 6-14 0-20',
  copy: 'M9 9h12v12H9zM15 6V3H3v12h3',
  check: 'm4 12 5 5L20 6',
  restart: 'M3 11a9 9 0 1 1 2 7M3 4v7h7m2-4v5l3 2',
  pause: 'M22 12a10 10 0 1 1-20 0 10 10 0 1 1 20 0M9 9v6m6-6v6',
  devices: 'M11 17H2V4h17v3m-9 10v3m-4 0h5m3-10h8v11h-8z',
  plus: 'M5 12h14M12 5v14',
  terminal: 'M3 4h18v16H3zM7 9l3 3-3 3m6 0h4',
  cloud: 'M7 19a5 5 0 1 1-1-10 7 7 0 0 1 13 2 4 4 0 0 1-1 8H7z',
  server: 'M3 3h18v7H3zM3 14h18v7H3zM7 6.5h1M7 17.5h1',
  code: 'M6 7l-5 5 5 5m12-10 5 5-5 5M14 4l-4 16',
}
export function Icon({ name, size = 18 }: { name: keyof typeof paths; size?: number }) {
  return (
    <svg width={size} height={size} viewBox="0 0 24 24" aria-hidden="true" fill="none"
      stroke="currentColor" strokeLinecap="round" strokeLinejoin="round" strokeWidth="1.8">
      <path d={paths[name]} />
    </svg>
  )
}

export function RuntimeMark() {
  return (
    <svg viewBox="0 0 36 36" width="34" height="34" aria-hidden="true" fill="none">
      <rect width="36" height="36" rx="10" fill="#3866ff" />
      <path d="M18 18c-3.8-5.6-5-6.3-7-6.3a6.3 6.3 0 0 0 0 12.6c2 0 3.2-.7 7-6.3s5-6.3 7-6.3a6.3 6.3 0 0 1 0 12.6c-2 0-3.2-.7-7-6.3Z"
        stroke="white" strokeWidth="3.3" />
    </svg>
  )
}
