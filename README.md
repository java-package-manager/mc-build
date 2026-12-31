# mc-build

Minecraft on the classpath of [jpm](https://github.com/java-package-manager/jpm) projects, patched and mapped, for
**Paper** (Folia, Purpur), **Fabric**, **NeoForge** and **Forge**: what paperweight-userdev, Loom, ModDevGradle and
ForgeGradle do for Gradle.

```sh
jpm add -g github:java-package-manager/mc-build     # once per machine, and in CI
```

```jsonc
// project.jsonc
{
  "name": "my-mod",
  "version": "1.0.0",
  "java": 25,
  "target": 21,
  "package": "bundle",
  "dev": {
    "ext:mc-build/fabric-1.21.11": "0.20.1 fabric-api@0.141.4+1.21.11"
  },
  "extensions": { "github:java-package-manager/mc-build": "^0.1.0" }
}
```

`jpm build` downloads Minecraft from Mojang and the loader from its own repository, patches and maps it on your machine
(half a minute to a minute and a half the first time, kept in `~/.jpm`), compiles against it, and writes a jar
for the server or the launcher to `dist/my-mod-1.0.0-bundle.jar`.

It is needed twice: jpm asks only extensions that are installed with `-g` for `ext:` dependencies, and runs the step
that finishes the jar only for projects that name mc-build in `"extensions"`.

## Dependencies

The key says the platform and the Minecraft version, the value the version of the platform:

| Key                                | Version                                        | What is on the classpath                                           |
| ---------------------------------- | ---------------------------------------------- | ------------------------------------------------------------------ |
| `ext:mc-build/paper-1.21.11`       | of the dev bundle, a build number, or `latest` | Paper's server, its API and libraries                              |
| `ext:mc-build/folia-…`, `purpur-…` | the same                                       | the same for Folia and Purpur                                      |
| `ext:mc-build/fabric-1.21.11`      | of the loader, such as `0.20.1`                | Minecraft (client and server), Fabric's loader, and the mods named |
| `ext:mc-build/neoforge-1.21.1`     | such as `21.1.234`                             | Minecraft with NeoForge                                            |
| `ext:mc-build/forge-1.20.1`        | such as `47.4.0`                               | Minecraft with Forge                                               |
| `ext:mc-build/minecraft-1.21.11`   | `1.21.11`                                      | Minecraft alone                                                    |

`latest` (or `*`) takes the newest version; `project.lock` keeps the exact one with its checksum. Minecraft has the
names Mojang gives it, on every platform. Use a `dev` dependency, as the platform is there at run time.

More words after the version add to it:

| Word                         |                                                                                            |
| ---------------------------- | ------------------------------------------------------------------------------------------ |
| `fabric-api@0.141.4+1.21.11` | Fabric API, for `fabric-…` (`fabric-api@latest` works too)                                 |
| `group:artifact@version`     | Another mod, remapped to the names you compile with. Fabric mods bring what they depend on |
| `https://maven.example.org/` | A Maven repository to find those in                                                        |
| `yarn@1.21.11+build.6`       | Yarn's names instead of Mojang's, for `fabric-…` and `minecraft-…`                         |
| `mcp_snapshot@20171003-1.12` | MCP's names, for `forge-…`                                                                 |

Mojang publishes its names since 1.14.4. Before that, Fabric needs `yarn@…` and Forge `mcp_snapshot@…` (or
`mcp_stable@…`).

Each Minecraft version is a dependency of its own, so the modules of a workspace can each use another one. When a project
has many, `jpm x mc-build prepare` makes several at the same time; jpm itself makes them one by one.

## Versions

| Platform | Minecraft                                                           |
| -------- | ------------------------------------------------------------------- |
| Fabric   | 1.14 and later (`yarn@...` for 1.14 to 1.14.3)                      |
| Forge    | 1.12.2, 1.13.2, 1.14.2 and later (`mcp_snapshot@...` before 1.14.4) |
| NeoForge | 1.20.1 and later                                                    |
| Paper    | 1.17.1 and later, where there is a dev bundle                       |

## The jar

Some platforms run Minecraft with other names than Mojang's. After `jpm build`, mc-build remaps the bundle for them, with
its mixins, and sets the manifest attributes that the platform looks for:

| Platform                             | Names at run time | Manifest                                            |
| ------------------------------------ | ----------------- | --------------------------------------------------- |
| Fabric before 26.1                   | intermediary      | `Fabric-Mapping-Namespace`                          |
| Forge before 1.20.6, NeoForge 1.20.1 | SRG               | `MixinConfigs`, from the `*.mixins.json` in the jar |
| Forge since 1.20.6                   | Mojang's          | `MixinConfigs`                                      |
| Paper before 1.20.5                  | Spigot's          | `paperweight-mappings-namespace`                    |
| Paper since 1.20.5                   | Mojang's          | `paperweight-mappings-namespace`                    |
| NeoForge, Fabric since 26.1          | Mojang's          |                                                     |

It works on the bundle (`"package": "bundle"`, `dist/<name>-<version>-bundle.jar`), which also holds your `runtime`
dependencies. The plain jar next to it keeps Mojang's names, for modules that compile against it.

## Sources

`MC_BUILD_SOURCES=1 jpm build` also decompiles the game with Vineflower, which takes minutes, so that IDEs show it. It
stays with the version from then on.

## Caching

Every Minecraft is made once per machine, for all projects.

| Folder                 | Holds                                                                                           | Size                                           |
| ---------------------- | ----------------------------------------------------------------------------------------------- | ---------------------------------------------- |
| `~/.jpm/mc-build`      | what builds use: the patched and mapped jars, their libraries and the names to finish mods with | about 35 MB for each version                   |
| `~/.jpm/mc-build-work` | downloads and steps in between                                                                  | several times that; can be deleted at any time |

In CI, cache the first one. With it and a `project.lock`, a build neither downloads nor patches Minecraft:

```yaml
- uses: java-package-manager/setup-jpm@v1
- uses: actions/cache@v6
  with:
    path: ~/.jpm/mc-build
    key: mc-build-${{ runner.os }}-${{ hashFiles('**/project.lock') }}
    restore-keys: mc-build-${{ runner.os }}-
```

## Limits

- A project's own access transformers and access wideners are not applied to the classes it compiles against: jpm does
  not tell an extension which project asks. They work at run time as usual, and those of the mods you depend on are
  applied.
- There are no run configurations: mc-build does not start the game.
- Mods inside other mods (`META-INF/jars`) are only on the classpath when their POM names them.
- Plugins for Paper before 1.17.1, which has no dev bundles, compile against `paper-api` alone.
- `jpm update --latest` replaces the whole version, with the words after it. Without `--latest` they stay.
- A new version of mc-build may write the same classes differently. jpm then reports a checksum that does not match
  `project.lock`; `jpm update` accepts it.
- Natives are left out, and libraries are those for Linux on every machine, so that `project.lock` is the same on all.

By building against Minecraft you accept [Mojang's EULA](https://aka.ms/MinecraftEULA). mc-build never uploads or bundles
Minecraft's classes; do not publish what it puts into `~/.jpm/mc-build` and `~/.jpm/mc-build-work`.
