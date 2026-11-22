# Plan: Schnellerfassung (T-3)

A fast way to enter the real inventory the first time, instead of creating materials one by one through the material
dialog and then adding items on each material's page. The design was settled with the owner on 2026-11-22 using
standalone mockups (`fe:src/routes/[tenant]/mockups/schnellerfassung`, removed when this is built); the decisions are
in TODO.md under T-3. The previous plan (T-7 Aufgaben) is done; see git history.

Status: `[ ]` open, `[x]` done. `api:` = this repo, `fe:` = `~/projects/material-frontend`.

---

## 1. Behaviour

- **One entry = one row:** a name, a count, bulk ("Menge") or individual ("Einzeln"), the numbers of individual
  items, a category. It is saved at once as a normal change of the inventory; there is no session, draft or apply
  step, and no locking. Several people can enter at the same time, and normal edits stay possible.
- **Where:** the storage location and the place within it (free text, `location_detail`) are set once at the top
  (one collapsed line) and apply to every following entry until changed.
- **New or existing:** if the name matches an existing material, the entry adds to it; otherwise it creates one.
  - Bulk: the count is added to the stock ("Heringe 80 → 120").
  - Individual: new items with the given identifiers.
  - New material: bulk with that stock, or individual with those items; category from the entry.
  - The material's kind and category win for existing materials (toggle and category locked in the UI).
- **Numbers of individual items:** automatic (1, 2, 3 … or, for an existing material, after its highest number,
  e.g. K09 after K08), or chosen: a list in the line, or the grid editor (tap free numbers, existing ones crossed
  out, plus a field for other labels like "Rot").
