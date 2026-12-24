import type { SidebarsConfig } from '@docusaurus/plugin-content-docs'

/**
 * Creating a sidebar enables you to:
 - create an ordered group of docs
 - render a sidebar for each doc of that group
 - provide next/previous navigation

 The sidebars can be generated from the filesystem, or explicitly defined here.

 Create as many sidebars as you want.
 */

const sidebars: SidebarsConfig = {
  docsSidebar: [
    'overview',
    'quick-start',
    'versions',
    'release-highlights',
    'frameworks/multimodality',
    {
      type: 'category',
      label: 'Agent Framework',
      items: [
        {
          type: 'category',
          label: '教程',
          items: [
            'frameworks/agent-framework/tutorials/agents',
            'frameworks/agent-framework/tutorials/models',
            'frameworks/agent-framework/tutorials/messages',
            'frameworks/agent-framework/tutorials/multimodality',
            'frameworks/agent-framework/tutorials/tools',
            'frameworks/agent-framework/tutorials/memory',
            'frameworks/agent-framework/tutorials/hooks',
            'frameworks/agent-framework/tutorials/skills',
            'frameworks/agent-framework/tutorials/structured-output',
          ],
        },
        {
          type: 'category',
          label: '高级功能',
          items: [
            'frameworks/agent-framework/advanced/context-engineering',
            'frameworks/agent-framework/advanced/human-in-the-loop',
            'frameworks/agent-framework/advanced/memory',
            'frameworks/agent-framework/advanced/multi-agent',
            'frameworks/agent-framework/advanced/agent-tool',
            'frameworks/agent-framework/advanced/workflow',
            'frameworks/agent-framework/advanced/sandbox',
            'frameworks/agent-framework/advanced/rag',
            'frameworks/agent-framework/advanced/a2a',
          ],
        },
      ],
    },
    {
      type: 'category',
      label: 'Graph Core',
      items: [
        'frameworks/graph-core/quick-start',
        {
          type: 'category',
          label: '核心功能',
          items: [
            'frameworks/graph-core/core/core-library',
            'frameworks/graph-core/core/memory',
            'frameworks/graph-core/core/persistence',
            'frameworks/graph-core/core/checkpoint-rolling-upgrade',
            'frameworks/graph-core/core/postgresql-checkpoint',
            'frameworks/graph-core/core/postgresql-checkpoint-migration',
            'frameworks/graph-core/core/mysql-checkpoint',
            'frameworks/graph-core/core/oracle-checkpoint',
            'frameworks/graph-core/core/mongodb-checkpoint',
            'frameworks/graph-core/core/redis-checkpoint',
            'frameworks/graph-core/core/local-checkpoint',
            'frameworks/graph-core/core/streaming',
          ],
        },
        {
          type: 'category',
          label: '示例',
          items: [
            'frameworks/graph-core/examples/llm-streaming-springai',
            'frameworks/graph-core/examples/multimodal-workflow',
            'frameworks/graph-core/examples/rag-workflow',
            'frameworks/graph-core/examples/review-loop',
            'frameworks/graph-core/examples/persistence',
            'frameworks/graph-core/examples/checkpoint-redis',
            'frameworks/graph-core/examples/time-travel',
            'frameworks/graph-core/examples/long-time-running-task',
            'frameworks/graph-core/examples/human-in-the-loop',
            'frameworks/graph-core/examples/mcp-node',
            'frameworks/graph-core/examples/parallel-branch',
            'frameworks/graph-core/examples/parallel-streaming',
            'frameworks/graph-core/examples/subgraph',
            'frameworks/graph-core/examples/subgraph-as-compiledgraph',
            'frameworks/graph-core/examples/subgraph-as-nodeaction',
            'frameworks/graph-core/examples/subgraph-as-stategraph',
            'frameworks/graph-core/examples/multi-agent-supervisor',
            'frameworks/graph-core/examples/plantuml',
            'frameworks/graph-core/examples/cancellation',
            'frameworks/graph-core/examples/runtime-preview',
          ],
        },
        'frameworks/graph-core/troubleshooting',
      ],
    },
    {
      type: 'category',
      label: 'Agent Chat UI',
      items: [
        'frameworks/studio/quick-start',
      ],
    },
  ],
}

export default sidebars
