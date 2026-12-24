import { useDocsVersion } from '@docusaurus/plugin-content-docs/client'
import Metadata from '@theme-original/DocItem/Metadata'
import { RUNTIME_VERSION } from '../../../hooks/useRuntimeModules'
import RuntimeMetadata from '../../../components/RuntimeHome/RuntimeMetadata'

export default function SiteMetadata() {
  if (useDocsVersion().label !== RUNTIME_VERSION) return <Metadata />
  return <RuntimeMetadata><Metadata /></RuntimeMetadata>
}
