# Speaker-name accuracy: commitment

- **Written:** 2026-12-18, by Claude Opus 5.5, before opening the full repository
- **For:** an independent audit by another agent, such as Gemini or Codex
- **Scope:** names shown in **LITE** mode, on both input and display paths:
  - **Phone:** phone microphone, captions on the phone
  - **Glasses:** Even G2 microphone, captions on the glasses, processing on the phone

## 1. The promise

I will work toward the targets in section 2, deliver the items in section 5, and report the result as pass or fail.

I will not change a target, definition or pass rule because of anything I find in the full repository or in later results. The method may change. The targets may not.

I cannot guarantee that the targets are reachable. If one is missed, the report will say **NOT MET** and give the measured number.

## 2. Fixed targets

All three must pass **separately for the phone and for the glasses**: six results, all required. Phone and glasses results are never averaged. Both paths use the same frozen build; any settings that differ between them are listed in the report.

| ID | Target | Pass |
|---|---|---|
| T1 | Shown contact names that are correct, by time | at least 99.9% |
| T2 | Contacts' speech that gets the correct name | at least 85% |
| T3 | Contacts' turns of 1.5 s or longer that show the correct name within 5 s of the turn starting | at least 75% |

Compare unrounded values: 99.89% fails T1.

**LITE must pass on its own.** Nemotron, the FULL-mode model, may not run in LITE or supply its labels. Switching to FULL during a test fails that run. Nemotron may be used offline for comparison only.

## 3. Definitions

- **Contact:** a person enrolled in the app, including the phone's owner ("Я"). The glasses' label for their wearer counts as the owner's name, right or wrong.
- **Reference:** human-checked labels of who spoke when. For mixed public clips, the labels known from construction.
- **Named time:** for each caption showing a contact's name, its overlap in milliseconds with each reference turn. If two people speak at once, both overlaps count. There is no forgiveness margin at speaker changes.
- **T1** = correct named time / all named time.
  - A stranger or another contact under a contact's name is wrong.
  - If a caption ever showed a wrong name, even briefly, all its named time is wrong.
  - A named caption that overlaps no reference speech is wrong for its full length.
- **T2** = contacts' reference speech covered by a correct final name / all contacts' reference speech. Overlapped speech and speech with no caption stay in the denominator.
- **T3** counts turns that never get a name as misses. Delay runs until the name is on the screen being tested, phone or glasses, and includes processing and transfer.
- "Unknown voice" and anonymous labels are not names. They cannot fail T1, but they lower T2 and T3.
- Names the user assigns or corrects by hand do not count as correct in any target.

## 4. Final test rules

1. No person in the final set appears in tuning, training or earlier benchmark data.
2. Each path, phone and glasses, has its own recordings with at least 30 people; the same people may appear in both. Each covers quiet rooms, background noise, distant speech, interruptions, similar voices and strangers who are not enrolled.
3. Code, models, thresholds and the scorer are frozen, with SHA-256 hashes recorded, before the set is scored.
4. The set is scored once. If a crash or scorer bug forces a rerun, both runs and the reason are reported.
5. No session is removed after its result is seen. Results are also reported per condition and per person.
6. T3 must be measured on real hardware: a phone for the phone path, and a phone with G2 glasses for the glasses path.
7. Glasses tests use audio and wearer/direction data recorded by real G2 glasses. Phone or public audio cannot stand in for them.

**Met and proven are separate claims.** "Proven" is judged separately for phone and glasses, and also requires a one-sided 95% lower bound of at least 99.9% for correct naming decisions. One decision is one named caption. It is wrong if it ever showed a wrong name. With zero errors this needs about 3,000 independent decisions; with one error, about 4,750. Captions from the same person or conversation are not fully independent, so the report must also give a bound that accounts for this grouping.

**If real, consented recordings are not available,** I will use unseen public recordings and label the result "public data only, not proven on real conversations". That applies to the phone path only. Without G2 recordings, all glasses targets are **NOT MEASURED**. Without a real-hardware test, T3 is **NOT MEASURED** for that path. Any NOT MEASURED target means the overall result is not a pass.

## 5. Deliverables

| ID | Deliverable | Done when |
|---|---|---|
| D1 | Baseline | Unmodified LITE is scored on T1 and T2 for phone and glasses, and on T3 where hardware is available, with the command and raw output saved |
| D2 | Scorer | It implements section 3, has tests for every rule there, and covers LITE on both phone and glasses |
| D3 | Error breakdown | Measured effect of perfect speaker changes and of perfect voice matching, each tested separately |
| D4 | Improved LITE | Better speaker-change detection and evidence gathered across turns, without Nemotron, shared by phone and glasses and compared with D1 on the same data |
| D5 | Voice matching | At least two voiceprint models compared on the same tuning data. Fine-tuning only if D3 shows matching is the bottleneck |
| D6 | App behaviour | Neutral label first and name once confirmed, on phone and glasses. One-tap correction on the phone |
| D7 | Final report | All six results marked MET, NOT MET or NOT MEASURED, with hashes, commands, raw output and every failed experiment |

Skipped or unfinished items are listed as **NOT DELIVERED**, with the reason. Stopping early does not turn a missed target into a pass.

**Needed from the owner:** the model files or permission to download them, consented recordings from both the phone and G2 glasses, an Android phone, and G2 glasses.

## 6. Changes

Only the owner can change this document after accepting it. A change is added below with its date and reason, and the original text stays. The final report must give results against the original targets as well as any new ones.

## 7. What I had already seen

This is not a fully blind commitment. Before the owner told me not to use git, I read these from local git history:

- the README, recent commit titles, and parts of AGENTS.md, the evaluation notes and the benchmark history;
- one benchmark result close to this goal: on VoxForge tuning data, the best plain-cosine setting within a 0.10% limit for each wrong-name error had 51.12% of caption time labelled correctly, and 34.44% for the owner's voice.

Those figures use different formulas from T1 and T2, so they are not directly comparable. Knowing them, I first proposed 70% for T2 and 50% for T3. Before accepting the document, the owner raised these to 85% and 75%, and added the glasses and the LITE requirement. These are demanding targets, not forecasts. I have not fetched anything from the remote repository.

## 8. Audit checklist

1. Does this file match the owner's saved copy?
2. Does the scorer follow section 3 exactly? Recompute T1 to T3 from the raw output.
3. Were the hashes recorded before the final set was scored?
4. Does anyone in the final set appear in earlier data?
5. Is every deliverable present or marked NOT DELIVERED?
6. Are all misses, reruns and failed experiments reported?

## Amendments

None.
