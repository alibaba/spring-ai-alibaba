# Agent Runtime Documentation

Docusaurus site for Agent Runtime and the Spring AI Alibaba documentation archive.

## Quick Start

Ensure npm is installed locally. Then run `make install && make preview`.

## Documentation versions

[Agent Runtime 3.0](i18n/en/docusaurus-plugin-content-docs/version-3.0/overview.md) starts with how Runtime manages sessions and execution, integrates frameworks and harnesses, runs tools and supports deployment. Cloud Agents covers hosting. Clients & Collaboration covers access to the same session across devices. Keep the [Chinese pages](versioned_docs/version-3.0/), English pages, [sidebars](versioned_sidebars/version-3.0-sidebars.json) and [translations](i18n/en/docusaurus-plugin-content-docs/version-3.0.json) in sync. Entry points are `/docs/3.0/` and `/en/docs/3.0/`.

The default `2.1.x` docs are maintained in `docs`, `agents-docs`, `integration`, and `ecosystem`. The `1.x` and `2.0.x` documents and sidebars are saved under the corresponding `*_versioned_docs` and `*_versioned_sidebars` directories. Framework docs use `versioned_docs` and `versioned_sidebars`.

Change the source for the release line that provides the API shown on the page. Use relative links within a documentation section and include the archived version in cross-section links. The default version keeps the unversioned routes. English translations live under `i18n/en` and otherwise fall back to the default language.

## 3.0 diagrams and repository guides

The [repository guides](../docs/README.md) and 3.0 site share component diagrams. Edit [diagrams.mjs](../tools/docs/diagrams.mjs) and run `node tools/docs/diagrams.mjs` at the repository root to generate both languages in `docs/assets/` and `website/static/img/docs-3.0/`. Use `/img/docs-3.0/` on the site and relative paths in the repository guides. Update both copies of the text and add new pages to the sidebar.

## Starting in Chinese or English

Default (Chinese): `make preview`
English: `make preview-en`

## Build and Serve

`make build && make serve`

## Before Committing

Before committing, run `make npm-lint && make markdown` to ensure the GitHub CI passes successfully.
(PS: You may need to install CI tools. Run `make help` to view fix commands and install formatting tools.)

## Useful Tips

1. Docusaurus Markdown features - use them appropriately to make documentation structure better and more readable: https://docusaurus.io/docs/markdown-features/react
2. `make pangu-lint f=${file path}`: Automatically adds Pangu spacing for clearer and more readable document formatting
3. Chinese documentation writing guide: https://github.com/stars/yuluo-yx/lists/docs
