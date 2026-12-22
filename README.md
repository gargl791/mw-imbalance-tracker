# Imbalance Tracker

A MotiveWave overlay study that detects **stacked order-flow imbalances** and draws them as horizontal lines on the chart. Rows can be grouped by a configurable number of ticks (default 4, e.g. 1.00 point on NQ) so the results line up with the Volume Imprint view.

## How it works

1. Each bar's ticks are built into a volume profile with `Ticks per Row` ticks per row.
2. Imbalances are compared **diagonally**: ask volume in a row against bid volume in the row directly below it.
   - Bullish: ask(row above) / bid(row below) >= ratio
   - Bearish: bid(row below) / ask(row above) >= ratio
3. When at least `Min Stack Levels` consecutive rows are imbalanced in the same direction, a line is drawn at each imbalanced price (bullish colour or bearish colour).
4. Lines extend to the right until price touches them (optional), a max length is reached, or the session ends.

Ratio and Min Stack count **grouped rows**, not ticks. Stack of 3 at 4 ticks per row = a zone about 12 ticks tall.

## Requirements

- Tick data (the study requires volume and reads historical ticks).
- Tested only by compile review so far: check results against Volume Imprint before relying on them.

## Settings

| Setting | Meaning |
|---|---|
| Session | Regular, Extended or Chart session data. With Regular (or Chart on a regular-hours chart), overnight ticks and bars are ignored: they neither create nor end lines |
| Reset on New Session | Remove earlier sessions' lines and stop extending at a new session, without rescanning them. In Regular mode this happens at the regular open; earlier sessions are also not shown when the study is loaded mid-session |
| Ticks per Row | Ticks grouped into one row (default 4) |
| Imbalance Ratio % | Threshold, 300 = 3:1 (default 300) |
| Min Stack Levels | Consecutive imbalanced rows required (default 3) |
| Fuzzy Stack Detection / Max Search Levels | Allow gaps: within a window of N rows, at least Min Stack rows imbalanced |
| Volume Filter | Dominant side must have at least this volume (optional) |
| Delta Filter | Difference between the two sides must be at least this (optional) |
| Max Line Length (Bars) | Cap line length (optional) |
| Max History Bars | How many bars back to calculate (default 100) |
| End on Touch | Stop a line when price trades through it |
| Ignore Zero Values | If off, a zero opposite side counts as an imbalance |
| Bullish / Bearish Color, Line Width | Appearance |
| Dynamic Line Height | Draw each imbalance as a block one row tall instead of a line |
| Line Alignment / Line Offset (px) | Position of the line within the bar |

## Usage

1. Add **Imbalance Tracker** from the Volume Based menu to your tick-capable chart.
2. Set Ticks per Row and Ratio to match Volume Imprint (e.g. 4 and 300 for NQ).
3. Set Min Stack Levels to the stack size you want to see.
4. Compare a few bars against Volume Imprint. If they differ, check Ignore Zero Values and the Volume/Delta filters first.

Changing any setting clears stored results and recalculates history. The developing bar may be partial right after a change.

## Build

See `compile.md`.
