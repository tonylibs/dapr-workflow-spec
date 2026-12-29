# Release process

How versions, component images, and the Helm chart get released in this repo.

We keep **semver pinning**: the chart pins each component to a numbered image tag
(`ghcr.io/tonylibs/dws-run-shell:0.2.0`), not `latest` or a commit SHA. Numbered
images only exist once a component's git tag is pushed, so releasing is a chain of
three **deliberate, human-gated** steps with automation in between.

## The three cuts

| # | Action | Trigger | Produces | Gate |
|---|---|---|---|---|
| ① | Bump component version | merge that component's release-please PR | version file + `CHANGELOG.md` + `.release-please-manifest.json` updated; `<component>-v<version>` tag pushed, PR labeled `tagged` (no build) | human merges PR |
| ② | Cut component image | run **component-release** workflow | tag ensured → `<component>.yml` dispatched on it → `:<version>` image in ghcr.io | human dispatch |
| ③ | Cut chart | run **chart-release** workflow → merge its PR | `values.yaml` pinned + `Chart.yaml` bumped → chart `vX.Y.Z` + OCI push + GitHub Release | human dispatch + merge |

```
   AUTOMATIC (every PR)                DELIBERATE (you decide when)
┌────────────────────────┐   ┌──────────────────────────────────────────────┐
│  merge feature PR      │   │  ① merge component's release-please PR         │
│  → build + test        │   │     → version file + CHANGELOG + manifest      │
│  → push :latest :sha   │   │     → pushes <component>-v<version> tag        │
│     (NO build, NO :semver image yet)           │
│    (NO version image)  │   │                                                │
│                        │   │  ② run component-release (pick component)      │
│  release-please keeps  │   │     → dispatches build on <component>-v<version>│
│  a standing release PR │   │     → component build fires → push :<version>  │
│  updated per component │   │                                                │
│                        │   │  ③ run chart-release → merge its PR            │
│                        │   │     → pins :<version> into values.yaml         │
│                        │   │     → helm.yml tags vX.Y.Z, OCI push, Release  │
└────────────────────────┘   └──────────────────────────────────────────────┘
```

## Why component releases are separate from PR merges

Merging a PR to main **does** build and push the component image — but only tagged
`:latest` and `:<short-sha>`. The numbered `:<version>` image is minted **only** by
pushing the `<component>-v<version>` git tag (see each component workflow's
`Extract version from tag` / `type=match` step). So the chart can only pin a semver
that a component release has actually produced.

`release-please.yml` sets `skip-github-release: true` on every package, so merging a
release PR bumps the version/CHANGELOG/manifest but creates **no GitHub Release and
no build** — that's what keeps releases deliberate instead of firing on every merge.

Merging a release PR does push the `<component>-v<version>` git tag (at the merge
commit) and relabels the PR `autorelease: tagged`, via the "Mark merged release PRs as
tagged" step in `release-please.yml`. release-please (manifest mode) finds a
component's previous release only through a GitHub Release or that tag; without it,
the next run starts from scratch and opens a wrong follow-up PR full of old commits.
If tagging fails the PR stays `autorelease: pending`, release-please stops for that
run, and the next push to main retries.

`component-release` is the deliberate build-and-publish step: it reuses the tag (or
creates it for a bootstrap/hotfix) and dispatches `<component>.yml` on it, since tags
pushed with `GITHUB_TOKEN` never trigger `push: tags` builds.

Because no GitHub release is created, release-please never relabels the merged release
PR from `autorelease: pending` to `autorelease: tagged`, and a PR left at `pending`
makes every later run abort ("There are untagged, merged release PRs outstanding") for
all components. The tagging step above does the relabel itself, only after the tag
exists. If a run is still blocked, create the tag and relabel the merged PR by hand
(`autorelease: pending` → `autorelease: tagged`), then re-run release-please.

`dws-controller`, `dws-orchestrator` and `dws-step` (Maven) also set `skip-snapshot: true`. We publish
container images only, so the post-release `-SNAPSHOT` version-bump PRs add noise (they
show up as empty PRs) and are suppressed.

