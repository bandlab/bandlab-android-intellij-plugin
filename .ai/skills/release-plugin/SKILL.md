---
name: release-plugin
description: Release a new version of this IntelliJ plugin - bump pluginVersion, date the changelog, push the release commit to main and create the GitHub release, which publishes to Maven Central. Use only when the user asks to release, ship or publish the plugin, or to cut a new version.
argument-hint: "[major|minor|patch]"
---

# Release the plugin

Creating the GitHub release triggers `.github/workflows/publishing.yml`, which publishes to Maven Central. A published
version can't be changed or removed, so stop and tell the user if any step doesn't go as described.

## 1. Check the starting point

```bash
git switch main && git pull --ff-only --tags origin main
git status --porcelain
git log origin/main..HEAD --oneline
grep '^pluginVersion' gradle.properties
awk '/^## Unreleased/{f=1;next} /^## \[/{exit} f' CHANGELOG.md
gh run list --workflow build.yml --commit "$(git rev-parse HEAD)" --json status,conclusion,url
```

Stop and ask the user how to proceed if:

- the working tree is dirty, or there are unpushed commits. Don't stash or discard them.
- the `Unreleased` section is empty. Show the commits since the last tag and offer to draft entries from the
  user-facing ones.
- the Build run on HEAD failed, is still running, or is missing.

Also list the commits since the last tag (`git log v<current>..HEAD --oneline`) and point out any user-facing change that
has no changelog entry.

## 2. Ask for the bump

Skip the question if the user already said major, minor or patch. Otherwise show the `Unreleased` entries, then ask,
with the resulting version in each option (from 2.8.1: major 3.0.0, minor 2.9.0, patch 2.8.2).

Put your recommendation first. Past releases used minor when there was an `### Added` entry or a notable behavior change,
and patch for fixes and small changes.

The answer is the go-ahead for the rest of the release; don't ask again before pushing.

## 3. Edit the two files

- `gradle.properties`: set `pluginVersion = <version>`.
- `CHANGELOG.md`: keep an empty `## Unreleased` at the top and put the dated heading below it. Use today's local date
  (`date +%F`) and leave the entries as they are.

```markdown
## Unreleased

## [2.8.1] - 2026-10-29
### Changed
- ...
```

Edit by hand rather than with `./gradlew patchChangelog`, which can reformat the rest of the file.

## 4. Commit and push

Check that `git diff` shows only those two changes and that tag `v<version>` doesn't exist yet. Then:

```bash
git commit -m "Prepare for <version> release" -- gradle.properties CHANGELOG.md
git push origin main
```

The message is the whole commit message: no body and no PR.

`main` requires a PR and passing checks, so this push only works for someone who can bypass the rulesets. GitHub prints
"Bypassed rule violations" when it does. If the push is rejected:

- for a rule violation: stop. The user needs bypass rights, or has to land the commit through a PR.
- because `main` moved: the release would now include commits nobody reviewed for it. Tell the user what landed before
  rebasing. Never force-push.

## 5. Create the GitHub release

```bash
gh release create v<version> \
  --repo bandlab/bandlab-android-intellij-plugin \
  --target "$(git rev-parse HEAD)" \
  --title v<version> \
  --generate-notes \
  --notes-start-tag v<previous version>
```

This also creates the tag, so don't create or push one yourself. Always use the `v` prefix; the few older tags without it
were mistakes. Don't make it a draft or a prerelease, because the publish workflow only runs on `released`.

## 6. Report

```bash
gh run list --workflow publishing.yml --event release --limit 1 --json displayTitle,status,url
```

Give the user the release URL and the Publish run URL. Say that publishing is still running: the Maven Central upload
takes about 4 minutes, then the plugin index update can wait up to an hour for the zip to appear there. Don't say the
version is published until the run succeeds.

If the Publish run fails, read its log and tell the user the cause. Don't delete the release or tag, or bump again. Once
the cause is fixed, and with the user's OK, retry from the tag:

```bash
gh workflow run publishing.yml --ref v<version> -f version=<version>
```

Add `-f publish-maven-central=false` if the version already reached Maven Central and only the index update failed.
