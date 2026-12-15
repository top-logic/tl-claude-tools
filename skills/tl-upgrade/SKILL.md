---
name: tl-upgrade
description: Move a TopLogic application to the newest engine release (e.g. 8.0.0-alpha13 to 8.0.0-rc1; alpha, beta, milestone, release candidate or final) - find the target release, record the test baseline and back up the development database, fetch the published migration guide of every release step, bump every form of the version in the POMs, run the guide's Detect searches against the application, apply what applies, write the application's own migrations for what the engine leaves behind (recovered tables in WEB-INF/autoconf/inapp-schema-N), replay the upgrade on the backed-up database of the old release, build, test, start and walk the views, and record the move. An engine defect found on the way stops the upgrade. Use for "update TL", "Update von TopLogic", "upgrade TL", "move to alpha13", "move to the release candidate", "upgrade the engine version", "bump tl.version".
allowed-tools: Bash, Read, Edit, Write, Glob, Grep, AskUserQuestion, Agent
---

# Upgrade a TopLogic application to a newer engine release

Every engine release publishes a **migration guide** beside its release notes. It is written for an agent: each step has a **Detect** search, and a step whose search finds nothing does not apply. The guide is the curated source - do not reconstruct the steps from Trac queries or from the engine's git history.

**An engine defect is not worked around.** When the target release fails where the application is right (an exception inside the engine, a migration that breaks, a feature that no longer works as documented), do not copy or overlay an engine class, pin a single engine module to an older version, or reach into the engine by reflection. Return the application to the old version (and restore the database, section 3), and report the defect to the user with what was found: release, symptom, log excerpt, the engine class involved, how to reproduce.

## 1. Versions

1. **Current version**: the `<parent>` of `pom.xml` (`tl-parent-app` / `tl-parent-core`), the `tl.version` property, or the `tl-bom` import.
2. **Target version**: the version the user names, else the **newest release of all** - "upgrade" means the latest version, whatever its stage. List the releases in version order:
   ```bash
   curl -s https://dev.top-logic.com/nexus/repository/toplogic/com/top-logic/tl-parent-app/maven-metadata.xml \
     | grep -oE '<version>[0-9]+\.[0-9]+\.[0-9]+(-(alpha|beta|M|rc)[0-9]+)?</version>' \
     | sed -E 's/<[^>]+>//g; s/-M/~m/; s/-/~/' | sort -V | sed -E 's/~m/-M/; s/~/-/' | tail -8
   ```
   The last line is the target. The metadata file is in deployment order, not in version order. The pipeline yields Maven's order for these qualifiers, `alpha` < `beta` < `M` (milestone) < `rc` < final (`8.0.0-alpha13` < `8.0.0-rc1` < `8.0.0`): `~` puts a pre-release before its final release, and `M` is lowercased so that it sorts between `beta` and `rc`. Do not narrow the pattern to the stage the application is on - a filter for `-alphaN` hides the release candidate.
   - Other qualifiers are no engine releases: upper-case names are customer builds, a build suffix (`8.0.0-alpha13.829`) marks a nightly preview without a guide. Move to a preview only when the user asks for one (an engine fix that is in no release yet). Where two versions must be compared outside the pipeline, Maven decides: `java -cp "$(dirname "$(readlink -f "$(command -v mvn)")")"/../lib/maven-artifact-*.jar org.apache.maven.artifact.versioning.ComparableVersion <v1> <v2>` (order: alpha < beta < milestone < rc < snapshot < final < sp).
   - **Only the project limits the target.** When the project itself pins a release line (its `CLAUDE.md` or README says so, a version range, a Renovate rule), the target is the newest release of that line, e.g. `grep '^7\.10\.'` on the list. A pre-release being "less stable" is no reason to stay behind when the project does not say so.
   - If the current version already is the last line, there is nothing to upgrade: tell the user, with the tail of the list.
3. **Release steps**: from the current to the target release, every release in between in the sorted list is one step (alpha12 -> alpha13 -> rc1). Each step has its own guide, and the guides are applied in order.

## 2. Guides

For each step, fetch the guide (plain `curl`, no login):

```
<release page>migration-<old>-to-<new>.md
```

The release page of a final release `X.Y.Z` is `https://dev.top-logic.com/tl/content/releases/TL_<new>/`, that of a pre-release `X.Y.Z-<qualifier>` (alpha, rc) lies below the page of its version: `https://dev.top-logic.com/tl/content/releases/preview-<X.Y.Z>/TL_<new>/`. E.g. `https://dev.top-logic.com/tl/content/releases/preview-8.0.0/TL_8.0.0-alpha13/migration-8.0.0-alpha12-to-8.0.0-alpha13.md`. Save it to the scratchpad and **read it completely** before changing anything. The release page holds the release notes of the version, a ticket of it is at `<release page><ticket>/`. If a guide is missing (HTTP 404), STOP and tell the user; do not upgrade without it.

