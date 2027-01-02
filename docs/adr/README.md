# Architecture decision records

Why mc-build's code is the way it is, where that is not obvious from the code. The sources have no comments (see
[0001](0001-decisions-live-in-adrs.md)).

| ADR                                                    | Decision                                                   |
| ------------------------------------------------------ | ---------------------------------------------------------- |
| [0001](0001-decisions-live-in-adrs.md)                 | Decisions live in ADRs, not in code comments               |
| [0002](0002-one-dependency-per-minecraft-version.md)   | One dependency per Minecraft version, with exact libraries |
| [0003](0003-binary-patches.md)                         | Binary patches instead of decompiling                      |
| [0004](0004-the-bundle-is-finished-after-the-build.md) | The bundle is finished after the build                     |
| [0005](0005-what-builds-use-is-kept-apart.md)          | What builds use is kept apart from what it is made from    |
| [0006](0006-one-version-is-made-in-parallel.md)        | One version is made in parallel                            |
| [0007](0007-what-is-not-used-is-deleted.md)            | What is not used for 14 days is deleted                    |
| [0008](0008-what-preparing-and-finishing-avoid.md)     | What preparing and finishing avoid                         |
