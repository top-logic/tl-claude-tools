# Patterns for the object security configuration

Proven solutions from a real migration. Use them in steps 4 to 7b of the workflow in `SKILL.md`.
Every pattern is a proposal to the developer, not a default: present it as a decision (D#) with
the facts checked in the code.

## Pattern: master data (global and tenant-scoped)

Work out a master data concept early (workflow step 5): which types are global, which belong to a
tenant, who reads and who maintains them. Recommended baseline: whoever is authorized within a
tenant reads all its master data; the tenant admin maintains it; global master data is read by
internal roles and maintained by a system admin; externals get only what their objects reference.

When a type is global (no tenant or mandator reference) and no role is ever restricted to a subset:
- Make the **security root a role parent** of the type (`<security-parents>` rule with a
  `<singleton>` step). Every role held on the root then counts on every instance, without
  materialization.
- Prefer a role parent over an access parent here. An access parent would make the root object's
  grants decide, and turn Create/Delete into Write on the root.
- **First list the roles that are on the root.** Legacy apps often inherit many roles *up* to the
  root for root-checked views, external roles included. Grant only the roles whose root presence
  is meant to apply globally. Any role in any grant also gains Discover.
- A role that must see only *its own* instances (e.g. external supplier users) but also reaches the
  root needs a **separate role**: a plain assignment rule, never inherited upward.
- Ask which roles are **internal or external**, and don't infer it from role names (an "EXT_" role
  may mean "access via another path", not "external person"). Internals can usually read all global master
  data. Externals get a scoped helper role, inherited from the objects they legitimately see
  (e.g. supplier ← release ← their access) via `source-role`. The API makes over-exposure to
  externals real.
- Watch for legacy roles that are inherited separately along the same path. If their profiles
  match, a single onward role with several `source-role`s is leaner (later optimization).
- **Tenant-scoped master data** (types with a tenant/mandator reference or composed into it): a
  role parent to the tenant instead of the root (via the reference, e.g. `WithMandator#mandator`),
  or a container access parent (`<container/>`, explicit since .836). A side effect in secured scripts: `all(T)` then yields only
  the user's tenants, which often fixes cross-tenant bugs for single-tenant users.
- **Non-sensitive catalog data** (colors, markers, presets, documentation pages): root role parent
  plus Read for the role every logged-in user holds on the root (e.g. `USER`); maintenance for
  the admin role. Not `without-security`, which would also open writing via the API.
