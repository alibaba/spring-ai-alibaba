import type { Props } from '@theme/Footer/Links'
import FooterLinks from '@theme-original/Footer/Links'
import useSiteDocsVersion from '../../../hooks/useSiteDocsVersion'
import useRuntimeModules, { RUNTIME_VERSION } from '../../../hooks/useRuntimeModules'

export default function SiteFooterLinks(props: Props) {
  const version = useSiteDocsVersion()
  const modules = useRuntimeModules()
  if (version !== RUNTIME_VERSION) return <FooterLinks {...props} />

  return <FooterLinks links={modules.map(({ label, to }) => ({ label, to }))} />
}
