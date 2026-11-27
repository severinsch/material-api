# Plan: Gewicht und Schlafplätze (T-22)

Two additions for packing, taken from another Stamm's old spreadsheets ("Zeltberechnung", "Material_Zelttypen_Inventur",
reviewed 2026-11-27; their data isn't imported). The spreadsheet had a weight per material, the total weight of the
selected tents, and sleeping places per tent type (normal and "wö/gestapelt"). Everything else in them was dropped
(TODO.md, "Decided against (2026-11-27)"). The previous plan (T-3 Schnellerfassung) is done; see git history.

Status: `[ ]` open, `[x]` done. `api:` = this repo, `fe:` = `~/projects/material-frontend`.

---

## 1. Behaviour

- **Weight per variant**, optional: "Kohtenplane 2,218 kg", "Seil 10 m 0,8 kg", "Seil 20 m 1,6 kg". A material with
  a single variant shows it as one field of the material ("Gewicht (kg)"); with several variants it is a column of the
  variant list. Entered and shown in kg; empty means unknown.
- **Sleeping places per kit**, optional: "Schlafplätze" (normal) and "Schlafplätze eng" (tight, e.g. Wölflinge or
  stacked), each 1–1000. A kit without sleeping places isn't a tent (Kochkiste, Volleyballnetz) and adds none.
- **Not every tent is a sleeping tent at every camp:** a Jurte can be the kitchen or the material tent. This is
  decided per packing list line: each tent line (a kit with sleeping places) gets a small bed button next to its
  quantity, just the icon while all its tents are for sleeping and "🛏 2/3" otherwise. It opens a menu "Alle zum
  Schlafen" / "2 von 3 zum Schlafen" / … / "Keins zum Schlafen" (with one tent: "Zum Schlafen" / "Nicht zum
  Schlafen"). Every line stays one line. Only tents for sleeping count towards the sleeping places; what is packed
  doesn't change.
- **Packing list:** a summary at the bottom of the "Ausgewählte Sets" card, below the lines whose sleeping use it
  reflects, e.g. "65 Schlafplätze (eng 75) · 272 kg". The tight number is left out where it equals the normal one,
  the sleeping places where they are 0, and the weight where no packed material has one. Materials without a weight
  count as 0 kg and aren't listed. The same summary goes into the printed list's header and the copied text.
- **Kit cards** show the sleeping places next to the description ("4 Schlafplätze (eng 5)"), no weight.
- **Material page:** a quiet line "2,218 kg pro Stück" near the location for a single variant; a "Gewicht" column in
  the variant table otherwise (from `sm` on; hidden on phones).

## 2. Decisions (owner answers 2026-11-27, review findings)

1. **Weight belongs to the variant, not the material:** variants are exactly what differs (rope lengths, Kanister
   10 L / 20 L), and most materials have one unnamed variant, so the UI still looks like a material field. Items of a
   variant all weigh the same; no weight per item.
2. **Stored as integer grams** (`weight_grams`, API `weightGrams`), no floats; the UI converts kg ↔ g (rounded to
   whole grams). Allowed: 1 g to 1000 kg. Owner: kg or g entry are both fine; about 100 g precision is usually
   enough, more doesn't hurt. Entry in kg, like the spreadsheet and how people say it ("2,2 kg").
3. **Pieces taken from "any variant"** count with the heaviest of all the material's variants, since the packing list
   doesn't decide which ones are taken (variants without a weight count as 0). This uses
   the material's variant list, not `need.variantIds`: that list only holds variants that pieces were actually taken
   from, so it is empty when the pieces are missing and would make the weight depend on stock. Owner: fine, the
   differences (ropes) are negligible next to sheets, poles and pegs.
4. **The weight counts all required pieces**, also those missing from the stock: it's the weight of the selection,
   not of what's on the shelf. Owner: yes, keep it simple.
5. **The total is the known part; unknown weights count as 0 and aren't listed.** Owner (2026-11-27, after the
   build): most materials will stay unweighed on purpose because they are light, so an "Ohne Gewicht: …" line (first
   built as a to-do list of what to weigh) would list many materials on every packing list. A Stamm that never
   enters weights sees no weight at all.
