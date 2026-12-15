/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { lazy, Suspense } from 'react';
import { createRoot } from 'react-dom/client';

// Full-page links switch between the two surfaces. Load just the selected
// feature's styles and keep existing notification URLs working.
const personal = ['/personal', '/personal/', '/personal.html'].includes(window.location.pathname);
const App = personal
  ? lazy(() => import('./features/personal/personal'))
  : lazy(() => import('./ConsoleApp'));

if (personal) {
  document.documentElement.lang = 'zh-CN';
  document.title = 'Personal Agent · Managed Agents';
}
createRoot(document.getElementById('root')!).render(
  <Suspense fallback={<main aria-busy="true">Loading…</main>}>
    <App />
  </Suspense>,
);
