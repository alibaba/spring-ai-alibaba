import type { Props } from '@theme/Footer/Copyright'
import Copyright from '@theme-original/Footer/Copyright'
import { RUNTIME_VERSION } from '../../../hooks/useRuntimeModules'
import useSiteDocsVersion from '../../../hooks/useSiteDocsVersion'

export default function SiteCopyright(props: Props) {
  return useSiteDocsVersion() === RUNTIME_VERSION
    ? <Copyright copyright={`© ${new Date().getFullYear()} Agent Runtime`} />
    : <Copyright {...props} />
}
