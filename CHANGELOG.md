# mc-build

## 0.3.0

### Minor Changes

- Minecraft is prepared faster: what does not depend on each other, such as libraries, mods, patches and resources, is made at the same time.

## 0.2.0

### Minor Changes

- Mods with mixins compile: Mixin's annotation processor is off the classpath. javac no longer crashes on Fabric mods for versions such as 1.20.5. What builds use is kept in the folder jpm gives extensions to cache in, which setup-jpm keeps in CI; needs jpm 0.45.0.
