# 0002. One dependency per Minecraft version, with exact libraries

Status: accepted

A workspace has one version of each package, and an `ext:` dependency cannot be split per module. Mods are built for many
Minecraft versions in one workspace, so the Minecraft version is part of the name (`fabric-1.21.11`), not of the version.

jpm lets an extension answer with Maven `dependencies` next to its jars. Those join the workspace's graph, where the
highest version wins: a module for 1.16.5 would compile against the Guava of 26.4. So mc-build resolves the libraries
itself, with Maven's own resolver, and answers with all of them as `jars`.

What else changes the result (Fabric API, other mods, names, repositories) are words in the version, since jpm passes
nothing else. The answer's version is exact, with the builds of every `-SNAPSHOT`, and asks for the same again: that is
what `project.lock` keeps and passes from then on.

jpm records the checksum of the jars and fails when they differ. So jars are written with fixed times and a fixed order,
and the libraries are those for Linux on every machine.
