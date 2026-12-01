package dev.wm6rport.server

import dev.wm6rport.proto.wm.EventModeSerialErrorCode
import dev.wm6rport.proto.wm.FileList
import dev.wm6rport.proto.wm.GameFeatureVersion
import dev.wm6rport.proto.wm.PingRequest
import dev.wm6rport.proto.wm.PingResponse
import dev.wm6rport.proto.wm.Place
import dev.wm6rport.proto.wm.PlaceList
import dev.wm6rport.proto.wm.RegisterSystemInfoRequest
import dev.wm6rport.proto.wm.RegisterSystemInfoResponse
import dev.wm6rport.proto.wm.UpdateEventModeSerialRequest
import dev.wm6rport.proto.wm.UpdateEventModeSerialResponse

/**
 * What the game asks while it boots and between plays: the shop, the game's feature level and the online events
 * ([events], at every start and then daily), the server's liveness, event mode (off), the shops list (this one) and
 * downloadable files (none). The other boot-time rpcs (register_system_stats, submit_client_log, ...) only report,
 * so GameApi's default answer does.
 */
fun GameApi.startup(saves: Wm6rSaves? = null, events: Wm6rEvents? = null) {
    method("register_system_info", RegisterSystemInfoRequest.parser()) {
        val response = RegisterSystemInfoResponse.newBuilder()
            .setRegionId(Wm6rServer.REGION_ID)
            .setPlaceId(Wm6rServer.PLACE_ID)
            // The game keeps only version / 100 (0x140731420): a look, not a lock (the attract's title variant,
            // min(fv, 2), and its UPDATE icon; work/wm6r/re/events/REPORT.md「2」). 200: the last variant it has.
            // (Year and month are only shown: the community server's.)
            .setFeatureVersion(GameFeatureVersion.newBuilder().setVersion(FEATURE_VERSION).setYear(2022).setMonth(7)
                .setPluses(0).setReleaseAt(0))
            .setGhostSelectionMinRedoWait(30)
            .setGhostSelectionMaxRedoWait(4000)
        if (saves != null && events != null) saves.locked { events.systemInfo(response) }
        response
    }
    method("ping", PingRequest.parser()) { PingResponse.newBuilder().setPong(it.ping.takeIf { p -> p != 0 } ?: 1) }
    method("update_event_mode_serial", UpdateEventModeSerialRequest.parser()) {
        UpdateEventModeSerialResponse.newBuilder().setSerialError(EventModeSerialErrorCode.SERIAL_NO_INPUT)
    }
    resource("place_list") { PlaceList.newBuilder().addPlaces(shop()) }
    resource("file_list") { FileList.newBuilder().setInterval(2) }
}

/** The game's feature level ([startup]). */
private const val FEATURE_VERSION = 200

/** This server's one shop (the place list, a car's last played place). */
fun shop(): Place = Place.newBuilder().setPlaceId(Wm6rServer.PLACE_ID).setShopName(Wm6rServer.SHOP_NAME)
    .setRegionId(Wm6rServer.REGION_ID).setCountry(Wm6rServer.COUNTRY).build()
