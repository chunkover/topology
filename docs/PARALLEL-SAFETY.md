# Parallel-safety model

## Core rule

A task is not parallel-safe merely because it is computationally expensive or because it is submitted to a worker pool. Safety requires explicit ownership, dependencies, and a defined commit point.

## Main hazards

- Data races and lost updates.
- Deadlocks and lock-order inversions.
- Reading partially updated world state.
- Changing tick order or random-number consumption.
- Cross-region entity, block, fluid, and redstone interactions.
- Callbacks into mods that assume the main thread.
- World unload or chunk unload while work is outstanding.
- Exceptions or native failures after partial mutation.

## Staged execution model

1. **Serialized baseline:** preserve the existing execution path.
2. **Read-only snapshot work:** workers consume immutable snapshots and produce results.
3. **Validated result application:** results are checked and committed at a defined synchronization point.
4. **Owned-partition mutation:** a worker may mutate data only when it has exclusive ownership under the scheduler's rules.
5. **Cross-partition coordination:** interactions are represented as messages or dependency edges and committed in a controlled order.

This staged approach allows useful parallel work without immediately making the entire world concurrently mutable.

## Ownership and synchronization

The implementation should prefer ownership and immutable data over pervasive fine-grained locking. Where locks are necessary, lock scope and ordering must be documented. Never hold a global world lock across expensive computation. Avoid calling arbitrary mod code while holding internal scheduler locks.

## Legacy mods

Legacy callbacks remain on their expected thread unless a compatibility adapter can prove a narrower safe contract. A mod's declaration alone is not proof. Thread-affinity checks and diagnostics should help identify unsafe access, but they cannot make unsafe code safe automatically.

## Determinism and persistence

Tests should cover repeatability, save/load integrity, chunk boundaries, entity migration, and shutdown during outstanding work. Where exact deterministic ordering is not feasible, the changed behavior must be explicit and evaluated for gameplay impact.

## Safety gates

No subsystem is promoted to parallel mutation until it has:
- a written ownership/dependency model;
- unit and integration tests;
- stress tests at region/chunk boundaries;
- lifecycle and cancellation tests;
- save/load validation;
- a serialized fallback.
