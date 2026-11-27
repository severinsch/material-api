-- Weight per variant and sleeping places per kit, for packing (T-22). Both are optional; NULL means unknown or, for
-- sleeping places, that the kit isn't a tent. The API validates first; these checks are a backstop.

-- In grams, so that no floats are stored. Variants are what differs in weight (ropes of 10 and 20 m).
ALTER TABLE material_variants ADD COLUMN weight_grams INTEGER
    CONSTRAINT material_variants_weight_grams_check CHECK (weight_grams BETWEEN 1 AND 1000000);

-- Normal and tight (e.g. Wölflinge, or stacked); a missing tight number counts as the normal one.
ALTER TABLE kits
    ADD COLUMN sleeping_places       INTEGER CONSTRAINT kits_sleeping_places_check CHECK (sleeping_places BETWEEN 1 AND 1000),
    ADD COLUMN sleeping_places_tight INTEGER,
    ADD CONSTRAINT kits_sleeping_places_tight_check CHECK (
        sleeping_places_tight IS NULL
            OR (sleeping_places IS NOT NULL AND sleeping_places_tight BETWEEN sleeping_places AND 1000));
