# 0005. What builds use is kept apart from what it is made from

Status: accepted

Making one Minecraft leaves several times more files than a build then uses: the original jars, Mojang's mappings, the
platforms' toolchains and every step in between. CI has to cache what builds use, and GitHub keeps 10 GB for a
repository.

- The folder jpm gives the extension to cache in (`JPM_EXTENSION_CACHE`), which CI keeps, holds only what builds use, and
  `~/.jpm/mc-build-work` the rest. Libraries are copied to the former from the local Maven repository, which is in the
  latter, so they are on the disk twice until that is deleted.
- The names that a finished mod is remapped with are written to `production` when a dependency is made. They come from
  the mappings and the original jars, which CI would otherwise download again.
- Paths in `results` are relative, as the folder can be somewhere else where a cache is restored.
- With that folder and a `project.lock`, a build works offline.
