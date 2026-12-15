/*
 * Copyright 2024-2026 the original author or authors.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
import { expect, it, vi } from 'vitest';
import { renderToStaticMarkup } from 'react-dom/server';
import { MemoryRouter } from 'react-router-dom';
import { SessionUsageCard } from './SessionUsageCard';

vi.mock('./SessionApplicationCredentials', () => ({ SessionApplicationCredentials: () => null }));

it('routes Managed Agent API usage through the Managed Session request and event APIs', () => {
  const html = renderToStaticMarkup(<MemoryRouter><SessionUsageCard targetType="agent" runtimeKind="managed" targetRef="agent" targetName="Example" /></MemoryRouter>);
  expect(html).toContain('/managed/sessions/new?agentId=agent');
  expect(html).toContain('/v1/sessions/$SESSION_ID/events');
  expect(html).toContain('environmentId');
  expect(html).toContain('/v1/sessions/$SESSION_ID/requests');
  expect(html).toContain('submit');
  expect(html).toContain('/v1/sessions/$SESSION_ID/events/stream');
  expect(html).not.toContain('/api/v1/agent-sessions');
});
