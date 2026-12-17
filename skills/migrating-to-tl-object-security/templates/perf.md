# Security storage performance of <APP>

<!--
SKILL.md step 6b. Measure before the rollout, on production-size data (or an agreed estimate). Background:
engine-reference.md §Security storage, patterns.md §Performance-friendly role rules.
-->

## Data volume

| Type | Production (estimate) | Measurement DB |
|---|---|---|
| <main business object> | | |
| <parts per object> | | |
| <releases / snapshots> | | |
| <mass data: journal entries, change logs> | | |
| accounts / groups | | |

How the measurement DB is built: <seed script, import N times, …>.

## Tools (local deploy aspect only)

- full rebuild: <script function around `AccessManager.reload()`>
- time per rule as in the full rebuild: <…>
- rules a change invalidates completely: <simulation of the incremental update>
- REST probe paths: <…>

## Findings

1. <rule / path, why expensive (non-invertible step, inverse steps over mass data, long chain)>

## Changes

- V1: <…> (decision D#)

## Results

| | before | V1 | V1 + … |
|---|---|---|---|
| full rebuild at startup (empty storage) | | | |
| rules invalidated completely by <typical change> | | | |
| <typical write: create, change scope, release, import> | | | |
| <heaviest view / list check> | | | |
