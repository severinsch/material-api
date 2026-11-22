package services

import api.*
import database.*
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.*
import kotlin.uuid.Uuid

/**
 * The quick entry (Schnellerfassung): entering an inventory the first time, one row at a time. Each entry either adds
 * to a variant the client chose or creates a material; the server matches no names (the client shows what an entry
 * does, so it says which). Adding to bulk stock is relative, so entries of several people sum up.
 */
class QuickEntryService(private val db: Db) {

    private val materials = MaterialService(db)
    private val items = ItemService(db)

    private companion object {
        const val CHANGED = "Das wurde inzwischen weiter verwendet und kann nicht mehr rückgängig gemacht werden."
        const val LATER_ENTRIES =
            "Zu diesem Material kam inzwischen noch etwas dazu. Mache zuerst die späteren Einträge rückgängig."
    }

    suspend fun add(tenant: TenantId, entry: NewQuickEntry): QuickEntryResult = db.tenantQuery(tenant) {
        requireLocation(entry.storageLocationId)
        val variantId = entry.variantId
        if (variantId == null) create(tenant, entry) else addTo(tenant, variantId, entry)
    }

    private fun create(tenant: TenantId, entry: NewQuickEntry): QuickEntryResult {
        val name = entry.name!!
        val material = when (entry.trackingType) {
            MaterialTrackingType.BULK -> materials.insert(
                NewBulkMaterial(
                    name,
                    entry.category,
                    variants = listOf(
                        NewBulkVariant(
                            availableCount = entry.count!!,
                            storageLocationId = entry.storageLocationId,
                            locationDetail = entry.locationDetail
                        )
                    )
                )
            )

            MaterialTrackingType.INDIVIDUAL ->
                materials.insert(NewIndividualMaterial(name, entry.category, variants = listOf(NewIndividualVariant())))
        }
        val variantId = material.variants().single()
        val itemIds = insertItems(tenant, variantId, entry)
        return QuickEntryResult(materials.find(material.id), variantId, created = true, entry.addedCount, itemIds)
    }

    private fun addTo(tenant: TenantId, variantId: Uuid, entry: NewQuickEntry): QuickEntryResult {
        val materialId = requireVariant(variantId, entry.trackingType)
        if (entry.trackingType == MaterialTrackingType.BULK) {
            // Like purchases and the material dialog, which read the stock under this lock and write it back.
            lockStock(variantId)
            BulkStock.update({ BulkStock.variantId eq variantId }) {
                it[quantityAvailable] = quantityAvailable + entry.count!!
            }
            // Stock without a place yet gets the one it was found at; otherwise it stays where it is.
            if (entry.storageLocationId != null) {
                BulkStock.update({ (BulkStock.variantId eq variantId) and BulkStock.storageLocationId.isNull() }) {
                    it[storageLocationId] = entry.storageLocationId
                    it[locationDetail] = entry.locationDetail
                }
            }
        }
        val itemIds = insertItems(tenant, variantId, entry)
        return QuickEntryResult(materials.find(materialId), variantId, created = false, entry.addedCount, itemIds)
    }

    private fun insertItems(tenant: TenantId, variantId: Uuid, entry: NewQuickEntry): List<Uuid> {
        val identifiers = entry.identifiers ?: return emptyList()
        return items.insertAll(tenant, identifiers.map {
            NewIndividualItem(
                variantId,
                it,
                ItemCondition.GOOD,
                storageLocationId = entry.storageLocationId,
                locationDetail = entry.locationDetail
            )
        })
    }

    /**
     * Undoes one entry: deletes a created material with its items, or takes the added stock or items away again.
     * Refused when that would lose something that happened since (later entries, loans, damage reports, purchases).
     * It trusts the entry's result as sent; a stock edited by hand since (e.g. a recount) isn't detected, and undo
     * then subtracts from the new value.
     */
    suspend fun undo(tenant: TenantId, undo: QuickEntryUndo) = db.tenantQuery(tenant) {
        val variant = MaterialVariants.select(MaterialVariants.materialId, MaterialVariants.trackingType)
            .where { MaterialVariants.id eq undo.variantId }
            .singleOrNull()
            ?: notFound("Dieses Material")
        val materialId = variant[MaterialVariants.materialId].value
        materials.lockMaterial(materialId)
        when (variant[MaterialVariants.trackingType]) {
            MaterialTrackingType.BULK -> undoStock(undo, materialId)
            MaterialTrackingType.INDIVIDUAL -> undoItems(undo, materialId)
        }
    }

    private fun undoStock(undo: QuickEntryUndo, materialId: Uuid) {
        if (undo.itemIds.isNotEmpty()) invalid("Was nach Menge erfasst wird, hat keine Gegenstände.")
        val available = lockStock(undo.variantId)
        if (undo.created) {
            val variants = MaterialVariants.selectAll().where { MaterialVariants.materialId eq materialId }.count()
            val damaged = BulkStock.select(BulkStock.quantityDamaged).where { BulkStock.variantId eq undo.variantId }
                .single()[BulkStock.quantityDamaged]
            if (variants > 1 || available != undo.count || damaged > 0) conflict(LATER_ENTRIES)
            // Purchases, loans or kits referencing it meanwhile: the foreign keys refuse (409, as for any delete).
            Materials.deleteWhere { Materials.id eq materialId }
        } else {
            if (available - undo.count < loanedCount(undo.variantId)) conflict(CHANGED)
            BulkStock.update({ BulkStock.variantId eq undo.variantId }) {
                it[quantityAvailable] = quantityAvailable - undo.count
            }
        }
    }

    private fun undoItems(undo: QuickEntryUndo, materialId: Uuid) {
        if (undo.itemIds.isEmpty()) invalid("Es wurden keine Gegenstände angegeben.")
        val found = IndividualItems.select(IndividualItems.id, IndividualItems.variantId)
            .where { IndividualItems.id inList undo.itemIds }
            .associate { it[IndividualItems.id].value to it[IndividualItems.variantId].value }
        if (found.values.any { it != undo.variantId }) invalid("Die Gegenstände gehören nicht zu diesem Material.")
        if (found.size < undo.itemIds.distinct().size) conflict("Ein Gegenstand dieser Erfassung wurde inzwischen gelöscht.")
        val lent = !LoanLines.select(LoanLines.id).where { LoanLines.individualItemId inList undo.itemIds }.empty()
        val damaged =
            !DamageReports.select(DamageReports.id).where { DamageReports.individualItemId inList undo.itemIds }.empty()
        if (lent || damaged) conflict(CHANGED)
        if (undo.created) {
            val others = IndividualItems.innerJoin(MaterialVariants)
                .select(IndividualItems.id)
                .where { (MaterialVariants.materialId eq materialId) and (IndividualItems.id notInList undo.itemIds) }
            if (!others.empty()) conflict(LATER_ENTRIES)
        }
        items.deleteAll(undo.itemIds)
        if (undo.created) Materials.deleteWhere { Materials.id eq materialId }
    }

    private val NewQuickEntry.addedCount get() = count ?: identifiers!!.size

    private fun Material.variants(): List<Uuid> = when (this) {
        is BulkMaterial -> variants.map { it.id }
        is IndividualMaterial -> variants.map { it.id }
    }
}
