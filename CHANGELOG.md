# Changelog

## 0.3.0

- `read#ScriptSource` gains the out parameter `notes` (a list of texts a source says about its rows), and
  `run#UserScript` answers them as `readNotes`: every input's notes in input order, the first 20, empty when there are
  none. A value that is not a list is no notes. Scheduled deployments are unchanged.
- A sort has one fixed order: over numbers and text together, and over lists. Blank values are empty in a sort, a min and a
  max.

## 0.2.5

- `deliver#ScriptEmail` takes `bodyParameters`, a Map of extra values for the email template's screen, which reads them
  as `applicationValues`. They never become context names of their own, so they cannot change who or what is sent.
- `deliver#ScriptEmail` fails with "Not sent to ..." and the reason when no mail server took the email (no SMTP host set
  up, or the server refused it). It used to answer "Sent to ...".

## 0.2.3

- A saved script's text lives in a file, not the `scriptBody` column (`text-long`, 4,095 characters on MySQL): one file
  per script under `moqui.jexl.script.location` (default `dbresource://jexl/scripts`), named by the new
  `UserScript.scriptLocation`. A `dbresource://` file keeps every version, with its date and user. `store#UserScript`
  writes the file (a new version only when the text changed) and leaves the column empty. Every reader goes through
  `org.moqui.jexl.script.ScriptBodyStore.read`. A row with no location (seed data, or saved before files) still reads
  from its column, and moves to a file on its next save.
- `scriptBody` is no longer not-null. Moqui never relaxes an existing column, so on a database made before, run
  `ALTER TABLE USER_SCRIPT MODIFY SCRIPT_BODY VARCHAR(4095) NULL` (MySQL) or the equivalent before saving a script.
- `scriptLocation` is a core field, so `ownerFields` cannot set it. A read refuses a location outside the base.

## 0.2.2

- `store#UserScript` and `store#UserScriptDeployment` take `ownerFields`: fields the application added with
  `extend-entity` (an owner or organization field). A core field of the component is refused there. A run record
  (`UserScriptRun`) copies the extended fields it shares with its deployment. An existing record's owner fields never
  change (a stored empty value included), and the setting `jexl_owner_fields_service` names an application service
  called on every store, create or update, with the record's effective owner values, so the application approves that
  the caller acts for that owner.
- The setting `jexl_owner_check_service` names an application service asked at every run whether the owner may still
  run the deployment (for example, still a member of its organization); a problem is `OWNER_LOST`, switched off.
- Unset, `jexl_deployment_check_seconds` follows Moqui's scheduler switch: with `scheduled_job_check_time` 0 the
  deployment scheduler does not start (a set value still wins).
- The hourly run-record prune goes by the wall clock (the time records are stamped with), not the scan's own time.

## 0.2.1

- `read#ScriptSource` gains `userScriptId` and `ownerKey`, and `run#UserScript` gains `ownerKey` (the lane key, passed to
  sources): a source runs as the owner in a fresh context, so it needs to know which script and scope it reads for.
- Dates reach a script as ISO-8601 instants (`2026-11-20T10:00:00Z`), the same form as `input.run.date`, not
  server-local text.
- A run that cannot be recorded no longer stops the rest of a scheduler pass.
- `UserScriptRun.readCountsJson` is `text-long` (many long input names overflowed `text-medium`). Existing tables keep
  their column type until altered by hand.

## 0.2.0

A complete user-scripts feature for any Moqui application. Breaking changes from the first published commit
(0b2b867, which was labelled 1.0.0 but had no adopters; the component stays 0.x until its contract has run in
production):

- **Entities moved to `jexl.script`** (`jexl.script.UserScript`, `UserScriptDeployment`, ...). Moqui never applies
  entity filters to `moqui.*` entities, so the old `moqui.jexl` package could not be scoped by owner.
- **Deliveries are child rows** (`jexl.script.UserScriptDeploymentDelivery`); `UserScriptDeployment.deliveryServiceName`
  is gone. `store#UserScriptDeployment` takes `deliveries` (a list), or `deliveryServiceName` for one.
- **Deployments have an owner** (`ownerUserId`, required): reads and deliveries run as the owner, re-checked at every
  run (`OWNER_LOST` switches the deployment off). Only the owner runs a deployment by hand.
- **The delivery interface changed**: in `scriptDeployment`, `delivery`, `scriptResult` (now the result contract
  `{summary, files, data}`), `files` (rendered CSV), `scriptRunId`; out `outcome`, `message`.
- **Run statuses renamed**: `DELIVERED` → `OK`, `NOTHING_TO_DELIVER` → `NOTHING_TO_SEND`, `NOT_DELIVERED` →
  `DELIVERY_FAILED`; new: `HELD`, `DISABLED`, `OWNER_LOST`, `READ_ERROR`, `READ_NOT_ALLOWED`, `READ_TOO_LARGE`,
  `RESULT_INVALID`, `DELIVERY_PARTIAL`, `STUCK`.
- **Settings renamed to one prefix**: `script_busy_service` → `jexl_busy_service`, `script_hold_heap_percent` →
  `jexl_hold_heap_percent`, `script_hold_cpu_percent` → `jexl_hold_cpu_percent`, `script_max_wait_minutes` →
  `jexl_max_wait_minutes`, `script_deployment_check_seconds` → `jexl_deployment_check_seconds`.
- **Limits are named profiles** (`ScriptProfiles`); `ScriptSupervisor.LIMITS` and the `MAX_*` constants are gone.
  `ScriptSupervisor.parseInputJson` takes the profile.

Added: the script lane (owner slots, queue, holds, kill switch `set#UserScriptsEnabled`, stuck runs), the memory check,
the read step with the built-in entity source (`JEXL_READABLE`) and source plug-ins (`read#ScriptSource`,
`store#ScriptSource`), the result contract and CSV rendering, run records (`jexl.script.UserScriptRun`) with retention,
the email and notification deliveries, `fn:push`, the Tools screens, and the `JEXL_*` authorization groups.
