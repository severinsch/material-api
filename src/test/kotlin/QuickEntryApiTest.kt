import api.*
import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.http.content.*
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class QuickEntryApiTest {

    private suspend fun HttpClient.enter(entry: NewQuickEntry): QuickEntryResult =
        post("quick-entries") { setBody(entry) }.expect(HttpStatusCode.Created)

    private fun bulk(name: String, count: Int, location: StorageLocation? = null, detail: String? = null) =
        NewQuickEntry(
            name = name,
            trackingType = MaterialTrackingType.BULK,
            count = count,
            category = "Zelte",
            storageLocationId = location?.id,
            locationDetail = detail
        )

    private fun individual(name: String, vararg identifiers: String, location: StorageLocation? = null) =
        NewQuickEntry(
            name = name,
            trackingType = MaterialTrackingType.INDIVIDUAL,
            identifiers = identifiers.toList(),
            storageLocationId = location?.id,
            locationDetail = "Regal links"
        )

    private fun QuickEntryResult.undo() = QuickEntryUndo(variantId, created, count, itemIds)

    private suspend fun HttpClient.undo(undo: QuickEntryUndo) =
        assertEquals(HttpStatusCode.NoContent, post("quick-entries/undo") { setBody(undo) }.status)

    @Test
    fun `creates bulk and individual materials with their stock and items`() = apiTest {
        val keller = createLocation("Keller")
        val heringe = enter(bulk("Heringe", 80, keller, "Kiste 3"))
        assertTrue(heringe.created)
        val material = heringe.material as BulkMaterial
        assertEquals("Zelte", material.category)
        assertEquals(80, material.availableCount)
        assertEquals(keller.id, material.variants.single().location?.id)
        assertEquals("Kiste 3", material.variants.single().locationDetail)

        val kocher = enter(individual("Gaskocher", "1", "2", "3", location = keller))
        assertEquals(3, kocher.count)
        assertEquals(3, kocher.material.availableCount)
        val items: List<IndividualItem> = get("items?materialId=${kocher.material.id}").expect(HttpStatusCode.OK)
        assertEquals(listOf("1", "2", "3"), items.map { it.identifier })
        assertEquals(kocher.itemIds.toSet(), items.map { it.id }.toSet())
        assertTrue(items.all { it.condition == ItemCondition.GOOD && it.storageLocation?.id == keller.id })
        assertTrue(items.all { it.locationDetail == "Regal links" })
    }

    @Test
    fun `adds to existing stock, and entries of several people sum up`() = apiTest { context ->
        val garage = createLocation("Garage")
        val keller = createLocation("Keller")
        val heringe = enter(bulk("Heringe", 80, garage, "Kiste"))
        val other = context.clientFor(TenantRole.EDITOR)

        val adding = NewQuickEntry(
            variantId = heringe.variantId,
            trackingType = MaterialTrackingType.BULK,
            count = 40,
            storageLocationId = keller.id
        )
        enter(adding)
        val result = other.enter(adding.copy(count = 5))
        assertEquals(false, result.created)
        val stock = (result.material as BulkMaterial).variants.single()
        assertEquals(125, stock.availableCount)
        // The stock stays where it was.
        assertEquals(garage.id, stock.location?.id)
        assertEquals("Kiste", stock.locationDetail)
    }

    @Test
    fun `stock without a location gets the one it was found at`() = apiTest {
        val seil = createBulk("Seil", available = 2)
        val keller = createLocation()
        val result = enter(
            NewQuickEntry(
                variantId = seil.variantId,
                trackingType = MaterialTrackingType.BULK,
                count = 3,
                storageLocationId = keller.id,
                locationDetail = "oben"
            )
        )
        val stock = (result.material as BulkMaterial).variants.single()
        assertEquals(5, stock.availableCount)
        assertEquals(keller.id, stock.location?.id)
        assertEquals("oben", stock.locationDetail)
    }

    @Test
    fun `adds items to an existing variant, with the material's rule tasks`() = apiTest {
        val planen = createIndividual("Kohtenplane", "ohne Latz", "mit Latz")
        val ohneLatz = planen.variants.first { it.name == "ohne Latz" }
        createItem(planen, "K01", variant = ohneLatz)
        post("task-rules") { setBody(NewTaskRule("Imprägnieren", planen.id, repeatMonths = 36)) }
            .expect<TaskRule>(HttpStatusCode.Created)

        val result = enter(
            NewQuickEntry(
                variantId = ohneLatz.id,
                trackingType = MaterialTrackingType.INDIVIDUAL,
                identifiers = listOf("K02", "Rot")
            )
        )
        assertEquals(2, result.itemIds.size)
        val tasks: List<Task> = get("tasks").expect(HttpStatusCode.OK)
        assertTrue(result.itemIds.all { id -> tasks.any { id in it.itemIds } })

        val clash = NewQuickEntry(
            variantId = ohneLatz.id,
            trackingType = MaterialTrackingType.INDIVIDUAL,
            identifiers = listOf("K01")
        )
        post("quick-entries") { setBody(clash) }.expectError(HttpStatusCode.Conflict)
    }

    @Test
    fun `refuses taken names, wrong types and malformed entries`() = apiTest {
        val heringe = enter(bulk("Heringe", 10))
        val taken = post("quick-entries") { setBody(bulk("Heringe", 5)) }.expectError(HttpStatusCode.Conflict)
        assertEquals("Es gibt schon ein Material mit diesem Namen.", taken)

        val wrongType = NewQuickEntry(
            variantId = heringe.variantId,
            trackingType = MaterialTrackingType.INDIVIDUAL,
            identifiers = listOf("1")
        )
        post("quick-entries") { setBody(wrongType) }.expectError(HttpStatusCode.BadRequest)

        val malformed = listOf(
            """{"trackingType":"BULK","count":3}""",
            """{"name":"Seil","variantId":"${heringe.variantId}","trackingType":"BULK","count":3}""",
            """{"name":"Seil","trackingType":"BULK"}""",
            """{"name":"Seil","trackingType":"BULK","count":10000}""",
            """{"name":"Seil","trackingType":"BULK","count":3,"identifiers":["1"]}""",
            """{"name":"Seil","trackingType":"INDIVIDUAL","identifiers":[]}""",
            """{"name":"Seil","trackingType":"INDIVIDUAL","count":2,"identifiers":["1","2"]}"""
        )
        for (body in malformed) {
            post("quick-entries") { setBody(TextContent(body, ContentType.Application.Json)) }
                .expectError(HttpStatusCode.BadRequest)
        }
        val unknownLocation = bulk("Seil", 3).copy(storageLocationId = Uuid.random())
        post("quick-entries") { setBody(unknownLocation) }.expectError(HttpStatusCode.BadRequest)
    }

    @Test
    fun `undo takes an entry back`() = apiTest {
        val heringe = enter(bulk("Heringe", 80))
        val added = enter(NewQuickEntry(variantId = heringe.variantId, trackingType = MaterialTrackingType.BULK, count = 40))
        val kocher = enter(individual("Gaskocher", "1", "2"))
        val more = enter(
            NewQuickEntry(
                variantId = kocher.variantId,
                trackingType = MaterialTrackingType.INDIVIDUAL,
                identifiers = listOf("3")
            )
        )

        undo(added.undo())
        assertEquals(80, getMaterial(heringe.material.id).availableCount)
        undo(heringe.undo())
        get("materials/${heringe.material.id}").expectError(HttpStatusCode.NotFound)

        undo(more.undo())
        assertEquals(2, getMaterial(kocher.material.id).availableCount)
        undo(kocher.undo())
        get("materials/${kocher.material.id}").expectError(HttpStatusCode.NotFound)
    }

    @Test
    fun `undo refuses to lose what happened since`() = apiTest {
        // A created material that later entries added to.
        val heringe = enter(bulk("Heringe", 80))
        enter(NewQuickEntry(variantId = heringe.variantId, trackingType = MaterialTrackingType.BULK, count = 40))
        post("quick-entries/undo") { setBody(heringe.undo()) }.expectError(HttpStatusCode.Conflict)
        val kocher = enter(individual("Gaskocher", "1"))
        enter(NewQuickEntry(variantId = kocher.variantId, trackingType = MaterialTrackingType.INDIVIDUAL, identifiers = listOf("2")))
        post("quick-entries/undo") { setBody(kocher.undo()) }.expectError(HttpStatusCode.Conflict)

        // Stock that is lent out, and an item on loan.
        val seil = enter(bulk("Seil", 5))
        val moreSeil = enter(NewQuickEntry(variantId = seil.variantId, trackingType = MaterialTrackingType.BULK, count = 5))
        val lamp = enter(individual("Laterne", "1"))
        val loan = NewLoan(
            "Stamm Nord",
            LocalDate(2026, 11, 1),
            itemIds = lamp.itemIds,
            materials = listOf(LoanQuantity(seil.variantId, 8))
        )
        post("loans") { setBody(loan) }.expect<Loan>(HttpStatusCode.Created)
        post("quick-entries/undo") { setBody(moreSeil.undo()) }.expectError(HttpStatusCode.Conflict)
        post("quick-entries/undo") { setBody(lamp.undo()) }.expectError(HttpStatusCode.Conflict)
        assertEquals(10, getMaterial(seil.material.id).availableCount)

        // A created material lent out meanwhile: the foreign key refuses deleting it.
        val planen = enter(bulk("Plane", 3))
        val lent = NewLoan("Stamm Ost", LocalDate(2026, 11, 2), materials = listOf(LoanQuantity(planen.variantId, 1)))
        post("loans") { setBody(lent) }.expect<Loan>(HttpStatusCode.Created)
        post("quick-entries/undo") { setBody(planen.undo()) }.expectError(HttpStatusCode.Conflict)
        assertEquals(3, getMaterial(planen.material.id).availableCount)

        // Ids that don't belong together.
        val zelt = enter(individual("Zelt", "1"))
        val mixed = QuickEntryUndo(kocher.variantId, created = false, count = 1, itemIds = zelt.itemIds)
        post("quick-entries/undo") { setBody(mixed) }.expectError(HttpStatusCode.BadRequest)
        val gone = QuickEntryUndo(Uuid.random(), created = false, count = 1)
        post("quick-entries/undo") { setBody(gone) }.expectError(HttpStatusCode.NotFound)
    }

    @Test
    fun `only editors of the tenant use the quick entry`() = apiTest { context ->
        val viewer = context.clientFor(TenantRole.VIEWER)
        viewer.post("quick-entries") { setBody(bulk("Heringe", 1)) }.expectError(HttpStatusCode.Forbidden)
        val heringe = enter(bulk("Heringe", 10))
        viewer.post("quick-entries/undo") { setBody(heringe.undo()) }.expectError(HttpStatusCode.Forbidden)

        val otherTenant = TestDatabase.createTenant("Stamm West")
        val outsider = context.clientFor(TenantRole.EDITOR, otherTenant)
        val adding = NewQuickEntry(variantId = heringe.variantId, trackingType = MaterialTrackingType.BULK, count = 5)
        outsider.post("quick-entries") { setBody(adding) }.expectError(HttpStatusCode.BadRequest)
        outsider.post("quick-entries/undo") { setBody(heringe.undo()) }.expectError(HttpStatusCode.NotFound)
        assertEquals(10, getMaterial(heringe.material.id).availableCount)
    }
}
