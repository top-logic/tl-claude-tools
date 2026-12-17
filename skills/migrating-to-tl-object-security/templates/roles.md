# Access concept of <APP>: roles, helper roles and rights

<!--
Role documentation for business, operations and developers. Write it in the language of the business side.
Keep it in step with the configuration: update it with every decision that changes what a role may do
(SKILL.md working agreement). Describe what the configuration DOES, not the plan. Reference decisions (D#) where
a reader may ask "why".
-->

Describes how a user gets a role, on which objects he holds it, which UI it opens and which object rights follow.
Diagrams: `<diagram folder>` (section 10).

## 1. Two levels of access

**UI (views and commands).** Whether a tab, tile, dialog or button is shown and executable is decided by the
**role profile**: per role, which views it sees and which command groups (Read, Write, Create, Delete, Export, …)
it may run there. The check always runs against a **security object**: the user needs the role *on that object*
(e.g. the selected document or tenant; default: the security root).

**Object security (data).** Which objects a user may discover, read, change, create or delete, everywhere: in
views, scripts, exports, the REST API and AI agents. Deny by default; grants per type: "role R may do operation O
on objects of type T".

| Operation | Meaning |
|---|---|
| Discover | object exists and is shown with its label (option lists, references); attributes stay hidden |
| Read | read the object with all attributes |
| Write | change the object; for compositions also create and delete parts |
| Create | create an object of this type (checked in the context it is created in) |
| Delete | delete the object |
| business operations | <custom command groups, e.g. import, export, invite> |

## 2. How roles get onto objects

1. **Assignment:** <where users/groups are entered on business objects>.
2. **Inheritance:** <along which relations roles are passed on; filtered or renamed into helper roles>.
3. **Role parent:** <which types count the roles of another object>.
4. **Composition (access parent container):** <which parts are checked against their container>.
5. **Access parent with several candidates (any-of):** <if used>.
6. **Released states (anchor steps):** <if used>.

**Creating in a context:** <per top-level type, the object Create is checked on>.

**The security root** carries <only admin, generic user role and helper roles | …>. Global objects checked against
the root: <list>.

## 3. Helper roles

Helper roles are never assigned by hand; they arise from the business roles.

### 3.1 Access roles (`*_ACCESS`) for the UI

| Access role | opens | derived from |
|---|---|---|
| | | |

Access roles give **no object rights**.

### 3.2 Reader roles on the root

| Helper role | right | derived from |
|---|---|---|
| | | |

### 3.3 Helper roles on business objects

| Helper role | on | right | derived from |
|---|---|---|---|
| | | | |

### 3.4 Generic role of all users

<What every logged-in user reads: catalog data, documentation, model metadata, names of persons, …>

## 4. <Role> (repeat per business role, internal roles first, externals last)

### 4.1 How the role is obtained
### 4.2 On which objects
### 4.3 Helper and access roles
### 4.4 UI (tabs, views, commands)
### 4.5 Object rights (per type: Discover / Read / Write / Create / Delete)
### 4.6 Creating, copying, importing (context of the Create check, privileged functions)
### 4.7 Not allowed (explicitly, the boundaries the tests check)

## 9. Privileged functions

| Function | command group / security object | who | why it must see more than the user |
|---|---|---|---|
| | | | |

## 10. Diagrams

<legend, core business object, tenant master data, external roles, persons and groups, privileged functions, root
helper roles>
