# Contributing to mc-build

mc-build is a jpm extension that provides Minecraft as a dependency. [AGENTS.md](AGENTS.md) has the same facts for AI
agents, and says where things live.

## Build, test, run

It needs jpm and a JDK 25.

```sh
jpm check     # the checks (jpm-format's formatting and lint among them), then the tests, as CI runs them
jpm format    # format the sources with jpm-format
jpm build
jpm start -- resolve neoforge-1.21.1 latest     # what jpm asks for, answered as JSON
```

The unit tests need no network. They do not make a Minecraft, so try a change on real versions too.

## Workflow and releases

- Each change that users notice comes with a changeset (`jpm changeset`); `jpm check` fails without one.
- Once merged into `main`, CI keeps a _Version_ pull request with the new version and `CHANGELOG.md`. Merging it tags the
  commit; jpm builds extensions from source, so the tag is the release.
- No stability before 1.0.
