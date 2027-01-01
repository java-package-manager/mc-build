# 0006. One version is made in parallel

Status: accepted

jpm asks for `ext:` dependencies one by one, so several versions are only made at the same time by `mc-build prepare`.
What `jpm build` can gain has to come from within one version, most of whose parts do not need each other.

- Each platform starts its parts together (`Parallel`): the libraries, the game, the mods, the resources and the names
  to finish mods with. A part waits for the ones it needs, and the steps of MCPConfig and NeoForm for the steps whose
  outputs they name.
- Results are collected in a fixed order, never in the order they finish in: `project.lock` has the checksum of the jars
  together.
- Two parts may need the same file. `Store` makes it once, and the other one waits for it.
- A part that holds a whole Minecraft in memory needs about 1 GB, so no more of them run at once than the heap has
  gigabytes, over all versions that `prepare` makes. What such a part needs is made before it takes its turn, as it would
  otherwise wait for something that waits for it.
- When a part fails, the others are waited for before the failure is reported, so that none of them still writes files.
  What can be known to be missing is checked before anything starts.
