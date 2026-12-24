import type { Props } from '@theme/Footer/LinkItem'
import LinkItem from '@theme-original/Footer/LinkItem'
import { RUNTIME_VERSION } from '../../../hooks/useRuntimeModules'
import useSiteDocsVersion from '../../../hooks/useSiteDocsVersion'

export default function VersionedFooterLink({ item }: Props) {
  const version = useSiteDocsVersion()
  // Runtime module links already include the locale and version.
  const to = version === 'current' || version === RUNTIME_VERSION
    ? item.to
    : item.to?.replace(/^\/(docs|agents|integration|ecosystem)\//, `/$1/${version}/`)
  return <LinkItem item={{ ...item, to }} />
}
