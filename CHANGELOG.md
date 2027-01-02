# Changelog

All notable changes to `plantuml-gradle` are documented in this file.

The format is based on [Keep a Changelog 1.1.0](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Changed

- Re-pinned workspace catalogue to 0.0.281 and conventions workspace plugin to 0.0.62; locks refreshed.
- CNV-20.7 — replaced the local `PlantumlPluginPublicationTest` guard copy with the convention `verifyPublishedPin` guard (configured from the published workspace catalogue), and removed `PlantumlCucumberShardCoverageTest` in favour of the convention `verifyShardCoverage` guard (constant-backed features/tag filters, tag-split A1/A2, scenario tag-split coverage, build/CI task wiring); `verifyNoGuardDuplication` durably enabled.
- Source substitution `includeBuild` is declared inside `pluginManagement` so the settings plugin and convention plugins resolve from the source tree instead of the published `0.0.61` jar.
- Durable activation of `verifyWorkspaceBomPin` and `verifyCentralPortalCentralized` guards.
- Adoption of the `education.cccp.build.components.plugin` convention facade
  (CNV-27 rollout): `gradle-plugin`, `publishing`, `quality`, `lint`, `kover`
  and `hygiene` are composed through a single plugin id.

### Added

- Adoption of the `education.cccp.build.hygiene` convention (CNV-HYG-3 rollout):
  `verifyActionsPinned` scans the repository `.github/` tree (active workflows
  and composite actions), `verifyChangelogEntry` validates this root
  `CHANGELOG.md`, and `verifyEvals` stays a zero-fixture no-op; all three are
  wired to `check`. The convention is consumed from the `conventions-gradle`
  source tree via a conditional `includeBuild` with no release or version bump.
- GitHub Actions pinned by full commit SHA across the active workflows and the
  composite actions.

### Validation

- Local gates: `compileKotlin compileTestKotlin ktlintCheck validatePlugins --offline`
  and `verifyActionsPinned verifyChangelogEntry verifyEvals --offline` green.
- CI proof: manual `test.yml` run documented in the session report.