**Developer articles of the target version.** The `tl-mcp` tools `list_docs` / `read_doc` index the workspace's classpath, i.e. the old engine version until the build after the bump and a restart of the MCP server (`/mcp`). An article the guide links (`doc:<name>`, e.g. upgrade notes or the article of a moved module) is read from the target jars instead, once the build after the bump has resolved them: `unzip -l <jar> 'META-INF/tl-docs/*'` lists the articles, `unzip -p <jar> META-INF/tl-docs/<name>.md` prints one; the jars lie in the local Maven repository under `com/top-logic/<artifact>/<version>/` (e.g. `tl-core`).

## 3. Before the bump

1. **Test baseline.** If it is not known which tests pass on the old version, run them once now (`mvn install -DskipTests=false`, keep the output). A test that already fails there is reported as pre-existing; it is neither hidden nor "fixed" by weakening it.
2. **Back up the development database.** The data migrations run on the first start on the target version and cannot be undone; the engine does not migrate a database back. Stop the application (`tl-app` skill), then copy the database of the old release out of `tmp/`:
   ```bash
   mkdir -p <backup> && cp -a <app>/tmp/h2.mv.db <app>/tmp/app-data <backup>/
   ```
   A development start keeps the H2 database in `<app>/tmp/h2.mv.db` (alias `%H2_SCHEMA%`, environment variable `h2_name`) and the stored documents and search index that belong to it in `<app>/tmp/app-data/` (`tl_storage_path`). An application configured for another database or location is backed up from there, with that database's own dump tool where it is no file. **Restore**: stop the application, delete `tmp/h2.mv.db` and `tmp/app-data/`, copy both back from `<backup>`.

## 4. Detect and apply

1. **Set the version** (section "Version bump" of the guide) **in the form the POM has**: an application on the `tl-parent-app` / `tl-parent-core` parent stays on it. Bump every place the version occurs - the parent version, the `tl.version` property, a literal version of a `tl-bom` import together with the `tl-maven-plugin` - then search all POMs for the old version string (`grep -rn --include=pom.xml '<old>' .`, outside `target/`): no hit may remain.
2. Run **every** Detect line of the guide in one batch, restricted to the application's sources: `src`, `pom.xml` and deployment folders - never `target/`, a workspace `.m2/` or `node_modules/`.
3. For each hit decide: the step applies, or the hit is a false positive (a word that only looks like the pattern). Apply the steps that apply, exactly as the guide says. Comments describe the result, not the migration ("the pages sit in the application section", not "moved from the separator").
4. A step that needs a decision (keep or switch an AI model, grant a right or run without security, keep data the migration would delete): ask the user, do not guess.
5. A step that **deletes data or changes access rights** on start is reported to the user before the application is started against a production database.

## 5. What the engine leaves behind

The guides cover what an application must change. Two things show up only at the first start:

- **Recovered tables.** When a release moves a model module out of a module the application includes (e.g. the cookie pools of `tl-ai-core` into the optional `tl-ai-browser` in alpha13), `DynamicModelService` drops the no longer declared model module, but `MigrationService` keeps its table alive: the log says `Recovering configurations for lost tables: <Table>`, and new untracked files `WEB-INF/autoconf/inapp-schema-N.config.xml` / `.meta.xml` appear. Do not commit them. Either add the module that now holds the type (if the application uses it), or write a migration of the application's own that removes table, type and module - the engine article of the moved module describes it (for the cookie pools `doc:ai/browser#removing-the-module-again`):
  ```xml
  <pre-processors>
  	<processor class="com.top_logic.knowledge.service.migration.DeleteTableProcessor">
  		<tables><table object_name="CookiePool"/></tables>
  	</processor>
  	<delete-class name="tl.ai.cookiepool:CookiePool"/>
  	<delete-module name="tl.ai.cookiepool" fail-on-existing-types="true"/>
  </pre-processors>
  ```
  Dropping only the table is not enough: on a database of the old release the type is still in the model when the migration runs, and the start logs `UnknownTypeException ... Storage table ... does not exist`.
- **Dependencies of a new migration.** An application migration (`WEB-INF/kbase/migration/<app-module>/<Name>.migration.xml`) depends on its predecessor in the application's chain and on the **newest version of every migration module** the database knows - read them from the start log of the upgraded application (`Updated version of '<module>' to '<version>'`, and `Current data version: …` for the modules that did not change). Keep every module the previous application migration listed, even one the application no longer pulls in visibly (e.g. `tl-bpe`): a missing one stops the start with `Lost module dependency … Missing module dependencies: [...]`.

## 6. Verify

1. `mvn clean install` (clean: incremental compilation hides a class the new release removed), then the tests (`-DskipTests=false`). `BUILD SUCCESS` and the `[ERROR]` lines are the verdict; compare the failures with the baseline.
2. Start with the `tl-app` skill and read the log: no `ERROR`, no configuration errors, no `Lost module dependency`, no `Recovering configurations for lost tables` after the application's own migration exists, and no new untracked file under `WEB-INF/autoconf/`.
3. **Replay the production path.** The development database already went through the upgrade while you worked on it, so it no longer shows what a database of the old release does. Restore the backup of section 3 and start the final build on it: the log must show the engine migrations and the application's own ones without an error; start a second time to see that nothing is recovered. Without a backup, create a database of the old release: a git worktree at the last commit of the old release, built and started once with `tl-app` (its own `tmp/` and port), stopped, then the upgraded commit checked out in the same worktree, built and started twice as above; remove the worktree afterwards. The worktree shares the workspace `.m2` with the main tree: build one tree at a time, and `mvn install` the main tree again afterwards.
4. Walk every view of the application in the browser as an ordinary account and as an administrator (delegate the walk to a sub-agent with a self-contained brief: URL, accounts, views, what each shows, no destructive commands). Check the console for errors.

## 7. Record and report

- Record the move where the project keeps its design record (version, guide URL, the steps that applied, the application's own migrations and how they were replayed), and update version mentions in the README and in project skills.
- Commit the version bump with the guide's changes; the application's own migration may be a commit of its own.
- Report to the user: the target version, each applied step with its ticket number, the steps that found nothing (one line), the decisions taken or still open, the tests that failed before the upgrade already, where the database backup lies, what the first start on production will do (engine migrations that delete or rewrite data), and how it was verified.
