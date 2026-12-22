# AGENTS.md

«Пара слов» (formerly «Рядом»): offline Android live captions for Russian speech, aimed at people with hearing loss. Kotlin/Compose, Android 14+, ARM64. Offline by default; optional loopback-only device listener and opt-in release metadata checks. Models ship inside the APK. User-facing text and README are in Russian.

## Goals

- **Minimize code quantity.** Prefer deleting code to adding it. Each change should leave the codebase smaller or justify its growth; no speculative abstraction, no dead code, no duplicate helpers.
- **`core/` is shared with a future desktop app.** It must stay pure Kotlin/JVM: no `android.*`, no Compose, no Android clocks or logs (inject them). Move platform-independent logic (pipeline decisions, speaker tracking, caption assembly, scoring) into `core/`; keep `app/` a thin Android shell (audio I/O, native engines, storage, UI).

## Layout

- `core/`: pure Kotlin logic and contracts (unit-tested on the JVM). Put testable logic here.
- `asr/`: shared JVM streaming GigaAM, ReDimNet2-B3 and ASR benchmark. Keep model versions, embeddings and G2 calibration separate. `eval/`: desktop CLI.
- `app/src/main/java/org/localcaptions/`: `audio/` (capture, pipeline), `ml/` (T-one, GigaAM-v4, CAM++, Silero, Nemotron), `data/` (Room plus Keystore encryption), `ui/` (Compose).
- `app/src/androidTest/`: device tests and benchmarks; `AsrEvalBenchmark` measures ASR quality.
- `tools/`: model provisioning, evaluation, [G2 desktop input](docs/g2-desktop.md), [offline annotation](docs/annotator.md) and release checks. Keep private fixtures outside tracked paths.
- `docs/`: `specification.md` (source spec), `models.md`, `evaluation.md`, `validation.md`, `acceptance.md`. `CONTRACTS.md`: interfaces between modules.

## Toolchain: Docker only

Do not install a JDK or Android SDK on the host. Use Docker, Git and Python 3.11+ for local CI. Only device checks need `adb`; publishing uses authenticated `gh`.

```bash
scripts/ci.sh                    # models SHA-256, unit tests, lint, debug APK + androidTest APK
scripts/ci.sh device <serial>    # + install on phone + instrumented tests
scripts/ci.sh eval   <serial>    # + Golos WER/CER for gigaam-v4 (priority engine)
scripts/docker-gradle.sh <tasks> # any Gradle task inside the localcaptions-build image
```

- Image: `docker/Dockerfile`. Gradle cache: the Docker volume `localcaptions-gradle`.
- `<serial>`: from `adb devices`. Pixel 7 Pro is the performance baseline. Verify the selected model and serial before authorized device checks. Never interrupt a conversation, uninstall on signature mismatch or capture private audio in tests.
- Model weights are not in Git; they live under `app/src/main/assets/models/`. Follow [the build guide](docs/guide.md) for the original model archive, then run `python3 tools/provision_models.py --download`. Source-only releases lack weights, and the downloader alone cannot restore local GigaAM exports.

## Measuring changes

Every ASR change (model, quantization, chunking, streaming state) needs a before/after accuracy run on the same corpus; use the host by default. GigaAM-v4 is the priority engine (far-field speech is the main use case); T-one is on hold:

```bash
python3 tools/asr_eval.py run --host --set golos-quick --label "what changed"
python3 tools/asr_eval.py run --host --tag <variant> --model-dir <dir>
# Device RTF, thermal, app and microphone behaviour; T-one accuracy:
python3 tools/asr_eval.py run --set golos-quick --serial <serial>
```

Results go to `eval-data/results/` and the printed Δ compares with the previous run. For ASR changes, report WER/CER plus latency, stability and RTF in the PR. Details: `docs/evaluation.md`.

Every recognition change must report before/after tuning and held-out rows from `python3 tools/voice_bench.py --label "what changed"` in `docs/bench-progress.md`. Use `--quick` only for iteration, not acceptance. Speaker and ASR accuracy are host tests; phones are for performance and UX. See `docs/evaluation.md#voice-bench`.

## Git workflow (mandatory)

- The root checkout stays on `main`, clean and up to date (`git pull --ff-only`). Never develop there.
- Work in a worktree: `git fetch origin && git worktree add .worktrees/<topic> -b <topic> origin/dev`. `.worktrees/` is gitignored.
- Make atomic commits: one logical change per commit, with a message explaining what and why. Commit as you go.
- Feature PRs target `dev`. Only promote a verified version from `dev` to stable `main` via PR. Run `scripts/ci.sh` before merging, use merge commits, never squash. Keep both long-lived branches. Remove only finished, clean feature worktrees and branches.
- Follow [docs/releases.md](docs/releases.md). The first [CHANGELOG.md](CHANGELOG.md) section drives versionName, increasing versionCode, offline “Что нового” and GitHub Releases. Preview with `python3 tools/release.py`. Publishing requires approval and a clean, verified main SHA. Use a new version after any published tag, including prereleases. Never move a published tag or attach local diagnostics or signing material.

## Rules

- Privacy: never commit user audio, transcripts, voice profiles or device diagnostics. `eval-data/` and `artifacts/` are gitignored; only public corpora (Golos, RuLS) go in `eval-data/`.
- Keep it simple: small single-purpose classes, plain functions over frameworks.
- INTERNET is only for the enabled loopback bridge (127.0.0.1) and `app/src/main/java/org/localcaptions/GitHubRelease.kt`: after explicit consent, GET https://api.github.com/repos/peacedata-org/paraslov/releases/latest (bounded metadata only, no redirects or personal payload). Automatic checks require separate opt-in, at most daily on idle foreground entry. No APK downloads, other outbound connections or cloud dependencies.
- Ship Qualcomm QAIRT inside the Android APK with its original licenses and notices, never as standalone libraries. Keep it enabled in universal builds.
- Credit third-party data and models (licenses in `third_party/`, Golos in `docs/evaluation.md`).
