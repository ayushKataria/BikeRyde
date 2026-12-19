# BikeRyde

Android ride tracker, a hobby app with one developer. See `README.md` for the structure and build commands.

## Versions and changelog

Pushing a new `versionName` to `main` publishes a release, and installed apps offer it as an update.

- Every change to the app adds an entry to `CHANGELOG.md` and bumps `versionName` in
  `app/build.gradle.kts` (`versionCode` follows from it).
- New features bump the middle number (0.2.0 to 0.3.0). Fixes and small tweaks bump the last (0.2.0
  to 0.2.1). Neither number may go above 99.
- If the current version isn't released yet (no `v<version>` tag on the remote), add to its section
  instead, and raise the version only if the change calls for a bigger bump.
- Changes that don't affect the app (docs, the workflow, tests) get no entry and no bump.
- Never go to 1.0.0 unless the user says so.
- Write entries in plain language for someone using the app, as `- ` bullets under `## <version>`,
  newest version first. They become the release notes and the text of the in-app update dialog,
  which shows them as plain text, so avoid other Markdown.

## Git

- Work directly on `main`, without feature branches or pull requests.
- The user commits. Only commit or push when asked.
