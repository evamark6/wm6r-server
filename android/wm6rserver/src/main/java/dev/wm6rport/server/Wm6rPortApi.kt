package dev.wm6rport.server

import com.google.protobuf.InvalidProtocolBufferException
import com.google.protobuf.Message
import dev.arcadeport.server.HttpHandler
import dev.arcadeport.server.HttpRequest
import dev.arcadeport.server.HttpResponse
import dev.arcadeport.server.ServerLog
import dev.wm6rport.server.port.CardEditRequest
import dev.wm6rport.server.port.CardImportRequest
import dev.wm6rport.server.port.CardImportResponse
import dev.wm6rport.server.port.CardRequest
import dev.wm6rport.server.port.CardResponse
import dev.wm6rport.server.port.CarIdMove
import dev.wm6rport.server.port.PortCard
import dev.wm6rport.server.port.TrailImportRequest
import dev.wm6rport.server.port.TrailImportResponse
import dev.wm6rport.server.save.Player

/**
 * A custom server's calls for the app (wm6r_port.proto, docs/wm6r/w9-remote-server.md), next to the game's on its
 * HTTPS port: a card's save ([PATH]card), 改卡 replayed with this server's Wm6rCardEditor ([PATH]card/edit), and a
 * save from the phone's own server taken in ([PATH]card/import, then its trails: [PATH]card/trail; refused when
 * [imports] is off). Each call names its card, and touches that card's data only: the card's numbers are the key, as
 * they are to the game. [gameData] gives the edits the game's names, titles and items (null: the server has no game).
 * Every call runs under the saves' lock, as the game's do; the log names the call and the car, never the card.
 */
class Wm6rPortApi(
    private val saves: Wm6rSaves,
    private val gameData: () -> Wm6rGameData?,
    private val imports: Boolean,
    private val log: ServerLog,
) : HttpHandler {
    override fun answer(request: HttpRequest): HttpResponse? {
        if (!request.path.startsWith(PATH)) return null
        val call = request.path.removePrefix(PATH)
        return try {
            if (request.method != "POST") throw Refused(405, "POST only")
            when (call) {
                "card" -> ok(card(CardRequest.parseFrom(request.body)))
                "card/edit" -> ok(edit(CardEditRequest.parseFrom(request.body)))
                "card/import" -> ok(import(CardImportRequest.parseFrom(request.body)))
                "card/trail" -> ok(trail(TrailImportRequest.parseFrom(request.body)))
                else -> throw Refused(404, "no call $call")
            }
        } catch (e: Refused) {
            log.w("port: $call: ${e.message}")
            HttpResponse(e.message.toByteArray(), status = "${e.status} ${STATUS[e.status]}", contentType = TEXT)
        } catch (e: InvalidProtocolBufferException) {
            log.w("port: $call: request does not parse")
            HttpResponse("request does not parse".toByteArray(), status = "400 Bad Request", contentType = TEXT)
        }
    }

    private fun card(q: CardRequest): CardResponse = saves.locked {
        val player = player(q.card, required = false)
        log.i("port: card: ${player?.carsCount ?: "no"} cars")
        CardResponse.newBuilder().apply { if (player != null) this.player = player }.build()
    }

    private fun edit(q: CardEditRequest): CardResponse = saves.locked {
        val player = player(q.card)!!
        if (player.carsList.none { it.car.carId == q.carId }) throw Refused(404, "car ${q.carId} is not this card's")
        val car = Wm6rCardEditor(saves, player.toBuilder(), q.carId)
        val data = { gameData() ?: throw Refused(503, "this server has no game data (WM6R_GAME) to check the edit against") }
        try {
            for (edit in q.editsList) Wm6rCardEdit.from(edit).apply(car, data)
        } catch (e: IllegalArgumentException) {
            throw Refused(400, e.message ?: "edit refused")
        }
        car.save()
        log.i("port: card/edit: car ${q.carId}, ${q.editsCount} edits")
        CardResponse.newBuilder().setPlayer(saves.byUser(player.userId)).build()
    }

    /**
     * [q]'s save as its card's: its own user id here (the one the card has, or a new one), new car and user item ids,
     * every car id in it moved with them (Wm6rSaves.withCarIds), without the event results of the other server's
     * rounds. A save the card had here goes, its cars' trails with it.
     */
    private fun import(q: CardImportRequest): CardImportResponse = saves.locked {
        if (!imports) throw Refused(403, "this server takes no saves (WM6R_IMPORT=0)")
        val card = checked(q.card)
        val existing = saves.byCard(card.chipId, card.accessCode)
        if (existing != null && !q.overwrite) throw Refused(409, "this card has a save on this server already")
        val userId = existing?.userId ?: saves.newPlayer(card.chipId, card.accessCode).userId
        val moved = q.player.carsList.associate { it.car.carId to saves.newCarId() }
        val player = Wm6rSaves.withCarIds(q.player) { moved[it] ?: it }.toBuilder()
            .setUserId(userId).setChipId(card.chipId).setAccessCode(card.accessCode)
        for (item in player.itemsBuilderList) item.userItemId = saves.newUserItemId()
        for (extra in player.carExtrasBuilderList) {
            extra.clearCompetitionResults().clearExpedition().clearBingoSerial().clearBingoNumbers().clearKoshienResults()
        }
        existing?.carsList?.forEach { saves.deleteGhosts(it.car.carId) }
        saves.save(player.build())
        log.i("port: card/import: ${moved.size} cars${if (existing != null) ", in place of the card's save here" else ""}")
        CardImportResponse.newBuilder()
            .addAllMoved(moved.map { (from, to) -> CarIdMove.newBuilder().setFrom(from).setTo(to).build() }).build()
    }

    private fun trail(q: TrailImportRequest): TrailImportResponse = saves.locked {
        if (!imports) throw Refused(403, "this server takes no saves (WM6R_IMPORT=0)")
        val player = player(q.card)!!
        if (player.carsList.none { it.car.carId == q.trail.carId }) throw Refused(404, "car ${q.trail.carId} is not this card's")
        saves.saveGhost(q.trail)
        log.i("port: card/trail: car ${q.trail.carId}, area ${q.trail.area}")
        TrailImportResponse.getDefaultInstance()
    }

    /** The card's player; none when the card has no save here ([required]: refused). */
    private fun player(card: PortCard, required: Boolean = true): Player? {
        val checked = checked(card)
        return saves.byCard(checked.chipId, checked.accessCode) ?: if (required) throw Refused(404, "no save for this card") else null
    }

    /** [card] when its numbers have the form of the app's cards (BanapassCard). */
    private fun checked(card: PortCard): PortCard {
        if (card.accessCode.length != 20 || !card.accessCode.all(Char::isDigit) || card.chipId.length != 32 ||
            !card.chipId.all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' }) {
            throw Refused(400, "not a card")
        }
        return card
    }

    private fun ok(message: Message) = HttpResponse(message.toByteArray(), contentType = PROTOBUF)

    private class Refused(val status: Int, override val message: String) : Exception(message)

    companion object {
        const val PATH = "/wm6rport/v1/"
        private const val TEXT = "text/plain; charset=utf-8"
        private const val PROTOBUF = "application/x-protobuf"
        private val STATUS = mapOf(400 to "Bad Request", 403 to "Forbidden", 404 to "Not Found",
            405 to "Method Not Allowed", 409 to "Conflict", 503 to "Service Unavailable")
    }
}
