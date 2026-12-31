# 0004. The bundle is finished after the build

Status: accepted

Several platforms run Minecraft with other names than Mojang's, and some need manifest attributes, which jpm has no
setting for. Both are done to the jar in `dist/` after `jpm build` (`"after"` in the `"extension"` block), not in a hook:
hooks of modules keep jpm from building them at the same time.

- Only `<name>-<version>-bundle.jar` is changed. The plain jar is an input of other modules and of the bundle itself; jpm
  would build both again if it changed. A bundle is left alone by jpm until its inputs change.
- The manifest attributes are also the mark that a bundle is finished, so that it is not remapped twice.
- Mixins are remapped in their annotations (tiny-remapper's `MixinExtension`), without refmaps. Mixin's annotation processor,
  which makes refmaps, is taken off the classpath: jpm would run it, and it fails without a mapping file.