6. **Sleeping places don't depend on a kit's choices** ("Ausführungen"). A tent whose capacity changes with a choice
   (Ovaljurte 1er/2er/4er) becomes separate kits. Owner: acceptable, the Ovaljurte is rarely a sleeping tent. The
   tight number is optional, needs the normal one, and is at least as large; a missing tight number counts as the
   normal one in the total.
7. **Not shown** in the material list, the quick entry, loans or the inventory report. No weight on kit cards: it
   would depend on stock and the "ausgeliehen" toggle and look complete when it isn't. No weight limits per box or
   vehicle.
8. **Sleeping use per line, stored as the number of tents *not* for sleeping** (`notSleeping`, default 0), rather
   than a "Schlafzelt" flag on the kit (the same Jurte sleeps people at one camp and is the kitchen at the next) or a
   sleeping count (raising the quantity with + or "Set hinzufügen" would then silently leave the new tent out). It
   isn't part of the key that combines identical lines, since it doesn't change what is packed; combined lines add
   their counts.
9. **No mockups:** fields in existing dialogs, one control per tent line and one summary. Owner, after the build:
   the first version, a select in a second row under every tent line, was too intrusive for how rarely it's needed.
   Compared live with a `ui-variants` switcher against steppers that open from the summary's sleeping places; the
   owner chose the bed badge.

## 3. API

### 3.1 Migration `V8__weights_and_sleeping_places.sql`

```sql
ALTER TABLE material_variants ADD COLUMN weight_grams INTEGER
    CONSTRAINT material_variants_weight_grams_check CHECK (weight_grams BETWEEN 1 AND 1000000);

ALTER TABLE kits
    ADD COLUMN sleeping_places       INTEGER CONSTRAINT kits_sleeping_places_check CHECK (sleeping_places BETWEEN 1 AND 1000),
    ADD COLUMN sleeping_places_tight INTEGER,
    ADD CONSTRAINT kits_sleeping_places_tight_check CHECK (
        sleeping_places_tight IS NULL
            OR (sleeping_places IS NOT NULL AND sleeping_places_tight BETWEEN sleeping_places AND 1000));
```

Adding columns doesn't fire the `updated_at` triggers. The checks are a backstop; the API validates first (400 with a
German message), and an unmapped check violation is a generic 400 anyway (`ErrorHandling.kt`), so no
`constraintMessages` entries.

### 3.2 Models (`api/Models.kt`) and services

