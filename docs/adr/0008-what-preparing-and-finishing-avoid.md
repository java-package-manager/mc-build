# 0008. What preparing and finishing avoid

Status: accepted

Measured with the 78 Minecraft versions of a workspace. Each of these took a large part of the time, and looks as if it
could be simplified back.

- `package` reads `project.jsonc` and `project.lock` itself (`Modules`) instead of asking `jpm api`. To describe a project,
  jpm runs `resolve` for every `ext:` dependency and hashes its jars, which took 20 seconds of each build, also when
  there was nothing to finish. The price is to know jpm's rule for the name of a jar in `dist/`.
- tiny-remapper reads the code of every class on its classpath, for the names of method arguments, which mc-build does not
  map. It gets outlines: the same classes without code, made once for each library.
- Classes for newer Java versions (`META-INF/versions`) are left off that classpath: tiny-remapper goes through all
  classes again for each Java version that one library names.
- Jars that only a later step reads are written with the JDK's fastest compression. Those in the cache keep jpm's own, which
  is slower, as their bytes must be the same on every machine (ADR 0002).
- There is one Maven session for a process. The resolver asks each repository for its list of prefixes once for a session,
  and that is turned off as well, since everything can be there already. Maven Central has two addresses, which count as
  one.

A change here must leave the bytes of the jars as they are, or `project.lock` no longer matches.
