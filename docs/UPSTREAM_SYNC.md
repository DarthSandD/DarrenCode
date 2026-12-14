# Upstream sync log

DarrenCode is developed independently by Darren Labs since the
independence rename (namespace `com.darrencode`, home `~/.darrencode`,
settings `darrencode.*`). There is no GitHub fork relationship, so upstream
improvements are ported by hand, rebranded on the way in.

## Daily routine

Once a day, compare upstream open PRs, PRs merged in the last 48 hours, and
recent commits against DarrenCode `main` and this log.

Rules:

- At most one improvement PR per day. Never auto-merge. Darren reviews.
- Prefer small upstream fixes that fit DarrenCode direction: survival,
  terminal, editor, toolchain.
- Rebrand on port: `com.darrencode` namespace, `~/.darrencode` paths,
  `darrencode.*` settings, no upstream names, logos, or links in
  user-facing text.
- Skip upstream release prep, branding, and wheel hosting changes.
- The leftover gate (`scripts/check-no-legacy-leftovers.py`) must pass.
- Log every port or skip call below with the reason.
- Report exact CI results. Never call the build green unless Build, Lint,
  Shrinker, and Unit Tests all pass.

## Known remaining upstream dependencies

These are functional, not branding, and stay until re-hosted on DarrenCode
releases. Do not point them at DarrenCode before the assets exist there;
that would break downloads.

- On-demand toolchain packs (Ruby, Java, C/C++, Codex) download from
  upstream releases (`ToolchainRegistry.kt`).
- The Code - OSS server tarball is fetched from upstream releases
  (`scripts/fetch-vscode-oss.sh`, `scripts/check-server-published.py`).
- Python wheels are repointed to DarrenCode releases in `wheelhouse.json`;
  the `wheels-3.14-2` release assets must be uploaded to
  `DarthSandD/DarrenCode` for those URLs to resolve (see
  `.github/workflows/wheelhouse-release.yml`).

## Port candidates

Open upstream PRs at independence time (2026-12-12), all merged upstream
later that day, plus three more merged the same day. None ported yet; the
2026-12-13 daily run spent its one PR on the rename-fallout test fixes.

| PR | Subject | Call |
| --- | --- | --- |
| #807 | test: wait for failed Play reinstalls to finish | Skip for now: Play reinstall test timing, no DarrenCode Play flow yet |
| #806 | fix: load web extension files directly from Open VSX | Port candidate: editor extension loading |
| #805 | fix: preserve queued folder moves during rescans | Port candidate: file operations correctness |
| #804 | docs: list permissions SECURITY.md was missing | Port candidate: security docs accuracy |
| #803 | test: name the script to rerun when a toolchain pack is stale | Port candidate: small |
| #802 | build: stop unit suite on host without secure directory streams | Port candidate: relevant to unit suite |
| #801 | test: observe the renderer death note without mocking a Thread | Port candidate: small |
| #800 | ci: keep unit test results, print assertion messages | Port candidate: helps diagnose failing tests |

Recently merged upstream worth porting: #801, #794, #791, #789, #788, #785,
#787, #786. Each needs the rebrand treatment and a log entry here when
ported or skipped.

## Skip list

| PR | Subject | Reason |
| --- | --- | --- |
| #792, #793 | v1.13.0 release prep and device run records | Upstream release process; DarrenCode has its own |
| #784 | dependabot bump | DarrenCode has its own dependabot PR |
| any | branding or wheel hosting changes | Reintroduces upstream identity |

## Log

| Date | Upstream | Call | Reason |
| --- | --- | --- | --- |
| 2026-12-12 | independence rename | n/a | Namespace, home, settings, deep link, docs, wheels repointed; gate added |
| 2026-12-13 | upstream #800-#807, no open upstream PRs | none ported | Daily PR went to the 5 rename-fallout unit tests and the Deploy Docs blocker instead; #805 and #806 are the next port candidates, #807 skipped for now |
