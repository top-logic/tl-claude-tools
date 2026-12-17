# Pitfalls and common mistakes

Check this list whenever something works as root but not for a test user, or before a review of
the configuration. Each row: the mistake or symptom, and what to do instead.

## Pitfall: side effects that throw roll back the whole command

Mail sending is the usual case. `sendMail` throws when SMTP is not active (local dev) or the server
fails, and the exception rolls back the whole transaction, including deletes done before it. Only the
UI shows a message, the log stays empty. In migrated or privileged functions, wrap notifications in
`try(sendMail(...), catch: e -> { info(...); false })`. Don't mistake the resulting "delete
doesn't work" for a security denial.

## Common mistakes and symptoms

| Mistake | Fix |
|---|---|
| Mirroring profiles into module grants ("role has Write in this view → Write on the module") | Grant only the roles that reach the type. Coverage flags the rest as dead grants. |
| Object grants for root-only roles (SYSADMIN, USER) | Dead unless the type delegates to the root. Decide explicitly. |
| New command group (e.g. a read-type group for a new dialog) on a command in a component with `NullSecurityObjectProvider` (charts, trees of a release view) — role check never happens, every role can run it | Null security object = no check. Set `securityObject="securityRoot"` (or the right object) on the command / open-handler itself. Symptom seen: an external user opened a dialog meant for planners and got an empty view. |
| Engine update to 8.0.0-alpha13.836 (#30641) with parts relying on the composition default | They silently become inaccessible (coverage "no role source ... held by the compositions"). Diff the `SecurityCoverageCheck` log lines before/after and add `<access-parent><container/></access-parent>` to each (a mid-size app: 34 types). |
| App `<access-parent>` on a type the engine now configures (`tl.doc:Page` etc.) | Merged into the engine's `<container/>` → startup error "ContainerAccessParent$Config has no property 'expr'". Use `config:override="true"`, and repeat it on engine-configured subtypes (`tl.doc:Root`). |
| `without-security` on role carriers to "make the UI work" | Opens them to every user and the API. Grant or delegate instead. |
| Read everywhere for select fields | Discover suffices for options showing labels. |
| Testing as root | Use one non-admin test account per role. Accounts with `Person.admin=true` bypass checks just like root, so check the flag on existing "admin" demo accounts. |
| Putting test accounts into `WEB-INF/data/*.objects.xml` | That data is imported in production. Put them into the **local deploy aspect** (`deploy/local/webapp/WEB-INF/data/`) and wire assignments with an idempotent startup `ScriptTask` in `deploy/local/webapp/WEB-INF/autoconf/` (details: `engine-reference.md` §Test-user setup). Scripted tests run per action with `user-id="<account>"`, with no password needed. |
| Test fixture resolves master data by name across tenants (`all(T).filter(name)`) | Names repeat across tenants; resolve within the tenant. Verify the fixture on a fresh DB and log the resulting roles with `filterPermission(…, "<account>")`. |
| Mandatory references to accounts (e.g. an owner/creator copy for role rules) | Never make references to `tl.accounts:Person` mandatory: accounts get deleted (e.g. cleanup of invited users). Rely on a default value (`currentUser()`) instead of setting it explicitly, and verify in a test that the default applies (script `new`, privileged functions, copies). |
| Scripts that **detach a composition part and then delete it** (`$c.set(parts, without x); $x.delete()`) | Under object security the delete of a part is checked against its container; once detached it has no container → "may not delete". Delete first, then update the list. Typical symptom: deleting works in the edit form but fails in a bulk/replace operation. Grep for `.delete()` preceded by a `set`/`remove` on the composition. Same for **moving** a part: between detach and attach every check denies, `get` silently returns empty values (copied attributes become null). Decisions are cached per interaction and KB revision (`AccessDecisionCache`), and an uncommitted transaction makes no new revision, so the outcome depends on whether the part was checked before the detach. Attach to the new container first, or don't touch the part in between, or do the restructuring in a privileged function. |
| Scripts that read **model metadata** reflectively (`$attr.get(tl.model:TLStructuredTypePart#type)` as dynamic grid `columnType`, `TLClass#specializations`, `TLReference#composite` in merge dialogs) | Model elements are persistent BoundObjects; Discover never filters them, but `get` on their attributes checks Read, and nobody configures `tl.model` → deny by default → empty values for non-admins (NPE in `ColumnInfoFactory`, silently wrong filters). Fix once (up to alpha13.826): `<class name="tl.model:TLModelPart"><access-parent><script expr="p -> \`SecurityStructure#ROOT\`"/></access-parent></class>` (Read via the root's USER grant; inherited by all model types). Not `without-security`: that would allow writing the model by script/API. **From 8.0.0-alpha13.832 (#30437) the engine lets every person discover and read model elements and their attribute values itself (`SecurityConfigurationService#isAllowed` → `isMetaDataAccess`); no definition for `tl.model` is needed (only if the coverage check still reports `tl.model` types, mark the module `internal`). Remove the access-parent workaround: it also delegated Write/Create/Delete on model elements to the root, i.e. whoever holds Write there (e.g. a system admin role) could change the model by script/API. |
| Grid/table with `securityObject="model"` whose rows are composition parts (e.g. tenant master data) | Legacy, not object security: `model` = path element `Model`, index 0 = **the model passed to the command** (the target), not the component model (the in-app label "Aktuelles Modell" misleads). Edit/delete buttons target the selected row → `AccessManager.hasRole(user, row, profile roles)`; rows without legacy roles (no role rule/security parent) → "keine Berechtigung" for non-admins. With `multiSelection="true"` the target is a set → security object `null` → no check at all (looks like it works). Fix: `securityObject="model(self())"` (component model = the tenant) or a channel to the tenant, e.g. `selection(<tenant list>)`. Rule out object security first with a REST probe (`canWrite`). |
| Derived attribute (`<storage-algorithm><query>`) that collects objects from a secured substructure | `AttributeByExpression` always runs **unsecured** (definer's rights, for caching/determinism); only the Read grant on the attribute itself applies. It shows e.g. all areas/measures although the user may read only some, while a computed table column (`ComputedColumnProviderByExpression`, secured) with the same expression shows only the permitted ones. If the result must respect the reader's rights, compute it in a secured script (layout column, function) instead, or restrict the attribute with a part grant. `MacroAttribute` keeps security. |
| App AccessManager config with `config:override="true"` (as the in-app editor writes it) | It drops **all** framework role rules and role parents, e.g. `PersonalProfileForPerson`/`-Contact` (users can't read their own account → personal settings broken for non-admins), contact and invitation role parents. List the framework `*-web-fragment.war` files contributing AccessManager config and re-add what the app needs. Symptom: framework grants reported as dead by coverage. **Re-check after every engine update**: new framework rules arrive silently and are dropped too. Example 8.0.0-alpha13.832 (#30546): chat sessions are secured by the owner rule `tl.ai.execution.session.owner` (role `AiChatOwner`, tl-ai-core `tl-ai-core.chatSecurity.config.xml`); dropped → `chatStart` creates the session but the log says `Refused to activate chat session …: not readable for this user`, the user sees "Noch keine Chats". Same for `AiBinaryOwner` (binarySecurity), `AccessTokenOwner` and `SecRootForAddress` (tl-element `tl.accounts.config.xml`). Coverage line "No rule can deliver these roles" on a framework type = this pitfall. |
| Scripted drag and drop works for root only (TL ≥ 8.0.0-alpha10) | Not object security: `DropSecurity` (TL ticket #29514) checks the command group `group` (default `Write`) plus `CommandApprovalService` with **legacy roles** on the drop target, by default the object under the mouse (table row, tree node, `userObject` of a diagram node). Objects without legacy roles (pages, modules, transient diagram nodes) deny every non-admin, even with `TLObject without-security`; an own `canDrag`/`canDrop` check still passes and hides the cause. Set `<target>` on `TableDropTargetByExpression`/`TreeTableDropTargetByExpression`/`ScriptedDropHandler` to the object carrying the role (same arguments as `canDrop` or the drop script). Under object security the drop script additionally needs the object grants for what it writes. |
| Script step with `container()` in a role rule (e.g. "planners of the area of the type of this object") | Not invertible: every change of a referenced attribute rebuilds the rule **completely**, plus every inheritance rule using its role as source (seen: one attribute change on a central object rebuilt 45 rules completely). Write the path with `referers(<composition reference>)` and `filter(...)` instead (`engine-reference.md` §Security storage). |
| "Referenced from" rules over mass data (e.g. every journal author, every sender, so that externals see names) | Inverse steps per object dominate the full rebuild (seen: most of the rebuild time in two journal rules). If the referenced data is not confidential (first and last name), give Discover of accounts/contact names to the generic user role and keep Read of the sensitive attributes (e-mail, phone) for the readers who need it. |
| Making an operation privileged because it "sees too little" | First ask whether seeing less is the desired behaviour (tenant scoping). Privilege only data the user must not see but the transaction must process. |
| A system context around whole scripts | Use `<privileged-script>` with a command-group check, or rely on the already unsecured constraints and derived attributes. |
| "Keep legacy authoritative and intersect" | Both layers apply simultaneously and independently. Plan for both. |
| Marking a base type `without-security` to silence coverage for a transient subtype | Marks propagate to **all** subtypes, including persistent ones (e.g. a persisted context type extending a transient base). Mark the transient leaf types individually. Validate every type name against the model before restarting: an unknown type fails the whole service at startup. |
| Role parent on the **type** of a singleton (e.g. default pictures, installer file) | If the app copies the singleton into other objects (e.g. a default picture copied into each new document as a composition part), the role parent also hits the copies: creation is denied, and the copies become readable by everyone. Use an access-parent script instead: `x -> if($x.container() == null, <root singleton>, $x.container())`, and give the root type the grants for the singleton. |
| Switching children from a role parent to an **access parent** on a container that carries a "helper role without child grant" (e.g. a viewer role on the container so that some users read the container but not its children) | The helper pattern only works while children get roles via role parents/inheritance rules and the **child's** grants decide. An access parent decides with the **container's** grants: Read on the container = Read on every child. Before switching, list every role with Read on the target type; roles that must not read the children get at most Discover there, and the access-parent candidate must not delegate Discover (`operations` without Discover, or `<self/>` + role parent), because labels are computed unsecured and would leak all child names. |
| `inherit="true"` on grants for framework types (e.g. `tl.accounts:Group`) | Also hits framework subtypes (e.g. per-user representative groups) that lack your role parent → dead grants. Omit `inherit` there. |
| Reading a "dead Create grant" finding literally | Top-level creation is checked on the security root (or the passed `context:`); the coverage check ignores that context. Delete/Write are checked on the instance, so dead findings there are real. |
| Expecting a module grant to cover submodules (`app.x` covering `app.x.y`) | A module entry covers only its own classes. `inherit` means subtypes, not submodules. |
| Granting profile-only command groups as object operations | Grant a custom group on a type only where object-level code checks it (`canExecute`, `<privileged-script command-group=>`). It must be a registered command group, or startup fails. |
| AI tool access (`AiToolAccessService`, tl-ai-core ≥ alpha13) gives a role `data.read`, but the role is in no Read/Write/Create grant of `<security-config>` | Startup message "appears in no Read, Write or Create grant" (failed `TestApp` in a real app; the .836 article calls it a warning), even when `tl.model:TLObject` is `without-security` and the role effectively reads everything. Add a grant for the role (harmless under `without-security`) or drop `data.read` from its `<tool-access>` (often better: scoped context tools, `patterns.md` §Give an AI agent scoped tools). |
| Role parent (`<rule>` without role, e.g. child → container) on a type whose parent **inherits roles upward from its children** (inheritance rule parent ← children) | Creates a cycle: a role on one child → parent → every sibling. Any `filterPermission(...)` on the children (options providers!) stops restricting. Before adding a role parent, grep TL Script for `filterPermission` on that type and check for upward inheritance into the parent. (Seen: type → tenant role parent while the tenant inherited roles from its types; a tenant admin role editor broke.) |
| Closing a working object for a role (released-state pattern) while views read through the **current** object (`inCurrent()`, the tags, labels or lists of the current object) | Everything that goes through the closed object silently returns empty: selectors, lists, "jump to" commands, deep links, API listings. Before closing, grep the layouts, the model's derived attributes and the API for such reads (`inCurrent()`, the history attributes) and give them one central helper (a privileged function that returns the versions, plus a wrapper script) instead of one fix per place. |
| A privileged function that returns objects the caller may not read | The result is filtered for Discover: unreadable objects arrive empty. Return objects readable on their own (versions over the anchor) or plain values. |
| Values written to the personal configuration (`storeInSession(…, true)`) | They are serialised as JSON; objects without a readable name or historic objects cannot be written. The only symptom is the log warning "Data could not be stored in personal configuration!" and the old value stays. Store current readable objects (e.g. a tag) or plain values. |
| Java helpers that derive a related object over secured attributes (a `getBase…` style method) | For an unreadable object they may fall back to the object itself; the id read afterwards is null (broken keys, NPE in the session store). Take the container or an unsecured function for the lookup. |
| New role without an entry in the **role profile** of the classic layouts | The tabs check the profile of the user's roles on the view's security object: a role that is only held on a version has no profile, the tab bar stays empty ("no tab"). Add the views to a profile of the new role, or give the ordinary roles on the version (anchored rule). |
| Inheritance rules of the current state for roles that only a version holds | They read the roles of the current object and never see them. Give the derived roles (selection, navigation, …) in the anchored rule itself. |
| Helper scripts with an "administrator or superuser role" bypass | Check what the bypass means after the migration: a role that is not meant to read the working state must not bypass the filter either (the list then offers objects whose views stay empty). Bypass only on the account flag. |
| Changing a model expression (derived attribute, options) without migration processors | The incremental model upgrade applies it at the start, a production database does not get it deterministically. The `DynamicModelService` logs the processors ("The following processors can be used in automatic data migration …"): copy them **unchanged** into the migration file created with the launch config (changed indentation in a `CDATA` is reported again). |
| Test database after a hard kill (`kill -9`) | A migration lock (`migration.lock` property), the Lucene `write.lock` or an H2 lock stays behind: the next start waits for ever or loops. Stop the app regularly, keep a backup copy of the database before risky steps, delete only the Lucene lock by hand. |
| Browser-agent tests | Follow the real steps (including the click that selects the row the detail views depend on); script clicks can miss handlers; always add a control run with an administrator to tell "feature broken" from "the flow needs another step"; some types read differently in a probe than in the UI (parts of compositions): check both. |
| Probe results as JSON | Resource keys (`ResKey`, internationalised strings) are not serialisable: use `.localize("en")` or `toString()`; inline lambdas, `$list[0]` instead of `get(0)`. A probe that walks every release of a large database takes minutes: sample or limit it. |

## Pitfall: removing business roles from the security root breaks the legacy UI and every context-less `new()`

Found in a real migration (November 2026).

- **Legacy layouts:** every in-app component and dialog without `securityObject` is checked against the security root
  (`InAppSecurityObjectProviderConfig`: `@FormattedDefault("securityRoot")`). This includes the dialog's open handler, so
  a button whose command group is in the profile still says "Keine Berechtigung". In a grown app that is ~100 places.
  Options: set a business `securityObject` per component (e.g. `selection(<tile>#Objects)` for the selected tenant), or let
  helper roles on the root carry copies of the business role profiles of their main tab (hybrid). Both keep object
  security clean; the hybrid only widens the legacy command check, not data access.
- **Object creation:** `new(type)` without `context:` checks Create on the root. Types with their own Create grant
  (role-carrying types, not plain composition parts) fail as soon as the creating role is no longer on the root: pass the
  business context (`new(Release, context: $area)`, `new(Step, context: $document)`, also inside
  `copy(constructor: ...)`). The generic create dialog sets its context itself.
  A composition part that carries roles (AccessManager rules on it) but has no class entry also lands in the
  "own Create roles" case: they are empty, so `new()` is denied even for admins (seen: an assignment row in an
  access grid, "may not create elements of type …"). Fix: `<access-parent>` = container
  (`a -> $a.container()`) plus `new(…, context: $container)` → Create = Write on the container.
- **Privileged scripts** with `security-object` = root and role checks like `filterPermission(role, $user)` on the
  user's own person object ("root access") change meaning too; review them.
  The idiom `![$user].filterPermission("X", $user).isEmpty()` is an admin test in disguise: it asks for a role
  that never lies on a person, so a non-empty result can only come from the engine's admin shortcut
  (`AccessManager.getAllowedBusinessObjects` returns everything for `isAdmin()`). A role parent person → security
  root (needed so users can discover persons) breaks the premise: every role inherited up to the root now lies on
  every person, the "root access" branch opens for all holders of that role. It acts through the AccessManager,
  i.e. **even while the grants are still switched off** (`TLObject without-security`). Seen in production: a
  helper "accessible areas" returned all areas to every reader role (legacy rules inherited it to the root) →
  readers of one area saw all documents. Fix: drop the branch entirely; `$objects.filterPermission(...)` already
  returns everything for admins. Grep for
  `].filterPermission(` on accounts before adding role parents to `tl.accounts:Person`.
- **Test aid:** `canCreate(type, parent, reference)` only answers for composition parts. For a create check in the user's
  context use a POST REST operation that creates and then `throw`s (the transaction rolls back; the message tells whether
  creation was allowed).

## Pitfall: TL Script executability rules hide commands unless `show-disabled="true"`

`<rule-by-expression decision="..."/>` (`ExecutabilityByExpression`) turns a non-true result into a hidden command by
default; a returned ResKey (`#("reason"@de, …)`) is only shown as a disabled button with tooltip when the rule sets
`show-disabled="true"`. Useful pattern for object security: `x -> canWrite(<context object>) ? true : #("…")` with
`show-disabled="true"`, e.g. to disable commands on read-only parts while the UI checks a coarser context.
Also: legacy `hasRole` honours `<security-parents>` (role parents) – a component may use an object as security object
whose roles come only from its role parent (e.g. product version → mandator).

## Pitfalls with `any-of`, `operations` and anchor steps (engine 8.0.0-alpha13.832, #30432/#30433/#30434)

Verified in the engine source (`SecurityConfigurationService.compute`, `AnyOfRelation`, `RestrictedRelation`) and in
a real migration (2026-11-27, re-checked on .836):

- **Candidates OR, delegation vs own grants exclusive per operation.** An operation delegated by any candidate is
  decided only by the parents; an own grant for it is a configuration error (inherited `inherit` grants are dropped
  silently). Non-delegated operations use the own grants with the roles on the object itself. Only bridge: an own,
  non-delegated grant implying the operation.
- **Order counts.** Candidates are tried in configuration order, stop at the first `true`; a candidate not delegating
  the operation costs nothing (`delegates` check first). Put the candidate that allows almost every check first. On a
  *denial* every candidate runs, once per operation implying the requested one (Discover: Discover, Read, Write, ...);
  parent decisions are memoized per interaction, `resolveAll` (scripts, referer searches) is not.
- **Discover is delegated by default** with any delegated operation and checked as *Discover* at the parent: a
  Discover-only role on a container (tile, label) makes every child discoverable (labels unsecured). **Since
  8.0.0-alpha13.835 (TopLogic #30597):** `discover="implied"` on a building block (`<container>`, `<script>`, `<target>`,
  `<referer>`) — requires `operations` without `Discover` — grants Discover only through the listed operations. For a
  plain `<container/>` write `<container operations="Read, Write, Create, Delete" discover="implied"/>`. In an
  `<any-of>`, Discover stays delegated through every candidate without `implied` (e.g. a scope `<referer>`), and only
  those are asked for Discover. Verified: Discover-only readers/suppliers on the container discover none of its parts
  in the working state.
- **`<self/>`** was no candidate up to .832 (an own Read grant beside a Read-delegating candidate was an error).
  **Since 8.0.0-alpha13.836** `<self/>` is a candidate of `<any-of>`: own grants and roles on the object OR the
  access parents (engine article `access-configuration` §The object itself as candidate). Use it where a type needs
  "own roles or reverse path" instead of helper constructions.
- **Create with non-container candidates** (script/referer) is decided by the type's own grant, checked with the roles
  on the *context* passed to `new(..., context:)`. A context object that itself delegates (has no roles of its own,
  e.g. a parent step under an access parent) denies creation silently ("not allowed to create elements of type ...").
  Pass the object that holds the roles (e.g. the area that the parent part delegates to). The coverage check's
  "no role source" on such a type is the hint.
- **Revision-only readers:** keep the reader roles on the current container with Discover only (lists keep working,
  `filterPermission` helpers unchanged), give Read through an extra helper role from an inheritance rule with an anchor
  step (`<step attribute="Release#releasedContext" inverse="true"/>`). Add `discover-attributes` for what the lists
  read on the container (e.g. its releases).
- **Engine bug up to .832, fixed in 8.0.0-alpha13.835 (TopLogic #30600):** an anchor-step
  inheritance rule whose source role arrived on the anchor in a *later* transaction was stored on the current target
  object (readers saw the working state). The engine migration `Ticket_30600_rebuild_security_storage` rebuilds the role
  storage once; no own rebuild needed. Keep testing with the source role added after the anchor, not only together.
- **Test scenario first:** build the boundary data with a privileged REST probe (`transaction="true"`), then check each
  user with `all(T)` (discovered) vs `canRead` (readable), in the working state and via the release.

- **Test setup: role checks right after wiring see nothing.** A setup script that adds a test user to a group/user role
  and checks `filterPermission(role, user)` in the same run reports nothing for the new user: the role storage is
  updated on commit. Check after the next start (or in a separate run/probe). Add new test accounts in a NEW
  `*.objects.xml` file: data files are imported once per file name, editing an imported file (even a comment) is
  ignored or risks a re-import.
- **Probes that change role memberships do not belong in the shared branch** - even local-only and root-only. Wire
  test users idempotently in the setup task instead, and keep probes read-only or rolled back (`throw`).
- **Helper roles from the role-parent era become obsolete after the switch to access parents**: a
  "viewer" helper role on the container that existed only because the business role would have reached the children
  via role parents (and a child grant) is no longer needed once the children use access parents with
  `discover="implied"` and the business role has only Discover on the container. Use the business role directly
  (rules, grants, source roles of derived helper roles), check that every inheritance path using it as source starts
  at the container/its owner (not at other objects where the role also lives), and compare probe outputs before/after
  (byte-identical is the goal).
- **Re-check reference inventories after narrowing what a role reads**: rules that let a role discover
  persons/objects referenced from data it used to read (e.g. the holder of an edit lock in the working state) stay in
  the configuration after the role is restricted to released states. Go through such "referenced from" rules whenever
  a role loses access to an area and remove those whose display no longer exists for it. To show the effect in a test,
  create the reference first (e.g. set a lock), probe before and after.
- **Keep the local test setup switchable, off by default**: test accounts and test data that a
  local deploy aspect creates (data files, startup script task) also land in the CI database when CI builds with that
  aspect, and break scripted tests that expect an empty database. Gate the setup task with an alias
  (`<entry name="%X_SECURITY_TEST%" value="${env:tl_x_security_test:false}"/>`, `enabled="%X_SECURITY_TEST%"` on the
  task; `-Dtl_x_security_test=true` with `mvn` works, exec:java runs in the Maven JVM) and create the accounts in the
  task instead of `*.objects.xml` (data files cannot be switched). In such a task, `all(type)` does not see objects
  created earlier in the same run: keep references to them (e.g. the list of created accounts) instead of looking
  them up again. Passwords cannot be set by plain TL Script: admin UI once per database, or a local-only Java
  script function (`engine-reference.md` §Test-user setup).
