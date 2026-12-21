# Android integration recovery — 2026-12-21

Current integration base is wip/vc167-android-architecture at 804f25c8 (7C at ad6c1d47 plus checkpoint instructions).
Craft 4 development continues on test/craft4. The 6b0854a2 baseline passed host regression but selected zero gated echoes and zero risers. Keep it out of integration pending the checks below.

- Search reachable incoming drops for RISER_BUILD_DROP, HARMONIC_RISER and DROP_SWAP. Require payoff >= 0.70 within 80 ms of landing and score actual landing strength. Exclude ineligible placements even when all alternatives have negative scores.
- Respect all four S4 conditions and Club+ eligibility. A higher-scoring legal echo can win across placements. Protect clean long blends only against collapse per b5ad068c.
- Across 423 regression and 132 holdout pairs require no banned forms, at least one chosen legal gated echo and at least one real-drop riser. Require zero control violations, at most one regression overlap collapse, at least three loop carries, all 12 strict checks and green CI. Explain every changed first choice.
- Restore the reverted Craft 4 base (c4bec7b1 reverted 05cc5c96) and combine the subsequent topic changes with 7C on a candidate branch. Repeat checks before promoting. Keep test/kd-beatgrid separate.
- Android device work remains open. Verify production PCM parity, display timing and sustained playback. Attribute native and managed memory against the 300 MB target using comparable samples across playback phases.