**Which commit gets tagged.** When `component-release` has to create the tag itself (no tag exists yet), it tags the component's release commit —
`git log -1 --first-parent -- <component>/CHANGELOG.md`, i.e. the merged release-please PR —
not `main`'s HEAD. release-please uses the tagged commit as the cut-off when collecting
commits for the next release PR, and that commit has to touch `<component>/`; a tag on an
unrelated commit makes it re-list old commits. When the component has no
`CHANGELOG.md` history (bootstrap), the workflow needs `force=true` and then tags the latest
first-parent commit that touches `<component>/` (not bare `HEAD`, which would leak history, see
[First release of a new component](#first-release-of-a-new-component)); without `force` it fails.

## Ordering rules (enforced)

- **① before ②.** `component-release` reads the version from the manifest and refuses
  to tag unless the manifest **and** the component's `CHANGELOG.md` already record it
  (proof the release PR was merged). Override with `force=true` only for a bootstrap
  component (no CHANGELOG yet) or a hotfix tag.
- **② before ③.** `chart_release.py` pins the highest existing `<component>-v*` tag.
  If you run chart-release before the component tag exists, it pins nothing new.
- **Which images the chart pins.** `VALUES_ANCHORS` in `.github/scripts/chart_release.py` lists
  every component whose image `charts/dws/values.yaml` pins, keyed by the `repository:` string that
  precedes its `tag:`. A new chart-deployed component needs an entry there, or chart-release never
  moves its tag. `dws-schedule-time` (`scheduleTime.image`) is pinned this way; its `0.1.0` default
  only resolves once its first `dws-schedule-time-v0.1.0` image exists (bootstrap, see
  "First release of a new component").

## Common flows

- **Ship one component:** ① merge its release PR → ② run `component-release` for it.
  Chart untouched.
- **Ship a chart rollup:** ①+② for each component you want to advance, then ③ once.
  `chart-release` sweeps every moved component into a single chart bump.
- **Chart-only change** (template/values, no component moved): skip ①/②, run
  `chart-release` with an explicit `chart_version` input.

## Workflows involved

| Workflow | File | Trigger |
|---|---|---|
| release-please | `.github/workflows/release-please.yml` | push to main (auto) |
| component-release | `.github/workflows/component-release.yml` | `workflow_dispatch` |
| chart-release | `.github/workflows/chart-release.yml` | `workflow_dispatch` |
| helm-chart (publish) | `.github/workflows/helm.yml` | push to `charts/**` on main |
| per-component build | `.github/workflows/dws-*.yml` | push to path / `<component>-v*` tag |
| dws-step | `.github/workflows/dws-step.yml` | PR / push to `dws-step/**` on main / `dws-step-v*` tag / manual. Gate: `spotless:check` then `./mvnw verify`; image job builds (PR) or publishes `:latest` + `:<sha>` (+ `:<X.Y.Z>` on a tag). No image smoke test yet, see the workflow comment |
| dws-flow | `.github/workflows/dws-flow.yml` | same triggers on `dws-flow/**` / `dws-flow-v*`. Gate: `dotnet test test/dws-flow.Tests.csproj`; image job smoke-tests `GET /healthz` before pushing |
| dws-schedule-time | `.github/workflows/dws-schedule-time.yml` | same triggers on `dws-schedule-time/**` / `dws-schedule-time-v*`. Gate: `dotnet test test/dws-schedule-time.Tests.csproj`; image job smoke-tests `GET /healthz` (`{"status":"ok"}`, no sidecar or cluster needed) before pushing. Pinned by the chart as `scheduleTime.image` |
| dws-jq | `.github/workflows/dws-jq.yml` | same triggers on `dws-jq/**`, `conformance/expressions/**` / `dws-jq-v*`. Gate: `go vet`, `gofmt`, `go test -race` (includes the expression corpus); image job smoke-tests `/healthz` and `/run` before pushing. The chart pins it as `controller.images.jq`; the controller deploys one per expression site (2m.2) |
| dws-mid-bearer | `.github/workflows/dws-mid-bearer.yml` | same triggers on `dws-mid-bearer/**` / `dws-mid-bearer-v*`. Gate: `go vet`, `gofmt`, `go test -race`; image job builds `/bearer.wasm` with TinyGo 0.34.0, checks the Wasm magic bytes and a non-root `cp`, then pushes. Not pinned by the chart: the controller pins its digest (OWS 4.1d) |

## First release of a new component

A component added to `release-please-config.json` before it has any tag (`dws-step` and
`dws-flow` at the time of writing) needs a one-time bootstrap, or release-please lists its
whole pre-existing history in the first release PR. Behaviour below was checked by running
release-please 17's own `Manifest.buildPullRequests()` against a local git history (no GitHub
needed); the numbers are from that run.

How release-please decides the cut-off:

- With a manifest version but no tag, the component counts as "needs bootstrap". The commit walk
  then only stops at `bootstrap-sha` from `release-please-config.json`; without it, merging the PR
  that adds the component opens an immediate, wrong `0.2.0` PR listing old `feat`/`fix` commits
  (reproduced: 4 old commits for `dws-step`, 1 for `dws-flow`).
- `bootstrap-sha` is top-level and global, but it is ignored once every configured component has
  a tag, and every other component already has one. It is set to the `main` commit just before
  the CI PR (`63f261d`). **If `main` moved before the CI PR merges, move it to the then-current
  `main` HEAD** (or work between the two lands in the first release as post-0.1.0).
- A tag only trims history if the tagged commit **touches `<component>/`**. A tag on a commit that
  does not (e.g. bare `main` HEAD after an unrelated merge) makes release-please re-list the
  component's whole history (reproduced: 6 and 1 old commits listed). `component-release` with
  `force=true` therefore tags the latest first-parent commit touching `<component>/`.

Runbook (once per new component; do all steps for `dws-step` and `dws-flow`):

1. **Merge the CI PR.** Its title must be a non-releasable type (`ci`/`docs`/`chore`), otherwise the
   merge itself is a release-worthy commit. release-please runs on the push and, thanks to
   `bootstrap-sha`, opens **no** PR for the two components.
2. **Seed the tag and cut `:0.1.0` right away**, before further work lands under `dws-step/` or
   `dws-flow/`: run `component-release` with `component = dws-step`, leave `version` blank (the
   manifest says `0.1.0`), `force = true`; repeat for `dws-flow`. This tags the CI PR's merge
   commit `dws-step-v0.1.0` / `dws-flow-v0.1.0` and dispatches the component workflow on the tag,
   which publishes `ghcr.io/tonylibs/<component>:0.1.0`. `force` is needed because there is no
   `CHANGELOG.md` yet; it only skips the "release PR merged" guard, which cannot apply to a first
   release.
3. **From then on, the normal three cuts apply**: the next `feat`/`fix` under the component opens
   its release PR, listing only commits after the seeded tag (reproduced: after seeding, a later
   `feat(step)` and `fix(flow)` are the only entries; an unrelated `docs` commit is absent).

`dws-mid-basic` and `dws-mid-bearer` (OWS 4.1c) skip the seed-and-force step. Each manifest entry
starts at `0.0.0` and each package sets `"initial-version": "0.1.0"` in `release-please-config.json`
(without it, a package with no previous release is proposed at `1.0.0` whatever the manifest says), so
the first `feat` opens an ordinary `0.1.0` release PR (`dws-mid-basic` 0.1.0 came out this way);
merge it (cut ①), then run `component-release` for `dws-mid-bearer` without `force` (cut ②). That
publishes `ghcr.io/tonylibs/dws-mid-bearer:0.1.0`. The first push creates a **private** GHCR package;
make it public once in the package settings (no pull secret is planned for the init container).

`dws-jq` (ADR 0014, row 2j) follows the same `dws-mid-*` / `dws-schedule-time` path: manifest `0.0.0`
with `"initial-version": "0.1.0"`, so its first `feat(jq)` opens the `chore(release): dws-jq 0.1.0` PR
(cut ①); run `component-release` for `dws-jq` without `force` (cut ②, publishes
`ghcr.io/tonylibs/dws-jq:0.1.0`) and make the new GHCR package public once.

`dws-schedule-time` (scheduling Phase 6a) follows the `dws-mid-*` path too, not the seed-and-force
one: it arrives with its whole feature history (`feat(schedule-time)` commits), so a manifest of
`0.1.0` would make release-please propose `0.2.0` on top of an unreleased `0.1.0`. Its manifest
entry is `0.0.0` with `"initial-version": "0.1.0"`; after the branch merges, release-please opens
the `chore(release): dws-schedule-time 0.1.0` PR listing those commits. Merge it (cut ①), run
`component-release` for `dws-schedule-time` without `force` (cut ②, publishes
`ghcr.io/tonylibs/dws-schedule-time:0.1.0`, the tag `charts/dws/values.yaml` already pins), and
make the new GHCR package public once, as for `dws-mid-bearer`. Until then a default chart install
cannot pull the scheduler image.

`bootstrap-sha` is inert after step 2 and can be deleted in a later cleanup; leaving it is harmless.

Checks that need a real GitHub run: that the tag push and the `workflow_dispatch` on a tag work with
the repo's permissions (as for every other component), and the first real release-please run after
the merge.

## Notes on current state

- `dws-step` and `dws-flow` build and publish images (`:latest`, `:<sha>`, and `:<X.Y.Z>` from a
  tag) but are **not pinned by the chart** until Phase 4 of the workflow-runtime roadmap: the
  controller deploys them per workflow node, and `chart_release.py` only pins components it knows,
  so their tags are not consumed by the chart yet.
- `dws-flow` has a single version source, `dws-flow/version.txt`: release-please bumps it (the
  `simple` release type, like the Go components), and `dws-flow.csproj` reads it into
  `<Version>`, so the version is also on the assembly (`0.1.0` verified). release-please has no
  native .NET type.

- `values.yaml` today pins `latest` for most components and `"1.0"` for
  controller/admin/console. `chart_release.py` self-heals these to real semver on the
  next ③ run — but each of those components needs a `<component>-v<version>` tag to
  exist first. Run ② once per component to mint the images, then the first ③
  normalizes `values.yaml`.
- First-party image tags (`ghcr.io/tonylibs/<name>:<tag>`, in `image:` lines and env
  `value:` lines) are masked alongside `helm.sh/chart` and `app.kubernetes.io/version` in
  `charts/dws/tests/observability-render-test.sh`, so a chart-release re-pin of
  `values.yaml` does not fail the byte-compare against the default-render baseline.
  Third-party images stay unmasked.
- `dws-call-a2a` is pinned by `chart_release.py` like the other step images
  (`controller.stepImages.callA2a`); it no longer stays on `latest`.
- `"1.0"` is not valid semver; the manifest already carries proper `X.Y.Z` values, so
  the pins converge to `X.Y.Z` after the first component + chart release.
