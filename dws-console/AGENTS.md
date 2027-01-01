# AGENTS.md

This file provides guidance to AI coding agents when working with code in this package.

Root-level cross-cutting rules (commits, contract-change etiquette, per-package gate commands) are in
the repo root [`AGENTS.md`](../AGENTS.md). This file is dws-console-specific idioms only.

The TanStack Intent block at the end of this file is generated skill boilerplate, not this package's
conventions — the sections above it are the ground truth for this package's style.

## Commands

**Where to run these:** in this package's OpenSandbox profile, not on the host. See
[Agent code execution](../AGENTS.md#agent-code-execution).
Tests here read files outside this package (`dws-controller/` and
`dws-orchestrator/` fixtures), so upload the repository root as
the workspace and run from `/workspace/dws-console`.

This package uses npm, not pnpm: CI and the Dockerfile install from `package-lock.json`. A
`pnpm-lock.yaml` is also checked in but is not the authoritative one.

```shell
cd dws-console
npm ci
npm run dev               # vite dev --port 3000
npm run generate-routes   # tsr generate
npm run check             # biome check (lint + format)
npm run typecheck         # tsc --noEmit
npm test                  # vitest run
npm run test:watch
npm run build             # vite build
```

CI-equivalent gate: `npm run check && npm run typecheck && npm test && npm run build`.

## Style guide

### Components: plain `function` declarations, named exports, no `React.FC`

```tsx
// routes/instances/index.tsx:64
function InstanceList() { /* ... */ }

// components/states.tsx:9,34
export function EmptyState({ message }: { message: string }) { /* ... */ }
export function Banner({ children, ...rest }: { children: ReactNode } & Omit<ComponentPropsWithoutRef<'div'>, 'children'>) { /* ... */ }
```

Props are typed inline right above/in the function signature, not via `React.FC<Props>`. Route
files export a `Route` const from `createFileRoute` plus the page component, never a default export.

### Loops: `.map()` with a stable domain-id key, never array index

```tsx
// routes/workflows/$name.tsx:247
{d.deployments.map((dep) => (
  <div key={dep.version}>{dep.version}</div>
))}

// components/definition-editor.tsx:259 — composite string key when no single field is unique
{errors.map((error) => (
  <li key={`${error.path}:${error.message}:${error.line ?? ''}`}>{error.message}</li>
))}
```

### Null/undefined: `?.`/`??` by default, `instanceof` for typed error narrowing, destructuring defaults over `??` for hook results

```tsx
// admin-hooks.ts:116-119
const rows = query.data?.pages.flatMap((page) => page.items) ?? [];

// instances/index.tsx:93 — default via destructuring, not a separate ?? line
const { data: workflowNames = [] } = useWorkflowNames();

// routes/workflows/$name.tsx:53
if (error instanceof ApiError && error.status === 404) {
  return <EmptyState message="workflow not found" />;
}
```

### Async UI state: TanStack Query's own `isPending`/`isError`/`error`, sequential early-return blocks per screen

```tsx
// routes/workflows/$name.tsx:66-133 pattern — don't collapse this into one ternary
if (notFound) return <EmptyState message="not found" />;
if (error) return <Banner variant="error">{error.message}</Banner>;
if (isPending || !detail) return <Skeletons />;
// real render below
```

Don't reimplement `loading`/`error` as local `useState` — every async screen uses the query's own
flags directly.

### State: TanStack Query for server state, `useState` for ephemeral UI state, Zustand+`persist` for durable client state, no URL state

```tsx
// admin-hooks.ts — the single data-fetching entry point; routes never call fetch() directly
export function useWorkflowDetail(name: string) {
  return useQuery({ queryKey: ['workflow', name], queryFn: () => getWorkflow(name), retry: retryUnlessClientError });
}

// routes/workflows/$name.tsx:46 — ephemeral, component-local
const [tab, setTab] = useState<Tab>('versions');

// lib/definition-draft-store.ts — durable, survives reload
export const useDefinitionDraftStore = create(persist((set) => ({ definition: null, setDefinition: (d) => set({ definition: d }) }), { name: 'definition-draft' }));

// definition-editor.tsx — select one slice, don't destructure the whole store
const definition = useDefinitionDraftStore((state) => state.definition);
```

No `validateSearch`/`useSearch`/URL-based filter state exists anywhere — filters and tabs live in
component `useState`. Don't add search-param state without discussing it first; it'd be a new
pattern for this codebase, not an extension of an existing one.

### Data fetching: client-side TanStack Query hooks through one `adminFetch` boundary — no server functions, no route loaders

```tsx
// lib/admin-client.ts — the one fetch boundary; attaches the bearer token, normalizes errors
async function adminFetch(path: string, init?: RequestInit) {
  const token = await getToken();
  const res = await fetch(path, { ...init, headers: { ...init?.headers, Authorization: `Bearer ${token}` } });
  if (!res.ok) throw new ApiError(res.status, await res.text());
  return res;
}
```

`createServerFn`/route `loader` data-fetching does **not** appear anywhere in `src/routes` despite
the README's generic TanStack-Start scaffolding text describing them — that text is template
leftover, not this project's actual pattern. New screens should add a hook to `admin-hooks.ts` and
call it from the component, not add a route loader.

Responses are validated with zod (`admin-client.ts` — `applyResultSchema.safeParse(...)`), never
cast — throw `ApiError` on shape drift instead of trusting the response.

Live updates use a hand-rolled authenticated SSE parser (`admin-client.ts` `openStream`/`readFrames`)
merged into the Query cache via `queryClient.setQueryData`, not `invalidateQueries` per event —
`EventSource` can't set an `Authorization` header, which is why this isn't the native browser API.

### Forms: no form library in actual use — `@tanstack/react-form` is a dead dependency, don't reach for it

The one real form (`definition-editor.tsx`) is hand-rolled: controlled `<select>`/`<input>` with
`onChange`, manual `useState` for submit/validate flow. If you add a new form, follow that pattern
(controlled inputs + local state) rather than introducing `@tanstack/react-form` — it's listed in
`package.json` but has zero references in `src/`; using it now would introduce a new pattern
mid-file rather than follow the existing one.

### Styling: two systems coexist — shadcn/Tailwind for `components/ui/` primitives, hand-rolled CSS-custom-property classes for route/app code

```tsx
// components/ui/button.tsx — cva + Tailwind utilities, only inside components/ui/
const buttonVariants = cva('inline-flex items-center rounded-md', {
  variants: { variant: { default: 'bg-primary text-primary-foreground', outline: 'border' } },
});

// routes/instances/index.tsx:152 — route-level code uses plain string classNames instead
<button className={`fchip${status === s ? ' active' : ''}`}>{s}</button>
```

Design tokens live in `styles.css` as CSS custom properties (`--color-bg`, `--color-accent`), used
directly in inline `style={{ color: 'var(--color-accent)' }}` and the CodeMirror theme. When adding
a new `components/ui/*` primitive, use Tailwind + `cva` to match its siblings; when adding
route/page-level UI, use the existing CSS-custom-property classes rather than introducing raw
Tailwind utilities into route files — that would mix both systems in the same file.

Tailwind v4 is configured CSS-first (`@import 'tailwindcss'` in `styles.css`, `@tailwindcss/vite` in
`vite.config.ts`) — there's no `tailwind.config.js` to edit.

### Biome (`biome.json`, full)

```json
{
  "formatter": { "enabled": true, "indentStyle": "tab" },
  "assist": { "actions": { "source": { "organizeImports": "on" } } },
  "linter": { "enabled": true, "rules": { "recommended": true } },
  "javascript": { "formatter": { "quoteStyle": "double" } }
}
```

Tabs, double quotes, imports auto-organized on save/format (React/library imports first, then
`#/...`-aliased local imports). `routeTree.gen.ts` and `styles.css` are excluded from
formatting/linting — don't hand-format either. Only `recommended` linter rules are on, no custom
overrides — don't add a rule override without discussing it, this config has stayed minimal
deliberately.

The `#/*` alias maps to `./src/*` — use `import { Foo } from '#/components/foo'`, never `../../`
relative paths across top-level directories.

### Tests: Vitest + Testing Library, colocated `*.test.tsx`, per-file `// @vitest-environment jsdom` pragma, manual `vi.mock`

```tsx
// components/definition-editor.test.tsx pattern
// @vitest-environment jsdom
import { render, screen, fireEvent, waitFor, cleanup } from '@testing-library/react';
import { vi } from 'vitest';

const mockNavigate = vi.hoisted(() => vi.fn());
vi.mock('@tanstack/react-router', () => ({ useNavigate: () => mockNavigate }));
```

No shared global test-setup file — each test file declares its own jsdom pragma and mocks. No
Playwright/e2e config exists in this package.

<!-- intent-skills:start -->
# TanStack Intent - before editing files, run the matching guidance command.
tanstackIntent:
  - id: "@tanstack/devtools#devtools-app-setup"
    run: "npx @tanstack/intent@latest load @tanstack/devtools#devtools-app-setup"
    for: "Install TanStack Devtools, pick framework adapter (React/Vue/Solid/Preact), register plugins via plugins prop, configure shell (position, hotkeys, theme, hideUntilHover, requireUrlFlag, eventBusConfig). TanStackDevtools component, defaultOpen, localStorage persistence."
  - id: "@tanstack/devtools#devtools-marketplace"
    run: "npx @tanstack/intent@latest load @tanstack/devtools#devtools-marketplace"
    for: "Publish plugin to npm and submit to TanStack Devtools Marketplace. PluginMetadata registry format, plugin-registry.ts, pluginImport (importName, type), requires (packageName, minVersion), framework tagging, multi-framework submissions, featured plugins."
  - id: "@tanstack/devtools#devtools-plugin-panel"
    run: "npx @tanstack/intent@latest load @tanstack/devtools#devtools-plugin-panel"
    for: "Build devtools panel components that display emitted event data. Listen via EventClient.on(), handle theme (light/dark), use @tanstack/devtools-ui components. Plugin registration (name, render, id, defaultOpen), lifecycle (mount, activate, destroy), max 3 active plugins. Two paths: Solid.js core with devtools-ui for multi-framework support, or framework-specific panels."
  - id: "@tanstack/devtools#devtools-production"
    run: "npx @tanstack/intent@latest load @tanstack/devtools#devtools-production"
    for: "Handle devtools in production vs development. removeDevtoolsOnBuild, devDependency vs regular dependency, conditional imports, NoOp plugin variants for tree-shaking, non-Vite production exclusion patterns."
  - id: "@tanstack/devtools-event-client#devtools-bidirectional"
    run: "npx @tanstack/intent@latest load @tanstack/devtools-event-client#devtools-bidirectional"
    for: "Two-way event patterns between devtools panel and application. App-to-devtools observation, devtools-to-app commands, time-travel debugging with snapshots and revert. structuredClone for snapshot safety, distinct event suffixes for observation vs commands, serializable payloads only."
  - id: "@tanstack/devtools-event-client#devtools-event-client"
    run: "npx @tanstack/intent@latest load @tanstack/devtools-event-client#devtools-event-client"
    for: "Create typed EventClient for a library. Define event maps with typed payloads, pluginId auto-prepend namespacing, emit()/on()/onAll()/onAllPluginEvents() API. Connection lifecycle (5 retries, 300ms), event queuing, enabled/disabled state, SSR fallbacks, singleton pattern. Unique pluginId requirement to avoid event collisions."
  - id: "@tanstack/devtools-event-client#devtools-instrumentation"
    run: "npx @tanstack/intent@latest load @tanstack/devtools-event-client#devtools-instrumentation"
    for: "Analyze library codebase for critical architecture and debugging points, add strategic event emissions. Identify middleware boundaries, state transitions, lifecycle hooks. Consolidate events (1 not 15), debounce high-frequency updates, DRY shared payload fields, guard emit() for production. Transparent server/client event bridging."
  - id: "@tanstack/devtools-vite#devtools-vite-plugin"
    run: "npx @tanstack/intent@latest load @tanstack/devtools-vite#devtools-vite-plugin"
    for: "Configure @tanstack/devtools-vite for source inspection (data-tsd-source, inspectHotkey, ignore patterns), console piping (client-to-server, server-to-client, levels), enhanced logging, server event bus (port, host, HTTPS), production stripping (removeDevtoolsOnBuild), editor integration (launch-editor, custom editor.open). Must be FIRST plugin in Vite config. Vite ^6 || ^7 only."
  - id: "@tanstack/react-start#lifecycle/migrate-from-nextjs"
    run: "npx @tanstack/intent@latest load @tanstack/react-start#lifecycle/migrate-from-nextjs"
    for: "Step-by-step migration from Next.js App Router to TanStack Start: route definition conversion, API mapping, server function conversion from Server Actions, middleware conversion, data fetching pattern changes."
  - id: "@tanstack/react-start#react-start"
    run: "npx @tanstack/intent@latest load @tanstack/react-start#react-start"
    for: "React bindings for TanStack Start: createStart, StartClient, StartServer, React-specific imports, re-exports from @tanstack/react-router, full project setup with React, useServerFn hook."
  - id: "@tanstack/react-start#react-start/server-components"
    run: "npx @tanstack/intent@latest load @tanstack/react-start#react-start/server-components"
    for: "Implement, review, debug, and refactor TanStack Start React Server Components in React 19 apps. Use when tasks mention @tanstack/react-start/rsc, renderServerComponent, createCompositeComponent, CompositeComponent, renderToReadableStream, createFromReadableStream, createFromFetch, Composite Components, React Flight streams, loader or query owned RSC caching, router.invalidate, structuralSharing: false, selective SSR, stale names like renderRsc or .validator, or migration from Next App Router RSC patterns. Do not use for generic SSR or non-TanStack RSC frameworks except brief comparison."
  - id: "@tanstack/router-core#router-core"
    run: "npx @tanstack/intent@latest load @tanstack/router-core#router-core"
    for: "Framework-agnostic core concepts for TanStack Router: route trees, createRouter, createRoute, createRootRoute, createRootRouteWithContext, addChildren, Register type declaration, route matching, route sorting, file naming conventions. Entry point for all router skills."
  - id: "@tanstack/router-core#router-core/auth-and-guards"
    run: "npx @tanstack/intent@latest load @tanstack/router-core#router-core/auth-and-guards"
    for: "Route protection with beforeLoad, redirect()/throw redirect(), isRedirect helper, authenticated layout routes (_authenticated), non-redirect auth (inline login), RBAC with roles and permissions, auth provider integration (Auth0, Clerk, Supabase), router context for auth state."
  - id: "@tanstack/router-core#router-core/code-splitting"
    run: "npx @tanstack/intent@latest load @tanstack/router-core#router-core/code-splitting"
    for: "Automatic code splitting (autoCodeSplitting), .lazy.tsx convention, createLazyFileRoute, createLazyRoute, lazyRouteComponent, getRouteApi for typed hooks in split files, codeSplitGroupings per-route override, splitBehavior programmatic config, critical vs non-critical properties."
  - id: "@tanstack/router-core#router-core/data-loading"
    run: "npx @tanstack/intent@latest load @tanstack/router-core#router-core/data-loading"
    for: "Route loader option, loaderDeps for cache keys, staleTime/gcTime/ defaultPreloadStaleTime SWR caching, pendingComponent/pendingMs/ pendingMinMs, errorComponent/onError/onCatch, beforeLoad, router context and createRootRouteWithContext DI pattern, router.invalidate, Await component, deferred data loading with unawaited promises."
  - id: "@tanstack/router-core#router-core/navigation"
    run: "npx @tanstack/intent@latest load @tanstack/router-core#router-core/navigation"
    for: "Link component, useNavigate, Navigate component, router.navigate, ToOptions/NavigateOptions/LinkOptions, from/to relative navigation, activeOptions/activeProps, preloading (intent/viewport/render), preloadDelay, navigation blocking (useBlocker, Block), createLink, linkOptions helper, scroll restoration, MatchRoute."
  - id: "@tanstack/router-core#router-core/not-found-and-errors"
    run: "npx @tanstack/intent@latest load @tanstack/router-core#router-core/not-found-and-errors"
    for: "notFound() function, notFoundComponent, defaultNotFoundComponent, notFoundMode (fuzzy/root), errorComponent, CatchBoundary, CatchNotFound, isNotFound, NotFoundRoute (deprecated), route masking (mask option, createRouteMask, unmaskOnReload)."
  - id: "@tanstack/router-core#router-core/path-params"
    run: "npx @tanstack/intent@latest load @tanstack/router-core#router-core/path-params"
    for: "Dynamic path segments ($paramName), splat routes ($ / _splat), optional params ({-$paramName}), prefix/suffix patterns ({$param}.ext), useParams, params.parse/stringify, pathParamsAllowedCharacters, i18n locale patterns."
  - id: "@tanstack/router-core#router-core/search-params"
    run: "npx @tanstack/intent@latest load @tanstack/router-core#router-core/search-params"
    for: "validateSearch, search param validation with Zod/Valibot/ArkType adapters, fallback(), search middlewares (retainSearchParams, stripSearchParams), custom serialization (parseSearch, stringifySearch), search param inheritance, loaderDeps for cache keys, reading and writing search params."
  - id: "@tanstack/router-core#router-core/ssr"
    run: "npx @tanstack/intent@latest load @tanstack/router-core#router-core/ssr"
    for: "Non-streaming and streaming SSR, RouterClient/RouterServer, renderRouterToString/renderRouterToStream, createRequestHandler, defaultRenderHandler/defaultStreamHandler, HeadContent/Scripts components, head route option (meta/links/styles/scripts), ScriptOnce, automatic loader dehydration/hydration, memory history on server, data serialization, document head management."
  - id: "@tanstack/router-core#router-core/type-safety"
    run: "npx @tanstack/intent@latest load @tanstack/router-core#router-core/type-safety"
    for: "Full type inference philosophy (never cast, never annotate inferred values), Register module declaration, from narrowing on hooks and Link, strict:false for shared components, getRouteApi for code-split typed access, addChildren with object syntax for TS perf, LinkProps and ValidateLinkOptions type utilities, as const satisfies pattern."
  - id: "@tanstack/router-plugin#router-plugin"
    run: "npx @tanstack/intent@latest load @tanstack/router-plugin#router-plugin"
    for: "TanStack Router bundler plugin for route generation and automatic code splitting. Supports Vite, Webpack, Rspack, and esbuild. Configures autoCodeSplitting, routesDirectory, target framework, and code split groupings."
  - id: "@tanstack/start-client-core#start-core"
    run: "npx @tanstack/intent@latest load @tanstack/start-client-core#start-core"
    for: "Core overview for TanStack Start: tanstackStart() Vite plugin, getRouter() factory, root route document shell (HeadContent, Scripts, Outlet), client/server entry points, routeTree.gen.ts, tsconfig configuration. Entry point for all Start skills."
  - id: "@tanstack/start-client-core#start-core/auth-server-primitives"
    run: "npx @tanstack/intent@latest load @tanstack/start-client-core#start-core/auth-server-primitives"
    for: "Server-side authentication primitives for TanStack Start: session cookies (HttpOnly, Secure, SameSite, __Host- prefix), session read/issue/destroy via createServerFn and middleware, OAuth authorization-code flow with state and PKCE, password-reset enumeration defense, CSRF for non-GET RPCs, rate limiting auth endpoints, session rotation on privilege change. Pairs with router-core/auth-and-guards for the routing side."
  - id: "@tanstack/start-client-core#start-core/deployment"
    run: "npx @tanstack/intent@latest load @tanstack/start-client-core#start-core/deployment"
    for: "Deploy to Cloudflare Workers, Netlify, Vercel, Node.js/Docker, Bun, Railway. Selective SSR (ssr option per route), SPA mode, static prerendering, ISR with Cache-Control headers, SEO and head management."
  - id: "@tanstack/start-client-core#start-core/execution-model"
    run: "npx @tanstack/intent@latest load @tanstack/start-client-core#start-core/execution-model"
    for: "Isomorphic-by-default principle, environment boundary functions (createServerFn, createServerOnlyFn, createClientOnlyFn, createIsomorphicFn), ClientOnly component, useHydrated hook, import protection, dead code elimination, environment variable safety (VITE_ prefix, process.env)."
  - id: "@tanstack/start-client-core#start-core/middleware"
    run: "npx @tanstack/intent@latest load @tanstack/start-client-core#start-core/middleware"
    for: "createMiddleware, request middleware (.server only), server function middleware (.client + .server), context passing via next({ context }), sendContext for client-server transfer, global middleware via createStart in src/start.ts, middleware factories, method order enforcement, fetch override precedence."
  - id: "@tanstack/start-client-core#start-core/server-functions"
    run: "npx @tanstack/intent@latest load @tanstack/start-client-core#start-core/server-functions"
    for: "createServerFn (GET/POST), validator (Zod or function), useServerFn hook, server context utilities (getRequest, getRequestHeader, setResponseHeader, setResponseStatus), error handling (throw errors, redirect, notFound), streaming, FormData handling, file organization (.functions.ts, .server.ts)."
  - id: "@tanstack/start-client-core#start-core/server-routes"
    run: "npx @tanstack/intent@latest load @tanstack/start-client-core#start-core/server-routes"
    for: "Server-side API endpoints using the server property on createFileRoute, HTTP method handlers (GET, POST, PUT, DELETE), createHandlers for per-handler middleware, handler context (request, params, context), request body parsing, response helpers, file naming for API routes."
  - id: "@tanstack/start-server-core#start-server-core"
    run: "npx @tanstack/intent@latest load @tanstack/start-server-core#start-server-core"
    for: "Server-side runtime for TanStack Start: createStartHandler, request/response utilities (getRequest, setResponseHeader, setCookie, getCookie, useSession), three-phase request handling, AsyncLocalStorage context."
  - id: "@tanstack/virtual-file-routes#virtual-file-routes"
    run: "npx @tanstack/intent@latest load @tanstack/virtual-file-routes#virtual-file-routes"
    for: "Programmatic route tree building as an alternative to filesystem conventions: rootRoute, index, route, layout, physical, defineVirtualSubtreeConfig. Use with TanStack Router plugin's virtualRouteConfig option."
<!-- intent-skills:end -->
