---
name: migrating-to-tl-object-security
description: Use when a TopLogic application with legacy security (AccessManager role rules, security.xml role profiles, layout securityObject) must get a working SecurityConfigurationService / model-based object security configuration - e.g. after upgrading to TopLogic 8, when non-admin users suddenly see empty lists or get permission errors, or before exposing a REST API or AI agent in the user's permission context. Guides the developer step by step - legacy analysis, master data concept, per-role configuration with decisions, test setup, browser and API tests.
---

# Migrating a TopLogic app to object-based security

Legacy TopLogic security protects **views and command groups**: profile × role on the view's
security object. Model-based object security (`SecurityConfigurationService`) protects **objects
and attributes** wherever they are accessed: TL Script, the API, agents, React views.

**Core principle:** an object grant `operation=X roles=R` on type T only takes effect if the user
**holds R on that very object** (via the legacy role rules or role parents), or if T delegates to an
access parent that does. Grants are derived from **role paths**, never copied from profiles.

**Your job:** guide the developer through the migration step by step. Analyse the existing
configuration yourself (read the files, read engine code with the tl-mcp tools), propose concepts
and configurations, and ask the developer whenever a decision is business knowledge (internal vs.
external roles, what a role really needs, what is sensitive). Keep the goal in view: **every role
works as before in the UI, gets what it needs and nothing it doesn't**, also via API and agents.

## Files of this skill

| File | Read when |
|---|---|
| `legacy-concept.md` | Step 2, before analysing the app (roles, profiles, security objects, groups, call chain) |
| `engine-reference.md` | **Before planning** (required), and whenever a check behaves unexpectedly. Engine facts with the version they were verified on |
| `patterns.md` | Steps 5–7: master data, root strategy, choosing the role source, helper roles, privileged functions, referenced objects, working state vs. released state, historic views, performance, scoped agent tools |
| `pitfalls.md` | When something works as root but not as the test user; before reviews |
| `templates/` | Step 0: copy into the project's docs folder (and the memory template into the project memory) |
| `assets/` | Step 4: test accounts, setup task with role verification, REST security probe |

**Engine articles first.** Since 8.0.0-alpha13 the engine ships its own articles (tl-mcp `read_doc`):
`access-configuration` (grants, operations, access parents incl. `any-of`/`referer`/`self`, role sources, history,
coverage check), `access-historic-spec`, `access-discover-spec`, `access-privileged-scripts`, `access-checks`,
`access-layouts` (security object, security master, tab overlays), and for agents `ai/security/*`. They are
authoritative for the engine version on the classpath; this skill adds the migration method and the experience
of a real migration. **Version notes:** facts here were verified on 8.0.0-alpha11 up to 8.0.0-alpha13.836 and are
marked where they changed. On another version, check `list_docs` and re-verify the facts you rely on.

## Facts that break naive plans

- **Always on, deny by default.** No activation switch. Every TL Script run by classic layouts
  (model builders, options, defaults, executability) is already secured: non-admin lists are filtered,
  `get` returns empty values. **Root and `admin=true` accounts bypass everything**, so testing as root
  proves nothing.
- **The legacy role rules are the role source of the new layer.** Profiles (view access) and object
  grants (object access) are independent dimensions; both stay. You can't "remove legacy later".
- **Discover** (existence + label, select options) is derived from all grants on the type. Read is
  needed for table selects, form/column values, `get`.