- `BulkVariant`, `IndividualVariant`: `weightGrams: Int?`.
- `NewBulkVariant`, `NewIndividualVariant`: `weightGrams: Int? = null`, validated 1…1 000 000 ("Das Gewicht muss
  zwischen 1 g und 1000 kg liegen."). The variant list is a complete replacement, so a client that leaves it out
  clears it; the frontend always sends it.
- `MaterialService`: read and write the column. On update, write a variant's weight only when it changed, like its
  name (`updateVariants`), so saving the material doesn't bump every variant's `updated_at`. Merging moves variants
  as they are, so weights come along. `QuickEntryService` creates variants without weight.
- `Kit`: `sleepingPlaces: Int?`, `sleepingPlacesTight: Int?`. `NewKit`: the same, validated in `init`: each 1…1000,
  tight only with normal ("Für „eng“ braucht das Set auch normale Schlafplätze."), tight ≥ normal ("Eng passen
  mindestens so viele hinein wie normal.").
- `KitService`: read and write both columns.

### 3.3 Tests

- Material: create and update with weights for single and several variants, clearing a weight, out-of-range → 400,
  merge keeps the weights. Fix the positional `BulkVariant`/`IndividualVariant` constructions in `MergeApiTest.kt`.
- Kit: round trip of both numbers, tight without normal → 400, tight < normal → 400, 0 → 400.
- OpenAPI regenerated (`UPDATE_OPENAPI=1 ./gradlew clean test`).

## 4. Frontend

### 4.1 `fe:src/lib/format.ts` (+ tests), next to `formatPrice`

- `formatKg(grams, { total })`: German number format. Pieces with up to 3 decimals ("2,218 kg", "26,5 kg"); totals
  in whole kg from 10 kg on ("272 kg"), with one decimal below ("7,4 kg").
- `kgToGrams(kg: number | null)`: `Math.round(kg * 1000)`, null → null; `gramsToKg` for the form's initial value.

### 4.2 `fe:src/lib/kits/packing.ts` (+ tests)

- `weightOf(needs, weights, variantIds)` (weights by variant id, variant ids by material id): grams. Per need: its
  variant's weight, or for "any variant" the heaviest of the material's variants, times `need.required`; no weight
  counts as 0.
- `PackingLine` gets `notSleeping: number` (0 … quantity, default 0). `parseSelection` reads it from a fifth `*`
  segment and caps it at the quantity; `serializeSelection` writes it only when > 0 (the doc comments describe the
  segment). `combineLines` leaves it out of the key and adds it up. `setQuantity` caps it when lowering; `addCopy` and
  `newLine` start at 0. Old URLs keep working.
- `kitSleepingPlaces(kit)` (a missing tight number is the normal one) and `sleepingPlacesOf(lines)`: `{ normal,
  tight }` of the tents for sleeping, `(quantity − notSleeping) ×` the kit's numbers.
- `packingSummary(places, grams)`: "65 Schlafplätze (eng 75) · 272 kg", shared by the page, the print header and the
  copied text.

### 4.3 Components and pages

- `MaterialDialog.svelte`, field `<Input type="number" min={0.001} max={1000} step={0.001}>` labelled "Gewicht (kg)"
  (the decimal comma works like in the price fields, the page is `lang="de"`):
  - single bulk variant: the stock grid becomes `grid-cols-2 sm:grid-cols-3` (Bestand, Beschädigt, Gewicht; on
    phones the weight wraps to a half-width second row);
  - single individual variant: one half-width field;
  - variant rows from `sm`: one more column, `[1fr_5rem_5rem_5rem_2rem]` for bulk (header row included) and
    `[1fr_5rem_2rem]` for individual (rows from `sm`, cards with labels on phones); check that the dialog is still wide enough;
  - variant cards (phones, location per variant): the weight in the card's grid next to the location fields.
- `KitForm.svelte`: two number fields side by side under the description, "Schlafplätze" and "Schlafplätze eng",
  with the hint "Nur für Zelte; leer lassen, wenn das Set kein Zelt ist. Eng: z. B. für Wölflinge oder dicht belegt
  (leer = wie normal)." The browser checks the rules with `required` and `min`.
- `fe:src/lib/components/SleepingBadge.svelte`: the bed badge with its menu (DropdownMenu radio items, like the
  theme toggle).
- `kits/+page.svelte`: the badge in each tent line next to the quantity; the summary at the bottom of "Ausgewählte Sets"; the summary in the print header and
  `listText()`; sleeping places on the kit cards.
- `materials/[id]/+page.svelte`: the weight line or table column (see §1).
- Fixtures with the generated types gain the new fields (`packing.test.ts`, `allocate.test.ts`,
  `quick-entry.test.ts`, `report.test.ts`, and whatever else `npm run check` finds).

## 5. Review (2026-11-27)

An independent review found: a sleeping *count* per line broke when the quantity is raised (+, "Set hinzufügen") or a
line is copied (→ store `notSleeping`); the plan put it in the combine key and also summed it (→ not in the key);
the heaviest-variant rule used `need.variantIds`, which is empty for missing pieces (→ the material's variants);
stepper plus toggle were two controls for one idea (→ one select); "Ohne Gewicht" would list everything for a Stamm
without weights (→ only with a known weight, by need name, linked); the kit-card weight depended on stock and hid
unknown weights (→ dropped); a fifth count tile on the material page (→ a quiet line); `min="0"` let 0 through
(→ `min={0.001}`); the dialog layout, `MergeApiTest` and the frontend fixtures were unspecified; the DB check let
"tight without normal" through; every save would bump all variants' `updated_at`.

## 6. Steps

- [x] api: migration, models, services, tests; OpenAPI.
- [x] fe: `npm run api:generate`; weight and packing helpers with tests; fixtures (none needed: the generated types
  make the new fields optional).
- [x] fe: material dialog, kit form, kits page (sleeping badge, summary, print, copy, cards), material page.
- [x] Browser pass (desktop and DevTools phone mode), `npm run check`, lint, tests.
- [x] Docs: README (variants: weight; kits: sleeping places), REVIEW.md progress log, TODO T-22.
