# AGENTS.md — ArcBuilder

Standalone Kotlin/Paper plugin for survival-friendly Builder Tools and construction books.

- Read `ARCHITECTURE.md` before changing commands, selections, plans, persistence,
  or runtime ownership.

- Use Java 25 and Kotlin 2.3.0. Compile against the Paper 1.21.11 API.
  [CI](.github/workflows/ci.yml) runs the tests with the Paper 26.3 profile.
  Keep all arc-core modules at `core_version` in [the consumer manifest](arc-core-consumer.toml).
- Builder gameplay and Bukkit adapters live here; shared lifecycle, locale, SQL, one-time-use, player-state, logging, and scheduling use arc-core.
- Never require WorldGuard. Lands is optional and wilderness/global land is buildable; inside a Land, use Lands' real build permission.
- Skip unsafe containers, Bedrock, ItemsAdder custom blocks and tile entities, and summarize the skipped blocks once. Ordinary falling blocks are safe.
- All previews are player-only native BlockDisplay scenes with explicit cleanup. Selection, clipboard, and operation bounds use distinct stable colors.
- Copy stores the player's anchor relative to the selected cuboid. Paste follows the selector cursor (including Shift targeting), uses that cell as its origin, and applies rotation around it. A fresh click locks the displayed placement before the existing explicit confirmation.
- Player-facing text belongs in `modules/builder-tools.yml`; GUI item text is non-italic.
  Keep compact domain terms and summary metrics visually short, but explain
  every potentially unfamiliar term or value with localized MiniMessage hover
  text (for example cost, return, included materials, copy price, state, and
  offsets).
  Hover help supplements visible critical information; it never hides a
  required action, warning, price, or destructive consequence.
- For the fast developer lane run `./gradlew shadowJar`. Run a focused unit test
  with `./gradlew test --tests '<fully-qualified-test-pattern>' shadowJar` when
  the change needs it. The arc-core consumer verifier is opt-in; full
  `clean check shadowJar`, Docker, and the MySQL integration suite belong to CI
  or an explicitly requested validation run.
