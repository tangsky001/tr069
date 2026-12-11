---
name: gitee-tr069-frontend
description: How to write the gitee_tr069 frontend (Vue): where pages and components go, naming, UI library, state management, API calls, script commands. Read this skill first whenever you create or change a page, component, API call, or style, or when frontend lint or type check is red.
---

# gitee_tr069 frontend

> Skeleton generated at initialization. "Detected" is fact that was counted; items marked [CONFIRM] are for the owner to decide. Anything a machine can check goes to `kh-rule` to become a check (an ESLint rule or a check-lint module).

## Detected

- `web`: Vue 2.6.10, @vue/cli-service, package manager npm; UI library: element-ui; state: vuex; HTTP: axios; 63 `.vue` files, mostly named PascalCase; existing gates: ESLint
  - Directories under `src/` (file count): views (51), icons (13), api (12), layout (11), utils (10), styles (7), components (6), store (5), assets (2), router (1)
- Added by subagent: Pages in web/src/views/<feature>/, API modules in web/src/api/, axios wrapper web/src/utils/request.js (source: ls web/src/views, facts.json vue.src_dirs)
- Added by subagent: Frontend scripts: dev, build:prod, lint (source: web/package.json:7-12)

## Placement and naming

- Pages in `web/src/views/<feature>/`, API modules in `web/src/api/`, every call through `web/src/utils/request.js`.
- Forbidden patterns: none for now.

## Components and styles [CONFIRM]

- Use the UI library's controls whenever they exist; do not hand-write equivalent controls.
- Which existing page is the model for list pages, form pages, and dialogs.
- Style conventions (scoped, variables, no hard-coded colors).

## State and API

- All API calls go through `web/src/utils/request.js`; API errors are handled uniformly by its interceptors, not per page.
- [CONFIRM] What goes in global state and what stays in the page; how loading and empty states are shown.

## Commands

```bash
cd web && npm run dev       # Frontend dev (web)
cd web && npm run preview   # Frontend preview (web)
cd web && npm run lint      # Frontend lint (web)
```
