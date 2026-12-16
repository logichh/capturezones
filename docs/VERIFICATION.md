# CaptureZones 1.3.0 verification

Tests run in December 2026 on the build `capturezones-1.3.0.jar`. They were run on disposable local servers, not on a live server.

## Unit tests

`mvn clean package` runs 33 tests; all pass.

| Suite | Tests |
|---|---|
| BattleRulesTest | 16 |
| ActiveConquestMatchTest | 5 |
| CommandRewardBatchPlannerTest | 4 |
| ActiveConquestMatchesTest | 3 |
| BundledResourcesTest | 3 |
| ConquestStatePersistenceTest | 2 |

## Server tests

| Area | Server | Result |
|---|---|---|
| Start and stop without optional plugins | Paper 26.3 | Clean start and shutdown. Console commands answered. `validate` reported the missing economy provider. |
| Territory control | Paper 26.3 | A three-point territory gave control when all three were held and returned to neutral when one changed hands. |
| CHANGES repair | Paper 26.3 | A damaged block was restored. |
| SNAPSHOT repair (WorldEdit) | Paper 26.3 | A chest was restored with all 11 emeralds. |
| Large repairs | Paper 26.3 | 10,000 and 100,000 blocks restored with zero mismatches. The 100,000-block restore took about 11 seconds at 500 blocks per tick. |
| Repair across restart | Paper 26.3 | A pending repair resumed and completed after a server restart. |
| KOTH `CONTINUE` | Paper 1.21.11 | With two automated players, the original holder's timer kept advancing while contested. |
| Migration | Paper 26.3 | Customised settings were kept. Both backup files matched the originals byte for byte. |
| Shop with a failing economy | Paper 26.3 | With deposits rejected, the player kept all four diamonds. A renamed diamond stack was not accepted. |

Territory and repair checks used a small test plugin to fire capture events instead of live players.

## Build coverage

GitHub Actions compiles against Paper 1.21, 1.21.11, 26.1, 26.2, 26.3 and 26.4.

## Release limits

- **Paper 26.4** compiles against an alpha build only. It has not been started in a server test.
- **Paper 1.21 through 26.2** are covered by compilation. Only 1.21.11 and 26.3 were started.
- **Purpur and Leaf** were not tested directly.
- **Towny, Vault economies, map plugins, WorldGuard and MythicMobs** were not run in these tests. Team KOTH with real Towny towns and nations is untested.
- **Repair speed** depends on the machine and the `blocks-per-tick` and `rollback.tick-budget-ms` settings. The 11-second figure is one local measurement.
- **Crash recovery** was tested with a clean restart, not a forced kill mid-write. The locking path for corrupt data is covered by code review only.