- **Access parent ≠ role parent.** An access parent delegates the whole decision. A role parent only
  passes roles on; the child type's own grants still apply. **Composition parts:** up to 8.0.0-alpha13.835
  a part without a role source delegated to its container by default (an own role rule disabled it);
  **since .836 (#30641) there is no implicit default**: every part following its container needs
  `<access-parent><container/></access-parent>` (on the type or a common generalization), otherwise
  coverage reports "no role source" and only root gets in. Role rules never switch it on or off any more.
- **Every role rule costs at write time.** Role rules and inheritance rules are materialized and updated
  incrementally on each commit. A rule path the engine cannot navigate backwards (e.g. a script step with
  `container()`) is rebuilt **completely** on every relevant change, together with every inheritance rule using its
  role as source. Few, invertible, short rules keep commits and the startup rebuild fast (`patterns.md`
  §Performance).
- **Create is checked on the container** (`new(type, context: X)`, the composition parent for copies
  and forms); top-level objects without context on the **security root**.
- Constraints, derived attributes and labels run **unsecured**; options, defaults, executability and
  commands secured. For "must see more than the user" use `<privileged-script>`.
- **The classic UI is no measure** of object access (classic tables show references without checks).
  Test the API view with the REST probe.

## Working agreement (settle in step 0, record in the project memory)

- Conversation language; decisions **one at a time** as D1, D2, … with the facts checked in the code
  and **one recommendation**; the developer decides. A batch of open points overwhelms.
- Test points get **fixed IDs** (T1-01, …); every check deferred to testing gets an ID, decisions
  reference them.
- Commit after each step (ticket prefix); **push only when asked**.
- The app: who starts/restarts it (often the developer, in the IDE); never start a second instance on
  the same H2 DB; autoconf and layout changes need a restart, say so explicitly. Stop it regularly
  (the admin stop URL or the IDE), a hard kill leaves locks in the database copy (`pitfalls.md`).
- Principle (agree on it): **secure what is necessary, allow what is possible**: a superset of what a
  role needs is fine as long as there is no write gap and no access across tenant/supplier boundaries.
  Accepted supersets are documented.
- Functional bugs found on the way go to `follow-up-topics.md`, not into the migration.
- **The role documentation is a deliverable, not an afterthought:** `roles.md` (from `templates/roles.md`) describes
  per role how it is obtained, on which objects it lands, which UI it opens and which object rights follow. Update it
  with every decision that changes a role, so the documented state never lags behind the configuration.
- Keep the project memory (from `templates/project-memory-summary.md`) and the resume point up to date
  after every step, so the next session continues seamlessly.

## The guided workflow

Each step: what you do, what you ask, what is delivered, how it is checked. Don't skip the checks.

### Step 0: kick-off
- Ask: ticket and branch, TL version, which roles exist and which matter, is an API/agent planned
  (read only or write?), who tests (developer in the browser, you via the probe), **are there frozen
  states (releases, baselines, versions) that some roles may read but not the working state**.
- Create the docs folder (e.g. `docs/object-security/`) from `templates/` (`README.md`, `plan.md`,
  `decisions.md`, `test-checklist.md`, `follow-up-topics.md`, `gaps-and-edge-cases.md`,
  `legacy-analysis.md`, `model-map.md`, `roles.md`, `perf.md`) and the project memory from the memory template.
- Deliverable: docs skeleton, working agreement. Commit.

### Step 1: baseline
- Start the app once (or ask the developer to) and capture the `SecurityCoverageCheck` findings from
  the startup log (grep `SecurityCoverageCheck - `) into `coverage-baseline.txt`; classify them
  briefly (dead grants, types without role source, types without grants). Message patterns:
  `engine-reference.md` §Tooling.
- **Existing config: prune, don't reset** (the frontend already depends on it). Keep marks and access
  parents, remove grants coverage reports as dead, rebuild role by role.
- Check the AccessManager app config for `config:override="true"`: it discards the framework's role
  rules (own account/contact readable, contact and invitation role parents). List what the app needs
  back.

### Step 2: legacy analysis
- Read `legacy-concept.md`. Fill `legacy-analysis.md`: per role the assignment and every inheritance
  path (up and down, **including which roles reach the security root**), groups and singleton
  rules, profiles per view, security objects/masters of the views, `filterPermission` filters,
  project helper functions used as security objects.
- Ask: which roles are **internal, which external** (don't infer from names: "EXT_" may mean "via
  another path"); which accounts are admins (unusable for tests); which views are shared by roles.
- Deliverable: `legacy-analysis.md`. Checkpoint: walk the developer through the role map.

### Step 3: model map
- Fill `model-map.md` from the `*.model.xml` files, the AccessManager config and the existing
  object config: compositions, role carriers, context-bound types, master data (global / per
  tenant), technical and transient types (`.ui` modules, dialog types).
- Look for surprises: parts not composed where you expect (need an explicit access parent), master
  data composed into a tenant, transient form types in business modules, reflective scripts on
  `tl.model` (grep `tl.model:` in layouts/functions).

### Step 4: test setup (before any configuration change)
- One **non-admin test account per role** (`assets/test-users.objects.xml` → local deploy aspect),
  an idempotent setup task that wires the roles and test data and **logs a role verification**
  (`assets/test-setup.config.xml`), and the **REST security probe** (`assets/security-probe.config.xml`).
  Never into `src/main/webapp/WEB-INF/data` (imported in production); check that the production build
  uses another deploy aspect.
- Test passwords can't be set by data files or plain TL Script: either the developer sets them once per database in
  the admin UI, or the app gets a small local-only Java script function calling
  `person.getAuthenticationDevice().setPassword(...)` (engine-reference §Test-user setup).
- Test data: one object per role carrier, plus objects in a **second tenant/area that must stay
  invisible** (that is what the separation tests need).
- Checks: T0-01 (accounts, roles in the setup log), T0-02 (probe answers as a test user).

### Step 5: cross-cutting concepts (decide before the role phases)
Present each as a decision with a recommendation (`patterns.md`):
- **Master data concept:** global vs. tenant master data; who reads (recommended: everyone
  authorized within a tenant reads all its master data, via a tenant-member helper role), who
  maintains (tenant admin; global data only a system admin); system admin inside every tenant.
- **Persons:** internal roles read contacts, externals only persons referenced from their objects.
- **Technical types:** `without-security` / `internal` (marks propagate to subtypes!).
- **Model metadata:** if any script reads model attributes (dynamic grid columns, merge dialogs):
  up to alpha13.826 an access parent `tl.model:TLModelPart` → root; **from 8.0.0-alpha13.832 (#30437) the engine lets every person discover and read model elements and their attribute values itself (`SecurityConfigurationService#isAllowed` → `isMetaDataAccess`); no definition for `tl.model` is needed (only if the coverage check still reports `tl.model` types, mark the module `internal`). Remove the access-parent workaround: it also delegated Write/Create/Delete on model elements to the root, i.e. whoever holds Write there (e.g. a system admin role) could change the model by script/API.**
- **Released vs. working state** (if step 0 found frozen states): decide first, in business terms,
  who reads which released versions, from when on, and in which views (lists, selectors, detail views,
  API). Then plan `patterns.md` §Working state vs. released state (TL 8.0.0-alpha13.832 or later).
  The views are part of the decision: closing the working object breaks everything that reads
  through it (`pitfalls.md`).
- **Operations that must see more than the user:** inventory (duplicate checks, e-mail matching,
  imports, object initializers) → privileged functions; role lists from **all** legacy profiles that
  have the command on the view.
- **Root as role parent:** check first which write roles reach the root.
- **Agent access (if an agent/MCP is planned):** which roles get the agent at all (helper role on the root), and
  generic tools (`data.read`, `script`) or only scoped context tools that read nothing beyond the chat's subject
  (`patterns.md` §Give an AI agent scoped tools). Recommended while object security is not complete or is
  deliberately a superset: scoped tools, generic groups explicitly denied.
- **Choosing the role source per type** (`patterns.md` §Choosing the role source): composition access parent,
  one-hop access parent, role parent, materialized inheritance, or a stored scope reference (a model change). Prefer
  the cheapest mechanism that expresses the scope; propose a model change when a scope can only be reached by long
  or non-invertible navigation.

### Step 5b: root strategy and security objects of the views
Business roles inherited up to the security root are the most common source of leaks (on the root a role holds for
every tenant and every root-parented type). Decide early whether business roles stay on the root (`patterns.md`
§Keep business roles off the security root):
- Inventory every check on the root: components and dialogs without `securityObject` (default root, in a grown app
  often 100+), `securityObject="securityRoot"`, tabs (single-child rule and security master, engine article
  `access-layouts`), privileged scripts with security object root, command approval rules, context-less `new()`.
- Recommended target: on the root only the admin role, the generic user role and helper roles (`<TAB>_ACCESS`
  gatekeepers for main tabs, narrow readers for global data). Every view inside a business context checks the
  selected business object (`selection(...)`, `model(self())`, a channel), not the root.
- This is a layout change in many files: plan it as its own phase, list the affected components in the docs, and
  test the UI of every role afterwards. `pitfalls.md` §Removing business roles from the security root.

### Step 6: role phases (repeat per role, in the order agreed in `plan.md`)
1. Reachable views (profiles) and per type its use: select → Discover; table/form/column/`get` →
   Read; edit → Write; new/delete → Create/Delete or Write on the access parent; custom command group.
2. Classify each type; check where the role really lands (rule paths, setup log); which grants would
   be dead.
3. Decisions D# one at a time → implement (hand-edit or in-app SecurityDefinitionEditor) → re-run
   coverage: no new dead grants or "no role source" findings. Update `roles.md` (and the diagrams, if any).
4. Write the test points T<phase>-xx (UI + API) into the checklist **before** testing.
5. **Test round:** the developer tests the UI points as the test user and reports; you run the API
   points with the probe (`curl -s -u <user>:<pw> …`) and record results (date, tester, numbers).
   Compare with a broader user (e.g. a planner or the system admin) to see what is hidden.
6. A failure → diagnose (below) → decision → fix → retest. Commit per step; update resume point and
   memory.

Typical order: central writing role → its read-only variant → other internal roles → **external roles
(most critical for the API)** → tenant admin and master data maintenance → system admin / root-only
roles → cleanup.

### Step 6b: performance on realistic data
Before cleanup, measure on a data volume of production size (or an agreed estimate, recorded in `perf.md`):
- full rebuild of the security storage (startup with an empty storage, or `AccessManager.reload()`), time per rule;
- the incremental update of the typical writes (create a business object, change a scope attribute, create a
  release, import), and which rules each write invalidates **completely**;
- the checks of the heaviest views (lists with thousands of rows, access-parent chains).
Fix the outliers in the rules (invertible paths, fewer "referenced from" rules over mass data, access parent instead
of materialized inheritance) before tuning anything else. `patterns.md` §Performance, template `templates/perf.md`.

### Step 7: cleanup and safeguards
- Coverage clean (only intended findings, documented); `test-security-coverage="true"` in the test config.
- API leak round for every role with the probe: `all(T)` per role carrier and master data type,
  attribute access, writes (`canWrite`), the known `changeLog()` leak.
- Legacy regressions: views with `securityObject="model"` on composition-part rows, grids, dialogs.
- Consumers of objects that were closed for a role (released-state pattern): lists, selectors, jump
  commands, deep links, API listings, derived attributes: walk them as that role, each with a
  control run as an administrator.

### Step 7b: rollout (migration of existing databases)
Object security works on existing data, so check what existing data lacks:
- stored attributes introduced for role rules (owner, scope references, shortcut references) need a **backfill** in
  the migration; a default value (`currentUser()`) only applies to new objects;
- roles removed from the configuration still exist as `BoundedRole` on old databases: delete them (and their
  stored role entries) in the migration; new roles declared in the app configuration are created at startup;
- changed role rules trigger a full rebuild of the security storage at the next startup by themselves (no own
  rebuild step); engine migrations may rebuild once, too;
- do new helper roles get their role profiles (`security.xml`) on an existing database? Probe it after the run;
- run the migration on a copy of a production-like baseline database, run the probe queries (no objects left
  without owner/scope, removed roles gone), start a second time (migration must not run again), run the tests.

### Step 8: wrap-up
- `gaps-and-edge-cases.md`: Part A (engine gaps that apply, from `engine-reference.md` §3) and
  Part B (accepted gaps and supersets of this app) for the team discussion.
- Engine bug reports as ticket texts (symptom, reproduction, cause in code, proposal).
- `roles.md` final review with the developer (and the business side): is every role described as configured?
  Role/object security diagrams are recommended (one legend, one diagram per area: core business object, tenant
  master data, external roles, persons/groups, privileged functions, root helper roles).
- Follow-up topics as tickets. PR with a summary of the decisions and the open points.

## Diagnosing "works as root, not as the test user"

1. **Object security or legacy?** Run the probe as the test user: `canRead/canWrite` on the object,
   `canReadAttribute/canWriteAttribute` on the attribute.
   - Probe says denied → object security, go on with 2.
   - Probe says allowed → **legacy** (view/command check): profile of the view, the view's
     `securityObject` (`model` = command target, i.e. the selected row!), security master, row
     checker of grids. See `legacy-concept.md` L4–L6.
2. Does the role arrive on the object? Setup-task log (`filterPermission(objects, role, account)`).
   - No → role rule path, inheritance stops at the tenant, externals bypass the tenant, composition part
     without `<access-parent><container/>` (since .836; before: an own role rule disabled the composition
     default), structured elements ignore role parents, `history="anchored"` rules give no role on current objects.
   - Yes → grant missing for that role/operation, part grant overrides, access parent resolves to
     null/several objects, `tl.model` not readable (up to alpha13.826).
3. Is the data there at all? An empty field can just be missing data (check as root).
4. Side effects: a throwing `sendMail` rolls back the whole command; deleted objects in channels
   (engine issue); detached composition parts in transactions.
5. Also as root? Then it is not security; make sure the comparison really ran as root.

## Keeping the knowledge

Record every new engine fact in the project docs with its evidence. When it is general, add it to this skill in
generic terms (no project names or ticket numbers; engine tickets are fine), with the engine version it was verified
on: the next migration starts from there.
