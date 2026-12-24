import Link from '@docusaurus/Link'
import NavbarLogo from '@theme-original/Navbar/Logo'
import useSiteDocsVersion from '../../../hooks/useSiteDocsVersion'
import { RUNTIME_VERSION } from '../../../hooks/useRuntimeModules'
import { RuntimeMark } from '../../../components/RuntimeHome/shared'

export default function SiteLogo() {
  if (useSiteDocsVersion() !== RUNTIME_VERSION) return <NavbarLogo />
  return (
    <Link to="/" className="navbar__brand runtime-brand">
      <RuntimeMark /> Agent Runtime
    </Link>
  )
}
