# Repository Guidelines

## Git / Fork Workflow

This repository is a personal fork of `https://github.com/nuitsjp/muse-gadget-android`. It exists for `harupong/echo-muse`, which consumes it from JitPack.

### Remotes
- `upstream`: `https://github.com/nuitsjp/muse-gadget-android.git` (read-only; never push to `upstream`, and do not open PRs against it)
- `origin`: `https://github.com/harupong/muse-gadget-android.git`

### Branches
- `main`: Exact mirror of `upstream/main`. Never commit fork-specific changes to `main`; update it only via fast-forward from `upstream/main`.
- `fork`: Primary branch for fork-specific changes. Perform fork development on `fork` (or topic branches based on `fork`).

### Commit Hygiene
- Keep `fork` history organized into logical, feature-level commits so rebasing onto `upstream/main` stays clean.
- When developing on a topic branch, squash work-in-progress commits into logical units before integrating into `fork`.
- For small fixes or adjustments to an existing fork commit, prefer `git commit --fixup <commit>` (with `rebase.autoSquash = true`) or amending/squashing into the target commit rather than accumulating scattered fix commits.
- Review `git log --oneline main..fork` and tidy up fragmented commits when finishing a feature or before syncing with `upstream`.

### Syncing with `upstream`
- Never alter `upstream`'s commit history and do not merge `upstream/main` into `fork`.
- Always update `main` to `upstream/main` and rebase `fork` on top of `upstream/main`:

```bash
git fetch upstream
git branch -f main upstream/main
git rebase upstream/main fork
git push origin main
git push --force-with-lease origin fork
```

### Releasing
- Run `./gradlew test` before tagging.
- Tag commits on `fork` as `<upstream version>-fork.<n>` (e.g. `v0.1.0-fork.1`) and push only that tag to `origin`.
- JitPack builds the tag as `com.github.harupong.muse-gadget-android:<module>:<tag>`. The Gradle `group` must stay `com.github.harupong.muse-gadget-android`, because `media-rtc` refers to `core` by it.
- Never move or reuse a published tag, as JitPack and Gradle cache it. Publish the next number instead.
