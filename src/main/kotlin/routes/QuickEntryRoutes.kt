package routes

import api.NewQuickEntry
import api.QuickEntryUndo
import auth.Permission
import configure.requires
import configure.tenant
import io.ktor.http.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import services.QuickEntryService

fun Route.quickEntryRoutes(quickEntryService: QuickEntryService) {
    route("/quick-entries") {
        requires(Permission.EDIT) {
            /**
             * Enter one row of the quick entry (Schnellerfassung): add to the variant `variantId` (stock for bulk,
             * new items for individual materials), or create a material named `name` with one variant. The client
             * decides which; if another user created the name meanwhile, the name is taken (409).
             *
             * Response: 400 application/json [api.ErrorResponse] Invalid entry, unknown variant or location, or the variant's type differs.
             * Response: 409 application/json [api.ErrorResponse] The name or an identifier is taken.
             */
            post {
                val entry = call.receive<NewQuickEntry>()
                call.respond(HttpStatusCode.Created, quickEntryService.add(call.tenant, entry))
            }

            /**
             * Undo one quick entry, given the parts of its result: delete a created material with its items, or take
             * the added stock or items away again.
             *
             * Response: 400 application/json [api.ErrorResponse] The items don't belong to the variant.
             * Response: 404 application/json [api.ErrorResponse] The variant no longer exists.
             * Response: 409 application/json [api.ErrorResponse] Something happened since that undoing would lose: later entries, loans, damage reports or purchases.
             */
            post("/undo") {
                quickEntryService.undo(call.tenant, call.receive<QuickEntryUndo>())
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}