- **One root role on otherwise scoped types** (e.g. a non-root admin role with an "all
  objects" view on tenant-scoped data): don't make the root a role parent there, that would bring
  in *every* root role (in legacy apps planner/reader roles often reach the root through upward
  chains). Use an `inheritance-rule` restricted to that role (`role="X"`) with a
  `<singleton module=… singleton-name="ROOT"/>` step on each target type, plus Discover for that
  role on the referenced types the view shows as columns. The coverage check confirms that the
  rule delivers the role (no "never takes effect" message for the new grants).
- **Tenant master data for every role authorized within the tenant (recommended default).**
  Rule: whoever holds any role inside a tenant reads all master data of that tenant, and the
  tenant admin also writes it. Implement it with a helper role on the tenant object
  (e.g. `MANDATOR_MEMBER`, in no role profile so legacy views stay unchanged). Inherit it from
  every role that does not land on the tenant yet, reusing the legacy paths to the root
  without the last step. Then grant Read to that role on the tenant (and on parts with their
  own rules). The composition parts follow automatically. This is far simpler than
  per-reference helper paths or per-type "readable for all", it keeps the tenant
  separation, and it fixes `null` references (e.g. `indexBy` crashing on a filtered
  category) for all roles at once. Keep exceptions out of it: product data that externals
  don't need gets its own role parent and grants.
- **System admin inside every tenant:** a non-root system admin who creates tenants and maintains
  global data usually needs the tenant admin's rights in all tenants. Inherit only that role from
  the root singleton onto the tenant type and add it wherever the tenant admin has grants. As a
  side effect, "Create/Delete tenant" grants for that role start to take effect (coverage note
  gone).
- **External roles often bypass the tenant.** Legacy inheritance paths may go from the
  external's object straight to the root, without placing the role on the tenant in between.
  Tenant composition parts are then invisible to externals, and often to internal "reader" roles too.
  Check where each role actually lands before relying on container delegation.
- **Before adding the root as role parent** (e.g. "readable for everyone"), **check which write
  roles are on the root**. Legacy apps often inherit tenant admins up to the root, and every
  tenant admin would then edit everything. If you need it, inherit only `USER` from the root
  singleton instead. Global data such as supplier companies: maintenance by the system admin
  only, no tenant-admin grant.
- **Persons referenced from the business object** (responsible planner, journal author, lock
  holder, sender of an invitation): give external roles a helper role along exactly these
  references, with Read on the contact and Discover on the account. Internal roles can read all
  contacts. Inheritance follows the *current* references, so a historic view (e.g. a release
  showing an old revision) loses persons that were removed later. A blank field in a test can
  also just mean missing data, so log the role check (`filterPermission`) in a test setup task
  before changing rules.
- **Sub-object access in a hierarchy (e.g. a supplier assigned to root steps sees their subtree):**
  add the parent nodes as role parents over a *stored* path (computed parent/child attributes can't
  be used in rules). Role parents are transitive at check time, so a role on the root covers the
  subtree without materializing anything. If the role must also open the container (e.g. a list of
  sequences), don't inherit the same role there when the children delegate to the container,
  because it would reach every child. Use a separate helper role with Read on the container only.
- **The classic UI is no measure.** Classic tables and forms show references without object
  checks, while TL Script (charts, computed columns, PDF, API) filters them. "The column shows
  it, the footer doesn't" is exactly this difference.

## Pattern: permission granularity vs. locking granularity

If editing requires locking a larger unit (e.g. a whole document/sequence), object permissions at
that unit's level are usually good enough, even when the legacy UI shows finer permissions (e.g.
per section). That avoids expensive or ambiguous access-parent scripts:
- A script access parent must resolve to **exactly one** object, and `null`/empty **denies**.
  It is evaluated per object per check, cached only per interaction.
- If the fine-grained path has no direct reference, prefer the coarse container (composition
  default), or a stored shortcut reference, over a navigation script.
- Record the accepted inconsistency (finer in the UI, coarser on object level) as a note for later.

## Pattern: object-layer helper roles

The legacy checks (view security objects, `filterPermission`) use **the same role lookup**,
role parents included. Any new role parent or extended inheritance rule also changes legacy UI
behaviour, e.g. `filterPermission` filters suddenly let more objects through.
- Before adding a role parent or inheritance on a type, grep `filterPermission` and
  `securityObject` usages for that type and those roles.
- If they are affected, introduce a **helper role** that no profile and no `filterPermission`
  knows. Inherit it exactly where object access is needed, and grant only it. Legacy stays
  untouched.
- Never add a role parent from a child to a container whose roles come from *sibling* objects
  (e.g. release → area instance whose roles come from all its releases). That leaks access to
  the siblings.

## Pattern: operations that must see more than the user

Proposed pattern (TopLogic): move the operation into a stored function
`<privileged-script name=… command-group="<OwnGroup>" security-object="…">` in
ConfiguredTLScriptFunctions and call it from the layout. Use `canCall(fn(…))` for executability.
- The check is an **object grant** of `<OwnGroup>` on the security object (SecurityConfigurationService),
  not a security.xml profile. With the security root as security object, grant `<OwnGroup>` on
  `SecurityStructure:Root` to every role that may run the operation; the roles must be on the root.
  Derive that role list (and the Create grant on the created type) from **all** legacy profiles that
  have the command group on the view, not only from the role you are migrating: grep the view in
  `security.xml` and map each `<profile>` (e.g. invitations: INT_PLANNER, INT_READER, PACKAGE_MEMBER
  create, RELEASE_READER only forwards). Otherwise the other roles fail later with "may not create".
- Register the command group (app conf) and add labels `commandGroup.<name>` and `.tooltip`.
- A constant security object allows the operation globally: keep the function narrow and never
  take generic objects or attribute names from its arguments.
- Typical cases: duplicate or e-mail matching across other users' data, creating global master
  data during imports, account creation for invitations, reverting changes (change history).
