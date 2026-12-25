# OpenCB triage agent

Local worker that triages Open Community Build failures with **local coding agents** (Claude Code, Codex, Cursor
CLI, optionally [Orca](https://github.com/VirtusLab/orca) flows). No model API keys are used. The dashboard
(`/dashboard/triage`) is the source of truth: it creates sessions and cases, shows progress, and holds the drafts an
admin must approve before anything is published.

```
dashboard (sessions, cases, drafts, approvals)  <── lease / report ──  triage-agent (this project)
        ▲                                                              ├─ agents: claude | codex | cursor | orca
        │ build results (Elasticsearch)                                ├─ local builds: scripts/run-in-container.sh
GitHub Actions: buildSingle (reruns), triageVerifyConfig, bisectReproducer ◄── gh (operator account) ──┘
```

## Setup

1. Tools on the machine: `scala-cli`, `docker`, `git`, `gh` (logged in as the operator), and the agent CLIs you
   configure (`claude`, `codex`, `cursor-agent`, `orca`).
2. Checkouts: this repository (the worker uses its scripts and creates git worktrees of it) and optionally
   `scala/scala3` next to it.
3. Worker token: an admin creates one on the dashboard **Triage** page and stores it in `TRIAGE_TOKEN`.
4. Optional `~/.config/opencb-triage/triage.conf` (or `TRIAGE_CONFIG`) overriding `resources/reference.conf`:

```hocon
triage {
  worker-id = "triage-laptop"
  limits { parallel-cases = 4, local-builds = 4 }
  agents {
    classify { agent = "codex", model = "gpt-5.1-codex", timeout-minutes = 20 }
    minimize { agent = "claude", model = "claude-opus-5-5", timeout-minutes = 180 }
  }
}
```

Agents are chosen **per kind of task** (`classify`, `compare-logs`, `test-triage`, `reproduce`, `minimize`,
`dedupe`, `config-fix`, `draft-issue`); `agent-commands` holds the headless command template of each agent.

## Commands

Run them from the repository root, as `scala-cli run triage-agent -- <command>`:

| Command | What it does |
| --- | --- |
| `daemon [--interval-minutes 30]` | Scheduled mode: create sessions for finished scheduled builds, sync the issue index, process all cases, publish approved drafts, track fixes |
| `worker [--max-cases N]` | Process leased cases until none are left (on-demand mode) |
| `sessions auto` | Create sessions for finished scheduled builds (baseline resolved by the dashboard) |
| `sessions create <target> [base]` | Session for any build id; admins can also use the **Triage** button on the compare page |
| `publish [--dry-run]` | Publish drafts approved in the dashboard: gist + issue in `scala/scala3`, or PR in this repository |
| `track` | Mark cases fixed / resolved / won't fix, follow duplicates |
| `index sync`, `index search <text>` | Local full-text index of `scala/scala3` issues used for duplicate detection |

### Automatic triage of scheduled builds

Each weekly workflow (`buildExecuteScheduledWeekly-A/B.yaml`) ends with a `request-triage` job
(`requestTriage.yaml`). It checks the other part of the same scheduled build, and the run that finishes last creates
the triage session in the dashboard, with the baseline resolved automatically. This needs the repository secret
`OPENCB_TRIAGE_TOKEN`: a worker token minted on the dashboard Triage page, e.g. labelled `github-actions`. Without
the secret the job only prints a notice.

The cases are then processed by a local worker running `daemon` (launchd agent or cron on the triage machine). Its
`sessions auto` step stays as a fallback: it creates a session for any finished scheduled build that still has none.

### Local testing

1. Start the dashboard with `./dashboard/start.sh --unsafe-local-admin`. **Unsafe, local only:** every visitor acts as
   an admin, without GitHub OAuth. The flag is refused when `GITHUB_CLIENT_ID` is set, and a red banner is shown on
   every page.
2. Create a worker token and a session on `http://localhost:8080/triage`.
3. Run the worker with `triage { dashboard.url = "http://localhost:8080", ci.enabled = false }`. With CI disabled it
   dispatches no workflows and pushes no branches.

## What happens to a case

1. **Novelty**: continuous failures are compared with the base build's error log (deterministic keys, then the
   `compare-logs` agent for unclear cases). If the failure is unchanged, the case inherits the previous case's result
   (issue / PR links, status).
2. **Classify** (`opencb-triage-classify` skill): category, failure kind (compile / test / ...), summary.
3. **Quick check**: the CI log is scanned for infrastructure errors (HTTP 4xx/5xx from Maven or Sonatype, unresolved
   downloads, connection errors, timeouts, OOM, Docker). Only those, and build-infra / test-infra / unknown
   classifications, are worth building again. Clear compile errors skip all rebuilds and go straight to step 6, with
   the project sources shallow-cloned at the revision from the CI build plan.
4. **Flakiness** (retry-worthy failures only): up to 2 CI reruns (`buildSingle.yaml`, same compiler) and 1 local
   rerun in the CI builder container (**R1**). Any pass means **flaky** (infra or compiler). The build plan is taken
   from the commit the CI build ran on and passed as `scripts/run-in-container.sh --build-config <file>`. When the
   project is missing from it, the coordinator regenerates its config. A local failure that differs from CI becomes
   **not-reproduced**, shown in red on the dashboard. Setup problems become **needs-human** instead.
5. **Routing**:
   - Compile errors go to step 6. Test failures are built locally with both compilers: tests passing with the base
     compiler but failing with the new one are runtime regressions and go to step 6.
   - Test failures caused by missing infrastructure (`opencb-test-triage`), migration-fixable failures, and
     build-infra failures go to step 7.
6. **Regressions**:
   - If no standalone reproducer can be made, the project is built locally once, to tell "reproduced in the
     project only" (needs-human, R1) from not-reproduced.
   - Reproducers are scala-cli sources, or a `repro.sh <scala-version>` script for multi-step cases such as binary
     incompatibilities (a library packaged with the good compiler, used by the bad one). The script exits non-zero
     for bad versions, the same contract as scala3's bisect script.
   - Minimization must remove all external dependencies, otherwise the attempt is rejected with feedback.
   - **R2** is a scala-cli reproducer that may keep its dependencies, **R3** has no dependencies, and **R4** is
     minimized. Each rung is verified by the worker: it must fail with the target compiler in an equivalent way and
     pass with the base compiler.
   - **Dedupe**: candidates from the local index, judged by an agent. A duplicate of an open issue is tracked instead
     of reported again.
   - **Bisect**: `bisectReproducer.yaml` runs scala3's `project/scripts/bisect.scala`.
   - **Draft**: the issue body and gist files go to the dashboard as **awaiting-approval**.
7. **Configuration fixes** (`opencb-config-fix`):
   - The agent changes only `coordinator/configs/**`. The worker rejects any other change, verifies the fix locally,
     pushes a `triage/...` branch, and dispatches `triageVerifyConfig.yaml` on it. That workflow regenerates the
     config with the coordinator and builds the project with the same compiler.
   - A PR draft linking the green verification run waits for approval.

**Resuming.** **Re-triage** on the case page reuses the results of previous runs whose inputs are unchanged:
classification, reproducers (re-verified with both compilers, only the agent step is skipped), minimization, the
duplicate check (while the issue index is unchanged) and bisect. **Re-triage from scratch** discards the case's work
directory. An agent that writes a missing or invalid `result.json` is asked once more, with the error.

**Issue drafts** follow the OpenCB regression report format (scala/scala3#26887, #26816). The worker builds the
body: provenance with a dashboard logs link, last good / first bad version, bisect commit, inlined code (a gist
only for long reproducers), and cleaned output (collapsed when long). The agent writes only the title, context,
expectation and `area:*` labels. Labels always include `itype:bug` and `regression`, `itype:crash` for compiler
crashes, and only labels that exist in scala/scala3.

Admins review drafts at `/dashboard/triage/drafts`: edit, approve or reject. Editing revokes an approval, and the
approval is bound to a content digest. `publish` (or the daemon) then creates the gist and issue, or the PR, with the
operator's `gh` account.

Logs given to agents are files of increasing size: `*.errors.log` (unique error lines), `*.excerpt.log` (errors with
context and the tail) and the full log. Agents are told to search the full log rather than read it whole.

## Safety

- Agents and builds run with GitHub tokens removed from the environment and `GH_CONFIG_DIR` pointing to an empty
  directory. Only the worker's publisher, and the branch push of a config fix, use the operator's credentials.
- Every claim of an agent is re-verified by the worker: reproduction on both compilers, failure equivalence, allowed
  paths of config changes.
- Nothing is published without an admin approval of the exact content. Issues carry a hidden marker so retries never
  create duplicates.
- Dashboard artifacts are short-lived excerpts: 100 KB each, 10 MB in total, and 7 days of retention. Full logs
  stay in CI, and reproducers live in gists once published.