- **Desktop:** one smart input line (see §4.1), with a switch to plain fields that interpret nothing. Name
  suggestions while typing ("plane" → Kohtenplane), the category field next to the save button, a fixed-height
  status line ("Heringe: Bestand 80 → 120", "Neues Material „Gaskocher“", or what's wrong), Enter saves.
- **Phone:** steps: Was? (name with suggestions) → Menge oder einzeln? (new materials only) → Wie viele? (with the
  numbers, "andere Nummern" opens the grid) → Kategorie (new materials only) → Speichern. One fixed button at the
  bottom (Weiter / Speichern).
- **History:** one quiet line "Zuletzt: Gaskocher 1–5 · rückgängig" plus a collapsed "Verlauf (n)" with edit (opens
  the normal material dialog) and undo per entry.
- **Who:** editors (`EDIT`), like creating materials.

## 2. Decisions made while planning (owner may veto in review)

1. **The history is local:** only this device's entries since the page was opened, kept in memory. No shared
   "entered by everyone" list (the mockup's "Anna" rows), so no new table. What others enter shows up in
   suggestions and counts after the next save or reload. Reason: the shared list needs a stored log of entries,
   and with about one or two people entering at once its value is small.
2. **The client decides new vs. existing, explicitly** (review #1): it matches the name case-insensitively
   against the display names of the variants ("Heringe", "Seil 15 m") and shows the result; the request then
   carries either the `variantId` to add to, or a name for a new material. The server matches nothing. If someone
   else created the name meanwhile, the existing unique constraint answers 409 ("gibt es schon"), the client
   reloads, the line now says "adds to", and the user saves again. No advisory lock, no second copy of the rule.
3. **Names of materials with named variants** are matched by variant display name only ("Seil 15 m"); the bare
   material name ("Seil") shows "Welche?" with the variants as suggestions, also when there is only one named
   variant (review #6). No variant creation in quick entry.
4. **Archived materials** aren't suggested or matched by the client; a name of one shows "ist archiviert" (names
   are unique). The API doesn't refuse adding to an archived variant, like elsewhere.
5. **Kind mismatch** for an existing variant is the existing `requireVariant` 400 ("… wird nicht einzeln
   erfasst."); the client prevents it by locking the toggle.
6. **Existing bulk stock** keeps its storage location and place; only if it has none yet, the current ones are set.
   (Bulk stock has one location per variant, DB-3.) The status line doesn't mention it (owner: clutter). Undo
   doesn't reset a location the entry filled in.
7. **New items** get condition GOOD (the item dialog's default), status ACTIVE, and the current location and place.
   Rule tasks of the material are created for them, as in `ItemService.createAll`.
8. **The client sends explicit identifiers** for individual entries (it shows them anyway); the server only checks
   them. If someone took one meanwhile, the usual "K09 gibt es schon." 409 comes back and the client reloads the
   material's items, so the next suggestion is right.
9. **Undo** reverses exactly one entry through a stateless endpoint, given what the save response returned: a
   created material is deleted with its new items, added stock is subtracted, added items are deleted (with their
   open rule tasks, like deleting an item). It is refused (409) if that's no longer possible: a created bulk
   material's stock isn't exactly the entry's count any more (later entries added to it: "undo those first"); a
   created material got other items, purchases, loans or kit uses; the stock would drop below what's lent out; an
   item was lent out or has a damage report. No time limit. The server checks that the ids belong together
   (review #3).
10. **Limits:** count 1–9999 for bulk, at most 100 items per entry (`ItemService.MAX_BATCH`).
11. **Entry point:** a "Schnellerfassung" button on the material list next to "Material anlegen" (editors), and in
    the empty state of the list ("Noch keine Materialien. Mit der Schnellerfassung geht das Erfassen schneller.").
12. **Desktop mode** (line or fields) is remembered per browser in localStorage.
13. **Category** of the entry carries over from the last new material; it starts empty. Suggestions come from the
    existing categories (`#lib/categories.ts`, the same as the material dialog), as a dropdown under the field on
    desktop and as chips on the phone.

## 3. API

No schema change.

### 3.1 `POST /tenants/{tenantId}/quick-entries`

Request (`NewQuickEntry`):

```
variantId: Uuid?                    // add to this variant, or
name: TrimmedString?                // create a material of this name (exactly one of the two)
trackingType: BULK | INDIVIDUAL     // must match the variant's (requireVariant)
count: Int?                         // BULK: 1–9999
identifiers: List<TrimmedString>?   // INDIVIDUAL: 1–100, each max 100, no duplicates
category: TrimmedString?            // only for a new material
storageLocationId: Uuid?
locationDetail: TrimmedString?      // max 255
```

Response (`QuickEntryResult`): `material: Material` (current state), `variantId`, `created: Boolean`,
`count: Int`, `itemIds: List<Uuid>`. The client shows the history from it and sends parts of it back for undo.

Service (`QuickEntryService`), in one transaction: validate the shape (400); `requireLocation`; then

- existing (`variantId`): `requireVariant(variantId, trackingType)`. Bulk: `UPDATE bulk_stock SET
  quantity_available = quantity_available + :count` (atomic), location/place if empty. Individual: item creation
  shared with `ItemService.createAll` (same checks, identifier clash 409, rule tasks).
- new (`name`): insert the material with one unnamed variant and the category, then its stock or items. A taken
  name is the existing `materials_name_key` 409.

### 3.2 `POST /tenants/{tenantId}/quick-entries/undo`

Request: `QuickEntryUndo { variantId, created, count, itemIds }` (from the result). The material is taken from
the variant; every item must belong to that variant (else 400), at most 100. Route needs `EDIT`.

- `created` and BULK: refuse unless the stock is exactly `count` (later entries added to it); delete the material
  (a history foreign key → 409 as in the normal delete).
- `created` and INDIVIDUAL: refuse if the material has items other than `itemIds`; delete those items (open rule
  tasks with them), then the material.
- existing BULK: lock the stock; refuse if `available − count` < lent out; subtract.
- existing INDIVIDUAL: refuse if an item is on loan or has history; delete them as `ItemService.delete` does.
- Unknown variant → 404 with the usual "gibt es nicht mehr" message.

### 3.3 Tests (`QuickEntryTest`)

New bulk; new individual; existing bulk adds (two adds sum up); existing individual adds items and creates rule
tasks; taken name → 409; kind mismatch → 400; identifier clash → 409; location of existing stock set only when
empty; undo for each case and its refusals (later additions, lent out, items of another variant); viewer → 403;
another tenant's ids → not found. OpenAPI regenerated (`UPDATE_OPENAPI=1 ./gradlew clean test`).

## 4. Frontend

### 4.1 `fe:src/lib/quick-entry.ts` (+ tests)

Pure functions, ported from the mockup (`mock.svelte.ts`) with unit tests for every rule:

- `parseLine(line)`, reading from the outside in:
  1. A number at the start followed by a space is the count (`40 Heringe`, `40x`, `40 Stk.`).
  2. `einzeln` / `nummeriert` as the last word: individual.
  3. Before that, a list of labels if marked as one: it starts with `#` or `Nr.` (`#7`, `#1-5, 7-9`,
     `#1-10, Rot`), or it is a range of labels with letters (`K13-K15`, `K13-15`). Plain numbers at the end stay
     in the name, so decimals and sizes are safe (`Spanngurt 2,5`, `Isomatte 180-200`, `Seil 15 m`; review #5).
     An unreadable marked list (`#K12-K10`) is an error, not part of the name.
  4. Or `ab K01`: individual, numbered from there.
  5. The rest is the name; no count means 1. Count and list disagreeing is an error.
  Returns the name's position in the line, so a suggestion replaces only the name.
- `parseList`, `compactList` (a run continues while counting up gives the next label: "1–12", "K08–K12").
- `matchMaterial(materials, name)` → existing variant, new, "which variant?", archived, or ambiguous (decisions
  2–4), `similarMaterials(materials, name)` (variant display names containing the text, from two letters,
  archived excluded).
- `autoIdentifiers(existingIdentifiers, start, count)` using `nextIdentifier` / `numberedIdentifiers`.

### 4.2 Page `fe:src/routes/[tenant]/materials/quick/` ("Schnellerfassung")

- `+page.ts`: materials, items, storage locations (existing API calls). The entry button is only shown to editors;
  viewers who open the URL get the API's 403 on saving.
- `+page.svelte`: title, `QuickHere`, then desktop (`QuickLine` / `QuickFields` with the mode switch) or phone
  (`QuickSteps`) by `MediaQuery('(width >= 48rem)')`, then `QuickHistory`. After a save, the material and items
  are updated from the response; after a 409, materials and items are reloaded.

### 4.3 Components `fe:src/lib/components/quick-entry/`

Ported from the mockup, cleaned up:

- `QuickHere`: the collapsed location line (location select, place input).
- `QuickLine`: the smart line, the fixed chip row (count, name, `KindToggle`, `NumbersButton`), the category field
  next to Speichern, the info popover with the syntax, `NameSuggestions`, `QuickStatus`. Alt+E toggles the kind.
  Numbers chosen in the grid are written back into the line, which stays the single source.
- `QuickFields`: plain fields (name with suggestions, count, kind, numbers, category, Speichern) in one grid row,
  hidden slots keep their space.
- `QuickSteps`: the phone steps.
- `KindToggle`, `NumberGrid` (grid + other labels), `NumbersButton` (chip + popover with the grid),
  `NameSuggestions` (dropdown, ↓/↑, Enter/Tab picks, Escape closes), `CategoryField` (input + suggestions),
  `QuickStatus` (one line), `QuickHistory` (last entry + collapsed list, edit opens `MaterialDialog`, undo).
- Keys: Enter saves; it picks a suggestion only when one was highlighted with ↓/↑. No Alt+E (a browser shortcut;
  the toggle and "einzeln" cover it).
- The history line shows the response ("Heringe +40 → 120"), not the prediction. Auto-numbering uses the items
  of the matched variant.
- The entry button and empty state on `fe:src/routes/[tenant]/+page.svelte`.
- Remove `fe:src/routes/[tenant]/mockups/`.

## 5. Review (2026-11-22)

An independent review found: server-side name matching duplicated the client's and needed a lock (→ decision 2:
the client sends the variant id); undo of a created bulk material would swallow later additions (→ refused);
undo ids weren't cross-checked (→ checked); a material with one named variant was unreachable by its bare name
(→ "Welche?"); commas and ranges clash with decimals and sizes (→ plain numbers need `#`); Alt+E is a browser
shortcut (→ dropped). Not taken: showing "bleibt in Regal A" in the status line (the owner called that clutter).

## 6. Steps

- [x] api: `QuickEntryService`, models, routes, item creation shared with `ItemService`; tests; OpenAPI.
- [x] fe: `npm run api:generate`; `quick-entry.ts` with tests.
- [x] fe: components and page; entry button; remove the mockup.
- [x] Browser pass (desktop and DevTools phone mode), `npm run check`, lint, tests.
- [x] Docs: README ("Quick entry"), REVIEW.md progress log, TODO T-3.