- **Only** for transactions that must process data the user may not see. Everything else uses
  normal grants. If the secured filtering is actually *desired* (e.g. an import should only map
  the user's own tenant's master data), do **not** make it privileged.
- Prefer the **scope object** as security object (e.g. the target tenant/mandator, or the edited
  document) over the root, so the operation is limited to that scope.
- **Object initializers (`<object-initializers>`) run at commit, secured, outside any privileged
  function of the calling command.** Wrapping the command's operation does not cover them. Move
  the initializer body into a privileged function and let the initializer only call it
  (`obj -> provision($obj)`); the call is the switch to unsecured. The new object can't be the
  security object (uncommitted objects deny), so use the root or a committed scope object, and
  guard the body (act only on not-yet-processed objects) because the function is callable freely.
- **Existing functions that touch internal/unseen objects** (e.g. a delete that also removes
  internal follow-up objects): make them privileged with a **standard** command group on the
  affected object, e.g. `command-group="Delete" security-object="if($x.instanceOf(T), $x, null)"`.
  The check is then exactly the right the user needs anyway; no new group or grant. Otherwise a
  secured run silently skips the unseen part (navigation returns nothing) and leaves orphans.
- Moving a large layout operation: copy the body into the function verbatim, replace the form
  reads by parameters, and validate parameter consistency against the security object (e.g. "the
  type belongs to the checked mandator"), since only the security object was checked.
- Details: `tl-core.jar` `META-INF/tl-docs/access-privileged-scripts.md`.

## Pattern: visible because referenced from a readable object

The engine deliberately does **not** show referenced objects automatically: references are
filtered for Discover. When users (typically externals) must see labels of shared objects
(persons, master data) only where a readable object references them:
- Add a helper role (e.g. `REF_VIEWER`) with **Discover only** on the target types.
- Assign it by inheritance rules along each concrete reference path from the readable objects,
  using `source-role` = the roles that make those objects readable.
- Downward only: the helper role must never be the `source-role` of further inheritance.
- Engine example: "showing the parent path" (`PathViewer`) in `access-discover-spec.md`.
- Prefer this over Discover-for-everyone on shared objects such as persons; that would leak the
  full list via the API.
- Internal users can usually get Discover on all persons via a root role parent, with attribute
  grants (`<part>`) only where scripts really read attributes.
- **Grant on the container, the parts follow:** composition parts with `<access-parent><container/>`
  (explicit since .836, implicit default before) are checked on their container with the same
  operation (only Create/Delete → Write). Discover on a
  project therefore also covers its milestones. Don't give such parts their own role rule, or the
  delegation stops.

## Pattern: working state vs. released state (historic security)

Needs TL 8.0.0-alpha13.832 or later (article `access-historic-spec`). Scenario used here: a document
is edited in a *working state* (current); a *release* freezes a version for reviewers. Reviewers
may read released versions, never the working state; authors read both. Before this engine
feature the revision-independent roles made that impossible (see `engine-reference.md` §3).

**First decide with the developer, in business terms:** which roles read which released versions
(all, or only the latest?), from when on (a visibility flag on the document?), what they see of the
working object itself (identification only?), and in which views they need the released state
(lists, selectors, overview or detail views, API listings). The views are part of the requirement:
if they read through the current object they break (`pitfalls.md`).

Building blocks:
- **Anchor reference** on the release type, e.g. `Release#snapshot: Document[*]` with
  `history-type="historic"`, stored in a link table. The privileged "release" function assigns the
  *current* documents in the same commit; the engine pins the revision. If more than the document
  and its composition parts must be read in the released state (objects reached over normal
  references, e.g. the lines of a document), give the release a second anchor reference to their
  container, or pass the role with an anchor step (below).
- **Gate role:** an inheritance rule on the document gives a role (e.g. `RELEASE_READER`) to the
  groups that hold a source role on the owner, but only while the flag is set (`<script-step
  expr="d -> $d.flag ? $d : null"/>` at the start of the path). The role is held on the *current*
  document; give it `Read` on the document type for the identification attributes only.
- **Roles into the version:** (a) an inheritance rule with an anchor step
  (`Release#snapshot` backwards, then to the document of the release) gives the version a role
  from the gate role; (b) `history="anchored" anchors="Release#snapshot"` gives the roles of the
  owner (path as of the revision) to the groups the gate admits. Use (b) when views check the
  ordinary roles of the object (profiles), (a) for roles that exist only for the released state.
- **Close the working state for the readers:** they must not hold their ordinary roles on the
  *current* document: split the rule that gave them (a `script-step` that excludes the documents
  concerned), and give the attributes of the working state an attribute grant `Read` for the
  authors and the version role only (an attribute grant replaces the class grant). Objects that
  hang below the closed object and are needed as metadata (tags, labels): an `<access-parent>`
  with `<any-of><container/><referer reference="Release#tags"/></any-of>` makes them readable
  where the release that names them is readable.
- **Selectors:** build lists of released states from the readable release objects, not from the
  closed object; a privileged function that returns versions (`doc.inRevision(r)`) works, because
  the versions are readable over the anchor (the result is filtered for Discover).
- **Write is never granted by an anchor** (decided on the current object).
- **Existing data:** a data migration creates the anchors for existing releases. The release
  object was created in the commit of the release: its creation revision is the revision of the
  released state. Write one link row per value into the link table of the historic reference (the
  processors `SynthesizeLinksProcessor` and `MoveHistoricReferenceToColumn` of the engine are
  templates; read the columns of the table and of the `dest` reference from the schema, don't
  hard-code them) and test the migration on a database copy that has releases.
- **Tests:** compare per role, as the probe: current objects readable (expected 0 for the readers),
  attributes of the working state readable on the current and on the version, released versions
  readable, the flag switched off (the document disappears), the author unchanged. Then the UI
  flows that use released states.

## Pattern: historic views: further rules (releases, baselines, snapshots)

By default roles belong to the object identity, not to a revision: a role rule (default `history="current"`) gives
the role on every version, so a reader of a released state also reads the working state via the API, and a filter
on an attribute of the historic state ("parts the partner was assigned to at release time") is replaced by the
current state. Since 8.0.0-alpha13.832 (TopLogic #30432/#30433) the engine has the means to do it right; read the
engine articles `access-configuration` §Historic versions and `access-historic-spec` first, and the pattern above.
Additional rules from a second migration:

- **Readers of released states only:** keep their business role on the current container with **Discover only**
  (lists, tiles, `filterPermission` helpers keep working), and give Read through a helper role from an inheritance
  rule with an **anchor step** (`<step attribute="Release#snapshot" inverse="true"/>`: from the version to the
  release referring to exactly it). Add `discover-attributes` for what the lists read on the container. Readers then
  never read the working state.
- **Partner scopes per release** (a partner sees only "his" parts in a release): store the scope at release time in
  a **scope object** (e.g. `Release#partnerScopes` with historic references to the partner's root parts), and let
  the parts reach it via `<any-of>` with a `<referer>` candidate restricted to Read. The assignment is frozen at
  release time, which is what the business usually wants. This is a model change; the migration backfills the scope
  objects of existing releases from their released state.
- **`history="anchored"`** on a role rule: roles taken from the data of the version itself, only for versions an
  anchor covers; never on current objects.
- Role parents default to `history="historic"`: a reader role with a part grant on the container@r reaches every
  part@r; for a fine reader scope the container@r must carry only a helper role without part grant.
- **Fine-grained rights below a versioned container conflict with releases** if they are bound to the identity: a
  part deleted or moved in the working state vanishes from (or wanders into) the release. Resolve parts in the
  version (stored references and composition in revision r, never scripts over the current state), or keep fine
  rights for writers in the working state only.
- **A privileged function does NOT fix historic visibility.** Its result is filtered for Discover of the caller
  (`access-privileged-scripts`), and historic objects are checked like any other. Only computed values (texts,
  numbers, diagram structures) pass; you lose selection, navigation and dialogs.
- Cost: roles on historic versions are computed at check time and kept per interaction, not stored. Store anchor
  references in a link table (default), not in an own column (no index) or generic attribute tables (not navigable
  backwards); the coverage check reports both.
- Use the same access parent (part → area) for the working state and for history. Avoid hybrids (materialized roles
  for the working state plus precomputed attributes for history): two mechanisms drift apart.
- Before "make it privileged" for a read view ask: does the caller hold Discover on every object the function
  returns, and do the attributes the follow-up scripts read suffice? If not, privilege does not help.

## Pattern: keep business roles off the security root

Legacy rule sets often inherit business roles up to the security root, only so that root-checked main tabs
open. On the root such a role holds for every tenant, so it can never get grants on root-parented types
(global master data, accounts) without leaking across tenants.

- Put only the admin role, the generic user role and **helper roles** on the root:
  - one `<TAB>_ACCESS` role per main tab, inherited with `source-role` from where the business role lives; its
    legacy profile contains only the tab view, it gets no object grants;
  - narrow readers for global data that is not for everyone (e.g. `ACCOUNT_READER`: Discover on accounts, Read on
    contacts; `SUPPLIER_READER`). Everything every user may read goes to the generic user role.
- Every other view and function checks its business context (selected tenant, document, release), never the
  root. Inventory the root checks: `securityObject="securityRoot"`, components without a model, privileged
  scripts with security object root, command approval rules.
- **Gatekeeper split of the profiles:** the `<TAB>_ACCESS` profile holds only the main tab, its selection lists and
  the context-free dialogs (create, import, copy of top-level objects); the business role profile holds the views
  that check the selected business object. Then a user sees a tab only if he has the business role somewhere, and
  every action inside checks the role on the selected object.
- **Tabs and security masters:** a tab with a single child delegates its check to that child (engine article
  `access-layouts`); `securityObject="securityRoot"` does not stop that, `isSecurityMaster="true"` does. Tabs
  contributed by engine modules (e.g. an AI chat tab) need a same-path overlay with `isSecurityMaster="true"` to be
  gated by a root role.
- The access roles give **no object grants**: they open UI, the business roles on the objects decide about data.
  Document every access role with what it opens and where it comes from (`templates/roles.md`).

## Pattern: separate "may read" from "may create on"

When the same role means both "is at home in this tenant" (read master data) and "may plan on this type",
inheritance up to the tenant plus a role parent back down forms a circle: the role on one type counts on all.

- Reading: a tenant member helper role (from all business roles) with Read on all tenant master data.
- Creating: the business role on the type only from its own assignment; replace the role parent tenant → type by
  an inheritance rule **filtered** to the admin/member/sysadmin roles (role parents pass all roles, inheritance
  rules can filter). Check Create on the type (`new(T, context: <type>)`).
- Options of the creation dialog: a business data filter ("types where I am assigned"), not `filterPermission`
  (that counts role parents and inherited roles). A direct assignment on a single document must not lift roles
  onto its type; it gets read access to the type via the member role.
- If the creator relied on an automatic self-assignment for rights on his new document: drop it once the type
  assignment covers the document; fallback a privileged creation function if materialized roles are not yet
  available inside the creating transaction.

## Pattern: choosing the role source per type (and when to change the model)

Every type needs exactly one answer to "whose roles decide here". Choose the cheapest mechanism that expresses the
business scope; the configuration stays readable and inference stays fast.

| Mechanism | Cost at write time | Cost at check time | Use when |
|---|---|---|---|
| `<access-parent><container/>` (composition part) | none | one hop, cached | the part has no rights of its own (most parts) |
| `<access-parent>` `<target>` / one-hop `<script>` | none | one hop per check | the deciding object is one stored reference away |
| `<any-of>` with `<referer>`, `<self/>`, `operations` | none | one hop per candidate | several legitimate scopes (working state + release scope, owner + readers of the subject) |
| role parent (`<security-parents>`) | none | transitive lookup | the type has own grants but should also count the roles of another object (root for global data) |
| inheritance rule (materialized) | rows per object × group × role, incremental update | storage lookup | a role must change its *name* on the way (helper roles), or must be filtered (`role=` / `source-role=`) |
| stored scope reference (model change) | as the rule using it | as above | the scope is only reachable by long, computed or non-invertible navigation, or must be frozen at a point in time |

Rules of thumb:
- Prefer access parents over materialized inheritance where the type has no rights of its own. Inheritance rules
  are for deriving **distinct roles** (helper roles), not for copying a role onto every object below a container.
- Keep paths short and **invertible** (stored references, `referers`, `filter`); never `container()` in a script
  step of a role rule (§Performance).
- **Propose a model change** when the right scope is only reachable through computed attributes (rejected in rules),
  through the creator (create revision), through a long chain of containers, or has to be frozen (release time):
  a stored owner reference with `currentUser()` default, a shortcut reference to the scope object (kept up to date
  centrally), or a scope object of a release. Each needs a migration backfill (SKILL step 7b).
- A role parent passes on **all** roles; an inheritance rule can filter. Use the filter when only some roles of the
  parent may count (e.g. only the system admin from the root, only admin/member roles from the tenant).
- One mechanism per type and concern. Hybrids (materialized roles for the working state plus a script for history)
  drift apart.

## Pattern: performance-friendly role rules

The legacy rule set was designed for view checks; object security adds rules, and every rule is evaluated on each
commit and on every full rebuild (`engine-reference.md` §Security storage). Keep it lean from the start and measure
on production-size data before the rollout (SKILL step 6b, `templates/perf.md`).
- **Invertible paths only.** `container()` in a script step makes the rule non-invertible: each relevant change
  rebuilds it completely, inside the user's transaction, plus every inheritance rule using its role as source.
  Rewrite with `referers(<composition reference>)` / `filter(...)`. In a real case two such rules caused 45–54 complete
  rule rebuilds per attribute change; rewritten, 0, and creating a release went from 3.3 s to 1.6 s.
- **No "referenced from" rules over mass data** (journal authors, senders, every contact) only to show names: give
  Discover on accounts and contact names to the generic user role instead and keep the sensitive attributes behind
  Read. In a real case that cut the startup rebuild from about 40 s to 5 s and a
  release from 1.6 s to 0.1 s.
- **Short inheritance chains.** Every inheritance rule with a source role is invalidated with its source; long chains
  of helper roles multiply the work. Derive helper roles directly from the business role where possible.
- **Access parents instead of materialized roles** for parts (no rows, no updates).
- **Measure, don't guess:** time per rule in the full rebuild, and which rules a typical write invalidates
  completely. A changed rule set rebuilds the storage at the next start by itself, so measuring a variant is a
  restart away.

## Pattern: give an AI agent scoped tools instead of `data.read` or `script`

An agent (Albert, MCP/A2A clients) passes **two layers**: the tool access policy (`AiToolAccessService`, tl-ai-core;
roles read **on the security root**: may this person use this tool at all) and then object security (per object).
The generic tools reach everything object security allows: `data.read` (`listInstances`, `getInstance`, `query`,
`present`, search) and especially `script` (arbitrary TL Script, writes via `changeData` with `data.write`). Object
security is deliberately a **superset** of what a role needs ("allow what is possible"), labels and counts are bounded
only by Discover, and during a migration it may not be complete yet. If the agent should only work on the task at
hand, don't grant the generic groups; grant a few **context tools** instead. Proven in production on
8.0.0-alpha13.836; engine articles `ai/security/tool-access-recipes`, `ai/security/data-authorization`,
`ai/security/tool-authorization`.

- **Tools:** TL-Script tools of an own factory in `ToolRegistryService`
  (`<factory name="app-context"><implementation class="com.top_logic.ai.core.tools.registry.ScriptToolFactory">`),
  each `mode="READ"`, with label/description (when to call it, what it returns) and an implementation that only
  calls a function of the function library (`appChatContextOverview(appChatSubject())`). What the agent can read is
  then defined in one reviewable place, the functions.
- **Scope from the application, not from the model:** the context object is the **subject of the chat session**
  (`AgentSession#subject`), set only by the application when it starts the chat
  (`chatStart(chatId: …, subject: $document, text: …)` from a context-menu command). TL Script has no function for
  it; a small Java script function returns it:
  `RunInfoBinding.current()` → `conversationId()` → `AgentExecutionStore.getInstance().findSessionById(id).getSubject()`.
  Tool parameters are plain strings (names, part numbers) searched **within** the scope, never object ids or type
  names; an object outside the scope can't even be addressed.
- **Policy** (`com.top_logic.ai.core.security.AiToolAccessService.config.xml`):
  ```xml
  <tool-access>
    <role name="SecurityStructure.AI_ACCESS">     <!-- helper role on the root, from the business roles -->
      <grants>
        <grant group="model.read"/>
        <grant group="interaction"/>
        <grant group="workspace"/>
        <grant tools="app-context.contextOverview, app-context.contextItem"/>   <!-- by name, no patterns -->
      </grants>
      <denies>                                   <!-- explicit: survives later grants via other roles -->
        <deny group="data.read"/>
        <deny group="data.write"/>
        <deny group="script"/>
        <deny group="egress"/>
        <deny group="model.structure"/>
        <deny group="agent.authoring"/>
      </denies>
    </role>
  </tool-access>
  <baseline/>                                    <!-- nothing for everyone (no element = model.read + data.read for all!) -->
  <background-allowlist><grant group="model.read"/></background-allowlist>   <!-- mandatory once a role is named -->
  <agent-access default="none">
    <role name="SecurityStructure.AI_ACCESS"><grants><grant agents="TL_SingleAgent"/></grants></role>
  </agent-access>
  ```
  Script tools declare no group and are denied until granted by name (or classified in `<tool-groups>`); a tool a
  user later creates in the app is not granted automatically.
- **Narrowing, never widening:** the script tools still run in the user's rights (object arguments are read-checked,
  results pass the read filter). They only restrict what the agent asks for. Widening is a deliberate decision: an
  implementation calling a `<privileged-script>`.
- **Gate the UI too:** the agent's tab is gated by the helper role on the root; an engine-contributed chat tab needs
  a same-path layout overlay with `isSecurityMaster="true"` (engine article `access-layouts`), and the commands that
  start a chat need the role in their profile.
- **Tell the agent:** the system prompt states the boundary ("you only see the context of this chat"), so it does not
  hunt for data it can't get. In an empty chat (no subject) the tools answer "no context" (TL-Script tools can't be
  hidden per run).
- **Exit plan:** document when the boundary may be relaxed (object security complete and tested for the agent's roles
  → move `data.read` from denies to grants, drop the prompt section). Write access (`data.write`, `script`) needs its
  own decision with the approval prompt in mind; unattended runs are capped by `<background-allowlist>`.

## Questions to ask the developer early

- What does "permitted" mean per type: Discover or Read? Especially persons and master data.
- Are there frozen states (releases, baselines, versions) that some roles may read but not the
  working state? Then plan `Pattern: working state vs. released state` early; it changes the roles
  of the working objects.
- Should master data be scoped (mandator, tenant)? Which user assignment provides the scope?
- Which existing role carriers are `without-security` on purpose?
- Which project-specific "security object" helpers (TL Script functions used as `securityObject`)
  should become access parents or role parents?
- What must the API or agent be able to do (read only, or write)? Generic data access for the agent, or only scoped
  context tools (pattern above)?
- Which roles are internal and which external?
- What is the locking granularity for editing? (It often justifies coarser object permissions.)
- Who maintains users, groups and role profiles: technical admins or a role like SYSADMIN?
- Do users need to see their own group memberships (profile page)? Then use an assignment rule
  `Group#members` → helper role with Discover only.

## Pattern: attaching to an object you only received (forwarding) without Write on it

Legacy "keep the effective rights" (G2-style) often leaves Write on objects a recipient only needs to *append* to,
e.g. an invitation recipient forwarding it: the dialog does `$received.add(#redirects, $new)` secured, so the
recipient needs Write on the received object, and with it can change its other attributes via API (shared scope,
expiry, recipient) — a privilege escalation if role rules derive from those attributes. Fix:
- a privileged function `attach(received, new)` with its own operation/command group on the type, security object
  = the received object, granted to the recipient role; it validates the invariants (new not attached yet, scope
  ⊆ received scope, expiry ≤ received expiry) and throws otherwise;
- recipient keeps Read + Create (Create is checked in the business context, e.g. `new(T, context: release)`);
  no Write/Delete; his own created objects he manages via an owner role (stored owner attribute).
Same review for "G2" leftovers in general: every external Write/Create/Delete grant needs a view or script that
uses it; otherwise remove it (seen: externals had Write/Create/Delete on releases without any use).
