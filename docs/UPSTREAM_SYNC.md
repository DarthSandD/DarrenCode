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
later that day, plus three more merged the same day. The 2026-12-13 daily
run spent its one PR on the rename-fallout test fixes; the 2026-12-14 run
ported #806.

| PR | Subject | Call |
| --- | --- | --- |
| #807 | test: wait for failed Play reinstalls to finish | Skip for now: Play reinstall test timing, no DarrenCode Play flow yet |
| #806 | fix: load web extension files directly from Open VSX | Ported 2026-12-14, rebranded marker `darrencode-extension-resources` |
| #805 | fix: preserve queued folder moves during rescans | Port candidate: file operations correctness |
| #804 | docs: list permissions SECURITY.md was missing | Port candidate: security docs accuracy |
| #803 | test: name the script to rerun when a toolchain pack is stale | Ported 2026-12-15 |
| #802 | build: stop unit suite on host without secure directory streams | Port candidate: relevant to unit suite |
| #801 | test: observe the renderer death note without mocking a Thread | Ported 2026-12-16 |
| #800 | ci: keep unit test results, print assertion messages | Ported 2026-12-17 in part: assertion messages yes, results upload blocked, see log |

Recently merged upstream worth porting: #801, #794, #791, #789, #788, #785,
#787, #786. Each needs the rebrand treatment and a log entry here when
ported or skipped.

Open upstream PRs seen 2026-12-14, none merged upstream yet, so none ported
today; #813 bundles the other five plus a folder-move fix, so porting any of
them waits for the upstream merge shape to settle:

| PR | Subject | Call |
| --- | --- | --- |
| #813 | fix: preserve folder moves and tighten release checks | Watch: folder-move storage part is a port candidate once merged; release-check parts are upstream process, skip those |
| #812 | ci: require device runs at minSdk and targetSdk | Skip for now: upstream release process, large; revisit if DarrenCode device records need the same gate |
| #811 | ci: report new patch drift against upstream | Watch: DarrenCode already reports patch drift weekly; compare before porting anything |
| #810 | docs: reject conflicting permission lists | Port candidate: security docs accuracy, after #804 |
| #809 | docs: clarify how web extensions load from Open VSX | Partly covered by the #806 port; remaining bootstrap upgrade case is a small candidate |
| #808 | build: keep source lines in unit test failures | Port candidate: helps diagnose failing unit tests |

