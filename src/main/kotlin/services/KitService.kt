package services

import api.Kit
import api.KitGroup
import api.KitGroupAmount
import api.KitGroupOption
import api.NewKit
import database.Db
import database.TenantId
import database.KitGroupAmounts
import database.KitGroupOptions
import database.KitGroups
import database.Kits
import database.Materials
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.*
import kotlin.uuid.Uuid

class KitService(private val db: Db) {

    suspend fun getAll(tenant: TenantId): List<Kit> = db.tenantQuery(tenant) { findWhere { Op.TRUE } }

    suspend fun get(tenant: TenantId, id: Uuid): Kit = db.tenantQuery(tenant) { find(id) }

    suspend fun create(tenant: TenantId, kit: NewKit): Kit = db.tenantQuery(tenant) {
        requireOptionMaterials(kit)
        val id = Kits.insertAndGetId {
            it.fillKit(kit)
        }
        insertGroups(id, kit)
        find(id.value)
    }

    /** Replaces the kit including all of its groups, which are recreated. */
    suspend fun update(tenant: TenantId, id: Uuid, kit: NewKit): Kit = db.tenantQuery(tenant) {
        requireOptionMaterials(kit)
        val updated = Kits.update({ Kits.id eq id }) {
            it.fillKit(kit)
        }
        if (updated == 0) notFound("Dieses Set")
        KitGroups.deleteWhere { kitId eq id }
        insertGroups(EntityID(id, Kits), kit)
        find(id)
    }

    suspend fun delete(tenant: TenantId, id: Uuid) = db.tenantQuery(tenant) {
        if (Kits.deleteWhere { Kits.id eq id } == 0) notFound("Dieses Set")
    }

    /** Rejects unknown materials and variants, and variants that don't belong to the option's material. */
    private fun requireOptionMaterials(kit: NewKit) {
        val options = kit.groups.flatMap { it.options }
        requireMaterials(options.map { it.materialId }.toSet())
        val variantMaterials = requireVariants(options.mapNotNull { it.variantId }.toSet())
        options.firstOrNull { it.variantId != null && variantMaterials[it.variantId] != it.materialId }?.let {
            // E.g. merged into another material meanwhile.
            val material = Materials.select(Materials.name).where { Materials.id eq it.materialId }.single()
            invalid("${variantName(it.variantId!!)} gehört nicht zum Material ${material[Materials.name]}. $RELOAD")
        }
    }

    private fun insertGroups(kitId: EntityID<Uuid>, kit: NewKit) = kit.groups.forEachIndexed { index, group ->
        val groupId = KitGroups.insertAndGetId {
            it[KitGroups.kitId] = kitId
            it[position] = index
            it[name] = group.name
        }
        KitGroupAmounts.batchInsert(group.amounts.withIndex()) { (position, amount) ->
            this[KitGroupAmounts.groupId] = groupId
            this[KitGroupAmounts.position] = position
            this[KitGroupAmounts.label] = amount.label
            this[KitGroupAmounts.requiredUnits] = amount.requiredUnits
        }
        KitGroupOptions.batchInsert(group.options) { option ->
            this[KitGroupOptions.groupId] = groupId
            this[KitGroupOptions.materialId] = option.materialId
            this[KitGroupOptions.variantId] = option.variantId
            this[KitGroupOptions.unitValue] = option.unitValue
            this[KitGroupOptions.priority] = option.priority
        }
    }

    private fun UpdateBuilder<*>.fillKit(kit: NewKit) {
        this[Kits.name] = kit.name
        this[Kits.description] = kit.description
        this[Kits.sleepingPlaces] = kit.sleepingPlaces
        this[Kits.sleepingPlacesTight] = kit.sleepingPlacesTight
    }

    private fun find(id: Uuid): Kit = findWhere { Kits.id eq id }.singleOrNull() ?: notFound("Dieses Set")

    private fun findWhere(predicate: () -> Op<Boolean>): List<Kit> {
        val kitRows = Kits.selectAll().where(predicate).orderBy(Kits.name).toList()
        val groupRows = KitGroups.selectAll()
            .where { KitGroups.kitId inList kitRows.map { it[Kits.id] } }
            .orderBy(KitGroups.position)
            .toList()
        val groupIds = groupRows.map { it[KitGroups.id] }
        val amountsByGroup = KitGroupAmounts
            .selectAll()
            .where { KitGroupAmounts.groupId inList groupIds }
            .orderBy(KitGroupAmounts.position)
            .groupBy({ it[KitGroupAmounts.groupId].value }) {
                KitGroupAmount(label = it[KitGroupAmounts.label], requiredUnits = it[KitGroupAmounts.requiredUnits])
            }
        val optionsByGroup = KitGroupOptions
            .selectAll()
            .where { KitGroupOptions.groupId inList groupIds }
            .orderBy(
                KitGroupOptions.priority to SortOrder.ASC,
                KitGroupOptions.materialId to SortOrder.ASC,
                KitGroupOptions.variantId to SortOrder.ASC_NULLS_FIRST
            )
            .groupBy({ it[KitGroupOptions.groupId].value }) {
                KitGroupOption(
                    materialId = it[KitGroupOptions.materialId].value,
                    variantId = it[KitGroupOptions.variantId]?.value,
                    unitValue = it[KitGroupOptions.unitValue],
                    priority = it[KitGroupOptions.priority]
                )
            }
        val groupsByKit = groupRows.groupBy({ it[KitGroups.kitId].value }) {
            KitGroup(
                name = it[KitGroups.name],
                amounts = amountsByGroup[it[KitGroups.id].value].orEmpty(),
                options = optionsByGroup[it[KitGroups.id].value].orEmpty()
            )
        }
        return kitRows.map {
            Kit(
                id = it[Kits.id].value,
                name = it[Kits.name],
                description = it[Kits.description],
                sleepingPlaces = it[Kits.sleepingPlaces],
                sleepingPlacesTight = it[Kits.sleepingPlacesTight],
                groups = groupsByKit[it[Kits.id].value].orEmpty()
            )
        }
    }
}
