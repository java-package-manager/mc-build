# 0007. What is not used for 14 days is deleted

Status: accepted

Each change of `project.lock` can add a Minecraft version, and CI carries its cache from one run to the next, so the
cache only ever grew. The downloads and steps in between grew on each developer's machine, to several GB.

- The time a file was changed says when it was used last, since caches in CI keep it and it needs no file of its own. A
  build marks the answer (`results/*.json`) of each dependency it uses; the jars have no mark, as an answer names them.
- After `jpm build` and `mc-build prepare`, answers older than 14 days go, then every file that no answer left names.
- In `~/.jpm/mc-build-work`, each file is marked when it is used to make something, which builds rarely do. In its Maven
  repository that is the jar, and the files next to it stay or go with it.
- Commands share a lock (`in-use.lock`) while they use the folders, and deleting needs it alone. When another build is
  running, nothing is deleted; a later build does it. Older versions of mc-build do not know the lock, so a file
  that no answer names is only deleted when it is a day old.
