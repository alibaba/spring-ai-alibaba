import { useEffect, useRef, useState } from 'react'
import Link from '@docusaurus/Link'
import useDocusaurusContext from '@docusaurus/useDocusaurusContext'
import NavbarColorModeToggle from '@theme/Navbar/ColorModeToggle'
import SearchBar from '../PagefindSearch/PagefindSearch'
import AnnouncementBar from '../AnnouncementBar'
import GitHub from './GitHub'
import { docs, github, Icon, RuntimeMark, source, useCopy } from './shared'
import styles from './navigation.module.css'

function Brand() {
  return (
    <Link to="/" className={styles.brand}>
      <RuntimeMark /> Agent Runtime
    </Link>
  )
}

function useLinks() {
  const t = useCopy()
  return [
    {
      title: t('产品', 'Products'),
      links: [
        ['Runtime', docs + '/'],
        ['Cloud Agents', docs + '/cloud/overview'],
        [t('多端协作', 'Clients & Collaboration'), docs + '/sdk/overview'],
      ],
    },
    {
      title: t('文档', 'Docs'),
      links: [
        [t('快速开始', 'Quickstart'), docs + '/quick-start'],
        [t('核心架构', 'Runtime architecture'), docs + '/runtime/architecture'],
        [t('接入框架与 Harness', 'Frameworks and harnesses'), docs + '/runtime/harnesses'],
        [t('选择接入方式与 SDK', 'Choose an integration and SDK'), docs + '/choose'],
      ],
    },
    {
      title: t('历史版本', 'Archives'),
      links: [
        ['Spring AI Alibaba 2.1.x', '/docs/overview'],
        ['Spring AI Alibaba 2.0.x', '/docs/2.0.x/overview'],
        ['Spring AI Alibaba 1.x', '/docs/1.x/overview'],
      ],
    },
    {
      title: t('社区', 'Community'),
      links: [
        [t('项目团队', 'Team'), '/community/team'],
        [t('贡献指南', 'Contributing'), '/community/contributing'],
        [t('行为准则', 'Code of conduct'), '/community/code-of-conduct'],
        ['GitHub Discussions', github.discussions],
        ['GitHub Issues', github.issues],
      ],
    },
  ]
}

export function Navigation() {
  const { i18n } = useDocusaurusContext()
  const t = useCopy()
  const groups = useLinks()
  const [expanded, setExpanded] = useState('')
  const [mobile, setMobile] = useState(false)
  const nav = useRef<HTMLElement>(null)
  const toggle = useRef<HTMLButtonElement>(null)

  function close() {
    setExpanded('')
    setMobile(false)
  }

  useEffect(() => {
    if (!expanded && !mobile) return
    function dismiss(event: Event) {
      if (!nav.current?.contains(event.target as Node)) close()
    }
    document.addEventListener('pointerdown', dismiss)
    document.addEventListener('focusin', dismiss)
    return () => {
      document.removeEventListener('pointerdown', dismiss)
      document.removeEventListener('focusin', dismiss)
    }
  }, [expanded, mobile])

  return (
    <>
      <AnnouncementBar content={i18n.currentLocale === 'en' ? (
        <span>
          AI Agent Handbook · A practical guide to building, operating and governing agents.
          <a href="https://github.com/aliyun/ai-agent-handbook" target="_blank" rel="noopener noreferrer">Read the guide →</a>
        </span>
      ) : undefined} />
      <nav className={styles.nav} ref={nav} aria-label={t('站点导航', 'Main navigation')}
        onKeyDown={e => {
          if (e.key === 'Escape' && (mobile || expanded)) {
            if (mobile) toggle.current?.focus()
            else nav.current?.querySelector<HTMLButtonElement>('[aria-expanded=true]')?.focus()
            close()
          }
        }}>
        <Brand />
        <div id="home-menu" className={styles.menu} data-open={mobile}>
          {groups.map(group => (
            <div key={group.title} className={styles.group}>
              <button type="button" aria-expanded={expanded === group.title}
                onClick={() => setExpanded(expanded === group.title ? '' : group.title)}>
                {group.title} <Icon name="chevron" size={14} />
              </button>
              {expanded === group.title && (
                <div className={styles.dropdown}>
                  {group.links.map(([label, path]) => (
                    <Link to={path} key={path} onClick={close}>{label}</Link>
                  ))}
                </div>
              )}
            </div>
          ))}
          <Link to="/blog">{t('博客', 'Blog')}</Link>
          <Link className={styles.mobileSource} to={source}><GitHub /> GitHub</Link>
        </div>
        <div className={styles.actions}>
          <SearchBar compact />
          <a href={t('/en/', '/')} className={styles.locale} aria-label={t('English', '简体中文')}>
            <Icon name="globe" size={17} /> {t('EN', '中文')}
          </a>
          <NavbarColorModeToggle className={styles.theme} />
          <Link to={source} className={styles.github}><GitHub /> GitHub <Icon name="external" size={13} /></Link>
          <button type="button" ref={toggle} className={styles.toggle} aria-expanded={mobile} aria-controls="home-menu"
            aria-label={t('导航菜单', 'Menu')} onClick={() => mobile ? close() : setMobile(true)}>
            <Icon name={mobile ? 'close' : 'menu'} size={22} />
          </button>
        </div>
      </nav>
    </>
  )
}

export function HomeFooter() {
  const t = useCopy()
  const groups = useLinks()
  return (
    <footer className={styles.footer}>
      <div className={styles.columns}>
        <div>
          <Brand />
          <p>{t('为 Agent 提供持久执行能力。', 'Durable execution for AI agents.')}</p>
          <Link to={source}><GitHub /> GitHub</Link>
        </div>
        {groups.map(group => (
          <div key={group.title}>
            <strong>{group.title}</strong>
            {group.links.map(([label, path]) => <Link key={path} to={path}>{label}</Link>)}
          </div>
        ))}
      </div>
      <div className={styles.legal}>
        <span>© {new Date().getFullYear()} Agent Runtime</span>
        <a href="https://beian.miit.gov.cn/" target="_blank" rel="noopener noreferrer">浙ICP备2021005855号-33</a>
      </div>
    </footer>
  )
}