Upstream PRs seen 2026-12-16 (merged in the last 48 hours unless noted;
this covers #814 to #828):

| PR | Subject | Call |
| --- | --- | --- |
| #828 | chore: prepare v1.14.0 (open) | Skip: upstream release prep |
| #827 | fix: Copilot WebView root, restart lifecycle, setup derived files | Watch: large and Copilot-pack shaped; the restart-readiness part may fit later, split out first |
| #825 | ci: pin republished server-1.150.0 tarball | Skip for now: tied to the 1.150.0 upgrade below |
| #824 | fix: harden SAF recovery, upgrade setup, Copilot pack, browser shortcut, 1.150.0 patches | Watch: large bundle across diverged storage code; port pieces only after splitting |
| #823 | feat: status bar shortcut to open active local servers | Port candidate: editor convenience, but 64 files with locale churn; rebrand cost is high |
| #822 | build: bundle only server-web target | Skip for now: part of the 1.150.0 upgrade |
| #821 | build: upgrade Code - OSS to 1.150.0 | Watch: a server upgrade is its own planned change, not a daily port |
| #820 | feat: OpenSSL 4 wheelhouse slot, cryptography 51.0.1 | Skip: wheel hosting; DarrenCode OpenSSL 4 support already landed in PR #12 |
| #818 | fix: keep file beside folder with unread content after crash | Skip for now: DarrenCode storage code has diverged and has no delete-journal file to patch; needs the journal refactor first |
| #817 | build: Termux OpenSSL 4 with openssl3 and zstd | Already covered: PR #12 shipped the OpenSSL 3 compat libraries and libzstd |
| #816 | feat: GitHub Copilot Chat as on-demand toolchain pack | Skip for now: new pack plus hosting; DarrenCode direction is Claude and Styx first |
| #815 | test: consolidate SAF watcher helpers, contributor and release docs | Skip for now: helper shapes differ in the diverged storage tests |
| #814 | feat: skip unchanged assets on upgrade using SHA-256 digests | Port candidate: real upgrade-speed win, but 1,800 lines; plan it as its own PR |
| #813 | fix: preserve folder moves and tighten release checks | Watch: merged upstream; folder-move part still a candidate, release-check parts are upstream process |
| #808 to #812 | docs, ci, build smalls | Closed upstream without merging into the shapes logged on 2026-12-14; #808 and #810 remain small candidates |

Upstream PRs seen 2026-12-17 (merged in the last 48 hours):

| PR | Subject | Call |
| --- | --- | --- |
| #830 | ci: tighten what the release job reads and what its gates require | Skip: upstream release process, 736 added lines of release gates |
| #828 | chore: prepare v1.14.0 | Skip: upstream release prep |
| #827 | fix: Copilot WebView root, restart lifecycle, setup derived files | Watch: merged upstream, still large and Copilot-pack shaped; the restart-readiness part may fit later, split out first |

Upstream PRs seen 2026-12-18 (merged in the last 48 hours, no open
upstream PRs):

| PR | Subject | Call |
| --- | --- | --- |
| #835 | chore: refresh the device run record | Skip: upstream release process |
| #834 | ci: pin republished server-1.150.0 tarball | Skip for now: tied to the 1.150.0 upgrade; DarrenCode is still on 1.141.2 |
| #833 | build: premise and stylesheet gates, pin build tools by digest, reshape three patches | Watch: server build gates for the 1.150.0 tree; revisit with that upgrade, not as a daily port |
| #832 | fix: harden device folders, server lifecycle, unit test timeouts, shipped documentation | Watch: 96-file bundle; the server token fail-closed and keep-origin-across-restart pieces are candidates once split out |
| #831 | fix: verify a resumed setup, keep VSIX installs, ease updates on a full phone | Partly ported 2026-12-18: the .bashrc piece only, a user's own `npm`/`npx` function is no longer overridden by the appended block. The digest resume, VSIX preservation, symlink and free-space pieces stay watch; setup code has diverged |

Upstream PRs seen 2026-12-19 (merged in the last 48 hours, no open
upstream PRs; #831 to #835 were logged on 2026-12-18):

| PR | Subject | Call |
| --- | --- | --- |
| #842 | fix: harden WebView routing, lifecycle recovery, SAF receipts, setup, and release gates | Watch: 60-plus-file bundle; the argv getter freezing and hub note permission pieces are candidates once split out |
| #841 | chore: refresh the device run record | Skip: upstream release process |
| #840 | fix: harden SAF sync, service shutdown, setup I/O, and CI checks | Watch: large bundle across diverged storage and service code; port pieces only after splitting |
| #839 | chore: refresh the device run record | Skip: upstream release process |
| #838 | fix: harden extension setup, service tokens, SAF sync, and build checks | Watch: large bundle; the fail-closed retired-extension sweep is a candidate once split out |
| #837 | chore: pin republished server-1.150.0 and refresh device run record | Skip for now: tied to the 1.150.0 upgrade; DarrenCode is still on 1.141.2 |
| #836 | fix: harden runtime resolution, setup, SAF sync, service tokens, and build checks | Partly ported 2026-12-19: the canonical working directory piece only, so a relative program, PATH candidate, or ~/.gemini name read from a symlinked cwd resolves where the kernel runs it. Empty PATH segments already searched the cwd in the bare-name path. The setup, SAF, and service token pieces stay watch |

Upstream PRs seen 2026-12-20 (merged in the last 48 hours, no open
upstream PRs; #836 to #842 were logged on 2026-12-19):

| PR | Subject | Call |
| --- | --- | --- |
| #847 | chore: record minified device run for v1.14.1 | Skip: upstream release process |
| #845 | chore: refresh the device run record and packages | Skip: upstream release process |
| #844 | chore: prepare v1.14.1 | Skip: upstream release prep |
| #843 | fix: harden WebView isolation, server ownership, SAF sync, relay freezing, and CI gates | Partly ported 2026-12-20: the JSONC line comment piece only, a `//` comment now ends at U+2028 and U+2029 as VS Code's scanner ends it, in both the comment blanker and the root brace search. The WebView, server ownership, SAF, relay, toolchain, and CI gate pieces stay watch; the raw newline and Unicode whitespace scanner pieces and the tsserver memory layouts stay watch too, DarrenCode has no tsserver cap scanner to apply them to |

Upstream PRs seen 2026-12-21 (merged in the last 48 hours, no open
upstream PRs; #843 to #847 were logged on 2026-12-20):

| PR | Subject | Call |
| --- | --- | --- |
| #862 | chore: record minified device run for v1.14.2 | Skip: upstream release process |
| #861 | chore: prepare v1.14.2 | Skip: upstream release prep |
| #860 | fix: name GitHub Release downloads with release version | Skip: upstream release process |
| #859 | fix: ignore non-actionable Play asset pack states after install | Skip: DarrenCode has no Play asset delivery; toolchain packs arrive on demand |
| #858 | fix: harden wheelhouse ELF/ABI checks, native builder isolation, release runbook | Skip: wheel hosting and release process |
| #857 | fix: route quick-action Undo from terminal, add arrow repeat, fix row repacking | Watch: the Undo routing only matters with #854, and the orphan-page packing and arrow hold-to-repeat are candidates once split out |
| #855 | feat: expand Python 3.14 wheelhouse | Skip: wheel hosting |
| #854 | feat: add Undo (^Z) button to Extra Key Row quick actions | Watch: port with the #857 terminal routing fix or not at all; alone it would ship the terminal-focus bug #857 then fixed |
| #853 | feat: terminal clipboard fallback, arrow key layout, C/C++ run flags, mobile tips | Partly ported 2026-12-21: the clipboard write piece only, a rejected `writeText` now falls back to Android's clipboard through the token-validated bridge, with the behavioral suite and wiring test rebranded. The arrow layout, run flags, and mobile tips pieces stay watch; each is its own change |
| #852 | ci: bump the actions-patch group | Skip: DarrenCode has its own dependabot |
| #851 | ci: skip native symbols upload when reusing an existing Play bundle | Skip: upstream Play release process |
| #850 | ci: avoid SIGPIPE reading Gradle version in play-upload | Skip: upstream Play release process |
| #849 | ci: reuse SHA-256 verified existing Google Play bundles | Skip: upstream Play release process |
| #848 | ci: automate Google Play draft uploads | Skip: upstream Play release process |

Upstream PRs seen 2026-12-22 (merged in the last 48 hours, no open
upstream PRs; #848 to #862 were logged on 2026-12-21):

| PR | Subject | Call |
| --- | --- | --- |
| #863 | ci: upload R8 mapping.txt to Google Play alongside AAB and native symbols | Skip: upstream Play release process |
| #857 | fix: route quick-action Undo from terminal, add arrow repeat, fix row repacking | Partly ported 2026-12-22: the Undo routing piece only, with #854 below. The arrow hold-to-repeat piece has no separate arrow buttons to attach to in DarrenCode, and the orphan-page repacking and dot fixes stay watch |
| #854 | feat: add Undo (^Z) button to Extra Key Row quick actions | Ported 2026-12-22, with the #857 terminal routing fix as logged on 2026-12-21: seven quick actions, one page from 336dp up, split evenly 4 and 3 below, localized Undo label in every locale |

Upstream PRs seen 2026-12-23 (merged in the last 48 hours, no open
upstream PRs; upstream head is unchanged since 2026-12-21, and #854 to
#863 were logged on 2026-12-21 and 2026-12-22):

| PR | Subject | Call |
| --- | --- | --- |
| #863 | ci: upload R8 mapping.txt to Google Play alongside AAB and native symbols | Skip: upstream Play release process, as logged on 2026-12-22. No other upstream PR merged in the last 48 hours and none is open |
| #808 | build: keep source lines in unit test failures | Partly ported 2026-12-23 from the watch list logged on 2026-12-14: the entry-point stack trace piece only, so a failed assertion with no message keeps its test method and source line in the CI log. The asset pack input tracking and workflow report retention pieces stay watch; the workflow half cannot be pushed by the GitHub integration |

Upstream PRs seen 2026-12-24 (no open upstream PRs, none merged in the
last 48 hours; upstream head unchanged since 2026-12-21, and #854 to
#863 were logged on 2026-12-21 to 2026-12-23):

| PR | Subject | Call |
| --- | --- | --- |
| none | No new upstream PRs or commits since 2026-12-21 | Nothing to port. Daily PR refreshes the Styx runtime pin record instead: npm latest unchanged (harness 0.14.0, router 0.1.2, room 0.1.0), repo versions and commits updated to current mains, not claimed installed until published |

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
| 2026-12-14 | upstream #800-#807 merged in last 48h, #808-#813 open | #806 ported | Web extension files load directly from Open VSX, rebranded; #808-#813 logged above and left until upstream merges settle, #813 not ported wholesale; Deploy Docs still blocked on the repo Pages setting, which is Darren's one-time call |
| 2026-12-15 | upstream #813-#818 and #820 merged in last 48h, #821 open | #803 ported | Stale C/C++ pack test now names scripts/download-cpp.sh to rerun; #817 already in DarrenCode, #820 skipped as wheel hosting, #814 logged as a larger candidate, #805/#813/#818 blocked on the delete-journal storage shape; Deploy Docs and Lint now pass on main |
| 2026-12-16 | upstream #801, #814-#828 seen | #801 ported | Renderer death note test no longer stubs a Thread-returning function (MockK hangs on JDK 25); the real note runs and renderer.log is asserted. Baseline cleared since 2026-12-14: pinned signing (PR #7), rename-fallout tests (PR #10), lint gate (PR #15), last unit failures (PR #19, merged 2026-12-16), Deploy Docs green on main |
| 2026-12-17 | upstream #827, #828, #830 merged in last 48h, no open upstream PRs | #800 ported | Failed unit tests now print the full assertion message and cause in the CI log; the matching upload of unit test XML results plus HTML report as a 14-day artifact could not be pushed because the GitHub integration has no workflow-file permission (403 on .github/workflows/build.yml), so that half stays open for Darren; #830 and #828 skipped as release process, #827 stays watch |
| 2026-12-18 | upstream #831-#835 merged in last 48h, no open upstream PRs | #831 partly ported | A user-defined `npm`/`npx` function in .bashrc is counted against the stock block headers and left alone instead of being overridden by the appended block, mirroring the pip guard; #835 skipped as release process, #834 and #833 tied to the 1.150.0 server upgrade DarrenCode has not taken, #832 logged as watch |
| 2026-12-19 | upstream #836-#842 merged in last 48h, no open upstream PRs | #836 partly ported | A relative declared program, a bare-name PATH candidate, a `linker64` relative program, and a ~/.gemini name are now read from the canonical working directory, so a symlinked cwd with `..` resolves where the kernel runs the call instead of beside the link; #841 and #839 skipped as release process, #837 tied to the 1.150.0 server upgrade, #838, #840, and #842 logged as watch bundles |
| 2026-12-20 | upstream #843-#847 merged in last 48h, no open upstream PRs | #843 partly ported | A `//` comment in a settings file now ends at U+2028 and U+2029 as well as CR and LF, matching VS Code's JSONC scanner, so a separator inside a comment no longer hides the setting after it from the migrator or the engine consent restore; #844, #845, and #847 skipped as release process, the rest of #843 logged as watch |
| 2026-12-21 | upstream #848-#862 merged in last 48h, no open upstream PRs | #853 partly ported | A rejected clipboard `writeText` (lost user activation across a menu or async handler, the shape of terminal Copy Selection) now falls back to Android's clipboard through the token-validated bridge instead of the hidden-textarea copy that failed and stole terminal focus; the behavioral suite runs from a wiring test because the integration cannot edit workflow files. #854 and #857 logged as watch together, #855 and #858 skipped as wheel hosting, the rest release and Play process |
| 2026-12-22 | upstream #854, #857, #863 merged in last 48h, no open upstream PRs | #854 and #857 partly ported | The quick actions page gains ^Z Undo, packed evenly so a 320dp window splits seven keys 4 and 3 instead of stranding one, and a focused terminal or Find input is blurred before dispatch when a visible editor is open so the undo reaches the editor and never the shell; #857 arrow repeat has no separate arrow buttons in DarrenCode and its repacking fixes stay watch, #863 skipped as Play release process |
| 2026-12-23 | upstream head unchanged since 2026-12-21, #863 only in last 48h, no open upstream PRs | #808 partly ported | Unit test failures now keep the entry-point stack trace, so a failed assertion with no message still names its test method and source line in the CI log instead of only the exception type; #863 skipped as Play release process as logged on 2026-12-22, and the rest of #808 (asset pack inputs, workflow report retention) stays watch |
| 2026-12-24 | upstream head unchanged since 2026-12-21, no open upstream PRs, none merged in last 48h | none ported | Nothing new to port; daily PR refreshes styx-runtime.json checked date and repo versions/commits, npm latest unchanged and still the installable latest |
