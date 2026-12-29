# Controller Disk Explorer

A Jenkins plugin that inspects, visualizes, and safely cleans up disk usage on the Jenkins controller across `jobs/`, `workspace/` (including nested folders and `@libs`, `@tmp`, `@script` directories), `tools/`, `caches/`, and `plugins/*.bak`.

## Why Controller Disk Explorer?

Jenkins controllers accumulate stale workspaces, orphaned `@libs`/`@tmp`/`@script` directories, outdated tool installations, caches, and leftover plugin backups (`plugins/*.bak`). Built-in disk usage plugins often only report job totals or require full-filesystem access to diagnose growth.

Controller Disk Explorer provides a dedicated **Manage Jenkins -> Status Information -> Controller Disk Explorer** page (`/manage/controller-disk-explorer/`) where teams can pinpoint the largest space consumers, distinguish active from orphaned workspaces, and reclaim space safely without leaving Jenkins.

## Screenshots

### Top Culprits View

Flat largest-leaf view with controller disk usage summary cards, category filter pills, size/age/orphan filters, and orphaned badges.

![Top Culprits view](docs/screenshots/top-culprits.png)

### Drill-Down View

Hierarchical explorer inside `workspace/` with clickable breadcrumbs, nested folder sizes, file counts, and last-modified timestamps.

![Drill-Down workspace view](docs/screenshots/drill-down-workspace.png)

### Cleanup Confirmation Modal

Theme-matched confirmation dialog displaying the exact relative path(s) and reclaimable bytes before deletion (supports Escape and backdrop dismissal; no native browser dialogs).

![Cleanup confirmation modal](docs/screenshots/cleanup-modal.png)

## Features

- **Top Culprits View**: Flat ranked list of the largest leaf entries (up to 1,000) to immediately identify top disk consumers.
- **Drill-Down View**: Browse the `JENKINS_HOME` directory tree interactively with clickable breadcrumbs and direct child listings.
- **Rich Filtering & Sorting**: Search by path/name, filter by category (`All`, `Job`, `Workspace`, `Tool`, `Cache`, `Other`), minimum size (`>10 MB`, `>100 MB`, `>1 GB`), age (`>7d`, `>30d`, `>90d`), and an **Orphaned only** toggle. Sortable columns for name/path, category, size, file count, and last modified time.
- **Bulk Cleanup**: Select multiple eligible entries and delete them in a single administrator-confirmed batch with per-item results and total reclaimed bytes.
- **Orphan Detection**: Cross-references workspaces against `Jenkins.getItemByFullName(...)` and `workspaces.txt` (handling `@libs`, `@tmp`, `@script`, and `@<n>` suffixes) to flag orphaned workspaces and compute reclaimable space.
- **Async Throttled NIO Scanner**: Uses Java NIO `Files.walkFileTree` with throttled traversal (yielding every 512 files), live progress reporting, and cancellation support. Runs automatically every 6 hours via `AsyncPeriodicWork`.
- **JSON Snapshot Caching**: Persists scan results to `$JENKINS_HOME/controller-disk-explorer-cache.json` for fast page loads across restarts.
- **Light & Dark Theme Support**: Built with Jenkins CSS custom properties, inline SVG icons (no raw emojis), and safe `createElement`/`textContent` DOM rendering.
- **CSP-Compliant UI**: External JavaScript and CSS with no inline script event handlers.

## Endpoints

All endpoints are mounted under `/manage/controller-disk-explorer/`:

| Endpoint | HTTP Method | Permission | Description |
| --- | --- | --- | --- |
| `doSnapshot` | `GET` | `Jenkins.SYSTEM_READ` | Returns cached snapshot summary, `rootEntries`, `topCulprits`, `progress`, live `diskSpace`, and `canAdminister` flag. |
| `doChildren?path=<rel>` | `GET` | `Jenkins.SYSTEM_READ` | Returns breadcrumbs and direct children for a relative path in the latest snapshot. |
| `doStatus` | `GET` | `Jenkins.SYSTEM_READ` | Returns current `ScanProgress` state. |
| `doScan` | `POST` | `Jenkins.ADMINISTER` | Triggers an asynchronous controller disk scan. |
| `doCancel` | `POST` | `Jenkins.ADMINISTER` | Requests cancellation of an in-progress scan. |
| `doDelete` | `POST` | `Jenkins.ADMINISTER` | Safely deletes a single relative path (`path` query param or JSON body). |
| `doBulkDelete` | `POST` | `Jenkins.ADMINISTER` | Safely deletes multiple relative paths (`paths` JSON array). |

## Security & Access Control

- **Role-Based Permissions**:
  - `Jenkins.SYSTEM_READ` grants read-only access to the UI and `GET` endpoints (`doSnapshot`, `doChildren`, `doStatus`), allowing non-admin teams to inspect disk usage.
  - `Jenkins.ADMINISTER` is strictly required for all mutating operations (`doScan`, `doCancel`, `doDelete`, `doBulkDelete`).
- **CSRF & HTTP Verb Protection**: All mutating endpoints are annotated with `@RequirePOST` and protected by Jenkins CSRF crumbs.
- **Strict Canonical Path Containment**: `DiskCleanupService` normalizes and canonicalizes (`toRealPath()`) every target and rejects anything outside the allowed directories (`jobs/`, `workspace/`, `tools/`, `caches/`, and `plugins/*.bak`). Root `JENKINS_HOME`, `config.xml`, `secrets/`, `plugins/*.jpi`, and `..` path traversal attempts are always blocked.
- **Symlink Safety**: Traversal uses `EnumSet.noneOf(FileVisitOption.class)` (no symlink following, equivalent to `NOFOLLOW_LINKS` semantics) and explicitly refuses to delete symbolic link targets.
- **Active-Build & Executor Protection**: Refuses to delete workspaces or paths currently in use by running builds or busy executors.
- **Audit Logging**: Logs all accepted deletions (actor, path, bytes freed, file count) and rejected/blocked attempts via `java.util.logging`.

## Requirements

- Jenkins baseline: **2.555** (`2.555.3` in `pom.xml`)
- Plugin dependencies: `ionicons-api`, `jackson2-api`

## Building & Testing

Build the plugin, run the full JUnit 5 + `JenkinsRule` test suite, and enforce Spotless formatting and SpotBugs (`effort=Max`, `threshold=Low`):

```bash
mvn clean verify
```

To auto-format code before verifying:

```bash
mvn spotless:apply clean verify
```

The built plugin artifact is written to:

```text
target/controller-disk-explorer.hpi
```

## License

Licensed under the [MIT License](LICENSE). Copyright (c) 2026 RederSoft.
