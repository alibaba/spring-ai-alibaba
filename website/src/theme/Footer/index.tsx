import React from 'react'
import useDocusaurusContext from '@docusaurus/useDocusaurusContext'
import Footer from '@theme-original/Footer'
import type FooterType from '@theme/Footer'
import type { WrapperProps } from '@docusaurus/types'
import { RUNTIME_VERSION } from '../../hooks/useRuntimeModules'
import useSiteDocsVersion from '../../hooks/useSiteDocsVersion'
import projectConfig from '../../../project.config'

type Props = WrapperProps<typeof FooterType>

export default function FooterWrapper(props: Props): React.ReactElement {
  const { i18n } = useDocusaurusContext()
  const description = i18n.currentLocale === 'en'
    ? 'Build, host and collaborate with agents on Durable Runtime.'
    : '通过 Durable Runtime 开发、托管 Agent，跨端协作。'
  const isRuntime = useSiteDocsVersion() === RUNTIME_VERSION
  return (
    <>
      <Footer {...props} />
      <div style={{
        backgroundColor: 'var(--ifm-footer-background-color)',
        color: 'var(--ifm-footer-color)',
        padding: '1rem 0 1.5rem',
        textAlign: 'center',
        borderTop: '1px solid var(--ifm-footer-border-color, rgba(0, 0, 0, 0.1))',
      }}>
        <div className="container" style={{
          maxWidth: '900px',
          margin: '0 auto',
          padding: '0 1rem',
        }}>
          <p style={{
            fontSize: '0.9rem',
            lineHeight: '1.6',
            margin: 0,
            opacity: 0.85,
          }}>
            {isRuntime ? description : projectConfig.description}
          </p>
          <p style={{
            fontSize: '0.85rem',
            marginTop: '0.75rem',
            marginBottom: 0,
            opacity: 0.75,
          }}>
            <a
              href="https://beian.miit.gov.cn/"
              target="_blank"
              rel="noopener noreferrer"
              style={{
                color: 'inherit',
                textDecoration: 'none',
              }}
            >
              浙ICP备2021005855号-33
            </a>
          </p>
        </div>
      </div>
    </>
  )
}
