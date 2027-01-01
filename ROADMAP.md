# Roadmap

What is still to come for mc-build. An item is removed in the commit that finishes it.

- [ ] Delete what has not been used for 14 days. Each build marks the Minecraft versions it uses; afterwards the ones
      that are too old go, and then the libraries, resources and names that no version left needs. This covers the
      extension's cache folder, which otherwise grows in CI with every change of `project.lock`, and
      `~/.jpm/mc-build-work`.
- [ ] show preparation progress
- [ ] benchmark prep and build times on ../faststats-java and find and fix any hotspots in RAM and CPU time and unnecessary outbounds connections
