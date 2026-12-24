import { useEffect } from 'react'
import {
  useActiveDocContext,
  useActivePluginAndVersion,
  useDocsPreferredVersion,
  useVersions,
} from '@docusaurus/plugin-content-docs/client'
import type { ComponentTypesObject } from '@theme/NavbarItem/ComponentTypes'
import type { Props as SidebarProps } from '@theme/NavbarItem/DocSidebarNavbarItem'
import type { Props as VersionProps } from '@theme/NavbarItem/DocsVersionDropdownNavbarItem'
import ComponentTypes from '@theme-original/NavbarItem/ComponentTypes'
import DefaultNavbarItem from '@theme/NavbarItem/DefaultNavbarItem'
import DocSidebarNavbarItem from '@theme/NavbarItem/DocSidebarNavbarItem'
import DocsVersionDropdownNavbarItem from '@theme/NavbarItem/DocsVersionDropdownNavbarItem'
import useRuntimeModules, { RUNTIME_VERSION } from '../../hooks/useRuntimeModules'
import useSiteDocsVersion from '../../hooks/useSiteDocsVersion'

function SiteDocsVersionDropdown(props: VersionProps) {
  const active = useActivePluginAndVersion()
  const activeName = active?.activeVersion?.name
  const { preferredVersion, savePreferredVersionName } = useDocsPreferredVersion()

  useEffect(() => {
    if (activeName && activeName !== preferredVersion?.name) {
      savePreferredVersionName(activeName)
    }
  }, [activeName, preferredVersion, savePreferredVersionName])

  const pluginId = active?.activePlugin.pluginId
  const versions = useVersions(pluginId)
  const [runtime] = useRuntimeModules()
  const hasRuntime = versions.some(version => version.name === RUNTIME_VERSION)
  const otherVersions = versions.filter(v => v.name !== RUNTIME_VERSION).map(v => v.name)
  // Older plugin sections have no 3.0 counterpart. Switch to the Runtime guide.
  return (
    <DocsVersionDropdownNavbarItem
      {...props}
      docsPluginId={pluginId}
      versions={hasRuntime ? [RUNTIME_VERSION, ...otherVersions] : props.versions}
      dropdownItemsBefore={hasRuntime ? props.dropdownItemsBefore : [
        { label: RUNTIME_VERSION, to: runtime.to },
        ...(props.dropdownItemsBefore ?? []),
      ]}
    />
  )
}

function SiteDocSidebar({ docsPluginId, sidebarId, label, ...props }: SidebarProps) {
  const versionName = useSiteDocsVersion()
  const { activeDoc } = useActiveDocContext(docsPluginId)
  const versions = useVersions(docsPluginId)
  const modules = useRuntimeModules()

  if (versionName === RUNTIME_VERSION) {
    if (docsPluginId) return null
    return (
      <>
        {modules.map(item => (
          <DefaultNavbarItem
            key={item.id}
            exact
            {...props}
            className="runtime-module"
            isActive={() => activeDoc?.sidebar === item.id}
            label={item.label}
            to={item.to}
          />
        ))}
      </>
    )
  }

  const link = versions.find(version => version.name === versionName)?.sidebars?.[sidebarId]?.link

  if (!link) {
    return <DocSidebarNavbarItem {...props} docsPluginId={docsPluginId} sidebarId={sidebarId} label={label} />
  }

  return (
    <DefaultNavbarItem
      exact
      {...props}
      isActive={() => activeDoc?.sidebar === sidebarId}
      label={label ?? link.label}
      to={link.path}
    />
  )
}

const componentTypes: ComponentTypesObject = {
  ...ComponentTypes,
  docsVersionDropdown: SiteDocsVersionDropdown,
  docSidebar: SiteDocSidebar,
}

export default componentTypes
