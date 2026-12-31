# 0003. Binary patches instead of decompiling

Status: accepted

ForgeGradle and ModDevGradle decompile Minecraft, patch the sources and compile them again, which takes minutes and
gigabytes for each version. The userdev jars of Forge and NeoForge also have the binary patches that their installers
use, for the jar that MCPConfig or NeoForm has right before it is decompiled. mc-build runs those steps up to there, and
applies the patches. Paper's dev bundles have a paperclip that does the same for its server.

The classes are those that players run. What is lost is parameter names from Parchment, and line numbers that match the
decompiled sources, which are only made on request (`MC_BUILD_SOURCES`).

- Forge's and MCPConfig's members have SRG names (`m_1234_`), each of which is unique, so they are renamed without
  looking at the classes they are in. The patches of Forge for 1.12.2 are for the obfuscated jar (`notchObf`), where names
  are not unique: there, tiny-remapper maps to SRG names first.
- Paper changes classes of libraries, such as Brigadier's, and before 1.18 its jar holds all of them. No class may be there
  twice, so a library that Paper changed becomes part of the server's jar, and one it did not change is taken out of it.
  `paper-api` stays a jar of its own, with the module name `org.bukkit` that projects with a `module-info` require.
