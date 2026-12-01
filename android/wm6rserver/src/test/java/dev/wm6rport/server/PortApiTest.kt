package dev.wm6rport.server

import com.google.protobuf.ByteString
import com.google.protobuf.Message
import com.google.protobuf.Parser
import dev.arcadeport.server.HttpRequest
import dev.arcadeport.server.HttpResponse
import dev.arcadeport.server.ServerLog
import dev.wm6rport.proto.wm.Car
import dev.wm6rport.proto.wm.GhostTrail
import dev.wm6rport.proto.wm.LoadCarResponse
import dev.wm6rport.proto.wm.UserItem
import dev.wm6rport.server.port.CardEdit
import dev.wm6rport.server.port.CardEditRequest
import dev.wm6rport.server.port.CardImportRequest
import dev.wm6rport.server.port.CardImportResponse
import dev.wm6rport.server.port.CardRequest
import dev.wm6rport.server.port.CardResponse
import dev.wm6rport.server.port.PortCard
import dev.wm6rport.server.port.TrailImportRequest
import dev.wm6rport.server.save.CarExtra
import dev.wm6rport.server.save.CompetitionResult
import dev.wm6rport.server.save.Player
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.file.Files
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A custom server's calls for the app (Wm6rPortApi): a card sees and edits its own save only, 改卡 replayed there
 * gives what the app's copy shows, a save uploaded gets the server's ids. Made-up card numbers.
 */
class PortApiTest {
    private val log = ServerLog { _, _ -> }
    private val dir = Files.createTempDirectory("wm6r-port").toFile()
    private val saves = Wm6rSaves(dir, log)
    private val api = Wm6rPortApi(saves, { null }, imports = true, log)

    private val mine = BanapassCard("50000000000000000001", "10000000000000000000000000000001")
    private val other = BanapassCard("50000000000000000002", "10000000000000000000000000000002")

    private fun port(card: BanapassCard) = PortCard.newBuilder().setChipId(card.chipId).setAccessCode(card.accessCode).build()

    private fun car(id: Int, userId: Int) = LoadCarResponse.newBuilder()
        .setCar(Car.newBuilder().setCarId(id).setUserId(userId).setName("ア").setTunePower(5).setTuneHandling(5).fillRequired())
        .fillRequired().build()

    private fun player(card: BanapassCard, userId: Int, vararg carIds: Int) = Player.newBuilder().setUserId(userId)
        .setChipId(card.chipId).setAccessCode(card.accessCode).addAllCars(carIds.map { car(it, userId) }).build()

    private fun post(call: String, body: Message): HttpResponse =
        api.answer(HttpRequest("POST", Wm6rPortApi.PATH + call, emptyMap(), body.toByteArray()))!!

    private fun <R : Message> ok(call: String, body: Message, parser: Parser<R>): R {
        val response = post(call, body)
        assertEquals("200 OK", response.status, response.body.toString(Charsets.UTF_8))
        return parser.parseFrom(response.body)
    }

    private fun status(call: String, body: Message) = post(call, body).status.substringBefore(' ').toInt()

    @Test
    fun aCardSeesItsOwnSaveOnly() {
        saves.save(player(mine, 1, 1_000_001))
        val myCard = ok("card", CardRequest.newBuilder().setCard(port(mine)).build(), CardResponse.parser())
        assertEquals(1_000_001, myCard.player.getCars(0).car.carId)
        // Another card, or the right chip with a wrong access code: no save.
        assertTrue(!ok("card", CardRequest.newBuilder().setCard(port(other)).build(), CardResponse.parser()).hasPlayer())
        val wrong = PortCard.newBuilder().setChipId(mine.chipId).setAccessCode(other.accessCode).build()
        assertTrue(!ok("card", CardRequest.newBuilder().setCard(wrong).build(), CardResponse.parser()).hasPlayer())
        assertEquals(400, status("card", CardRequest.newBuilder().setCard(PortCard.newBuilder().setChipId("x").setAccessCode("y")).build()))
        // Nor may another card edit it.
        val edit = CardEditRequest.newBuilder().setCarId(1_000_001).addEdits(Wm6rCardEdit.Level(9).toProto())
        assertEquals(404, status("card/edit", edit.setCard(port(other)).build()))
        assertEquals(0, saves.byCard(mine.chipId, mine.accessCode)!!.getCars(0).car.level, "unchanged")
    }

    @Test
    fun editsReplayedOnTheServerGiveWhatTheAppsCopyShows() {
        saves.save(player(mine, 1, 1_000_001))
        val edits = listOf(Wm6rCardEdit.Level(12), Wm6rCardEdit.Tune(17, 17), Wm6rCardEdit.DressupPoint(500),
            Wm6rCardEdit.StoryEpisode(25))
        // The app: its copy of the save, edited.
        val copyDir = Files.createTempDirectory("wm6r-port-copy").toFile()
        val copy = Wm6rSaves(copyDir, log).also { it.save(saves.byUser(1)!!) }
        val local = Wm6rCardEditor(copy, copy.byUser(1)!!.toBuilder(), 1_000_001)
        edits.forEach { it.apply(local) { error("no data needed") } }
        local.save()
        // The server, the same edits sent.
        val edited = ok("card/edit", CardEditRequest.newBuilder().setCard(port(mine)).setCarId(1_000_001)
            .addAllEdits(edits.map { it.toProto() }).build(), CardResponse.parser()).player
        assertEquals(copy.byUser(1), edited)
        assertEquals(edited, saves.byUser(1), "kept by the server's saves")
        assertEquals(edited, Wm6rSaves(dir, log).byUser(1), "and on disk")
        // An edit the game's rules refuse changes nothing; one that needs the game's data, without it, neither.
        assertEquals(400, status("card/edit", CardEditRequest.newBuilder().setCard(port(mine)).setCarId(1_000_001)
            .addEdits(Wm6rCardEdit.Level(3).toProto()).addEdits(Wm6rCardEdit.Tune(25, 9).toProto()).build()))
        assertEquals(503, status("card/edit", CardEditRequest.newBuilder().setCard(port(mine)).setCarId(1_000_001)
            .addEdits(CardEdit.newBuilder().setName("イ")).build()))
        assertEquals(edited, saves.byUser(1))
        // Every kind of edit goes over and comes back as itself.
        val all = listOf(Wm6rCardEdit.Name("ア"), Wm6rCardEdit.Title("t"), Wm6rCardEdit.Tune(1, 2), Wm6rCardEdit.FullTune,
            Wm6rCardEdit.Level(3), Wm6rCardEdit.DressupPoint(4), Wm6rCardEdit.StoryEpisode(5), Wm6rCardEdit.ClearStory,
            Wm6rCardEdit.Stock(Wm6rStock.METER, setOf(3, 1)))
        assertEquals(all, all.map { Wm6rCardEdit.from(it.toProto()) })
    }

    @Test
    fun anUploadedSaveGetsTheServersIdsItsTrailsFollow() {
        val taken = saves.newCarId() // the server has given this id to another player's car
        saves.save(player(other, saves.newPlayer(other.chipId, other.accessCode).userId, taken))
        val extra = CarExtra.newBuilder().setCarId(1_000_001).setStampSheets(2)
            .addCompetitionResults(CompetitionResult.newBuilder().setSerial(1).setPeriod(0).setResult(1500).setPlayedAt(1))
        val upload = player(mine, 7, 1_000_001, 1_000_002).toBuilder().addCarExtras(extra)
            .addItems(UserItem.newBuilder().setUserItemId(77).fillRequired()).build()
        val moved = ok("card/import", CardImportRequest.newBuilder().setCard(port(mine)).setPlayer(upload).build(),
            CardImportResponse.parser()).movedList.associate { it.from to it.to }
        assertEquals(setOf(1_000_001, 1_000_002), moved.keys)
        assertTrue(taken !in moved.values, "clear of the other player's car")
        val saved = saves.byCard(mine.chipId, mine.accessCode)!!
        assertNotEquals(7, saved.userId)
        assertEquals(moved.values.toSet(), saved.carsList.map { it.car.carId }.toSet())
        assertEquals(moved.getValue(1_000_001), saved.getCarExtras(0).carId, "every car id moved")
        assertEquals(2, saved.getCarExtras(0).stampSheets)
        assertEquals(0, saved.getCarExtras(0).competitionResultsCount, "the other server's event rounds left behind")
        assertEquals(1, saved.getItems(0).userItemId, "the server's own numbering")
        assertEquals(taken, saves.byCard(other.chipId, other.accessCode)!!.getCars(0).car.carId, "the other player untouched")
    }

    @Test
    fun trailsAndOverwriting() {
        val moved = ok("card/import", CardImportRequest.newBuilder().setCard(port(mine))
            .setPlayer(player(mine, 7, 1_000_001)).build(), CardImportResponse.parser()).movedList.single().to
        val trail = GhostTrail.newBuilder().setCarId(moved).setArea(13).setTrail(ByteString.copyFromUtf8("t")).fillRequired().build()
        ok("card/trail", TrailImportRequest.newBuilder().setCard(port(mine)).setTrail(trail).build(),
            dev.wm6rport.server.port.TrailImportResponse.parser())
        assertEquals(listOf(trail), saves.ghosts(moved))
        // Not for another card's car.
        assertEquals(404, status("card/trail", TrailImportRequest.newBuilder().setCard(port(other)).setTrail(trail).build()))
        // A second upload only in place of the first, whose trails go with it.
        val again = CardImportRequest.newBuilder().setCard(port(mine)).setPlayer(player(mine, 7, 1_000_001))
        assertEquals(409, status("card/import", again.build()))
        ok("card/import", again.setOverwrite(true).build(), CardImportResponse.parser())
        assertEquals(1, saves.all.size)
        assertEquals(emptyList(), saves.ghosts(moved))
        // A server that takes no uploads.
        val closed = Wm6rPortApi(saves, { null }, imports = false, log)
        assertEquals("403", closed.answer(HttpRequest("POST", Wm6rPortApi.PATH + "card/import", emptyMap(),
            again.build().toByteArray()))!!.status.substringBefore(' '))
    }

    @Test
    fun theAppsClientOverTlsTrustsTheAcceptedCertificateOnly() {
        val server = Wm6rServer(dir, config = Wm6rServer.Config(portApi = true))
        server.start()
        try {
            val certificate = Wm6rPortClient.fetchCertificate("127.0.0.1")
            val built = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(Wm6rServer.caCertificate())) as X509Certificate
            assertEquals(built, certificate, "the server's own certificate")
            assertEquals(95, Wm6rPortClient.fingerprint(certificate).length)
            val client = Wm6rPortClient("127.0.0.1", certificate, mine)
            assertNull(client.card())
            val moved = client.import(player(mine, 3, 1_000_001), overwrite = false)
            assertEquals(moved.values.single(), client.card()!!.getCars(0).car.carId)
            assertEquals(5, client.edit(moved.values.single(), listOf(Wm6rCardEdit.Level(5))).getCars(0).car.level)
            val refused = assertFailsWith<IOException> { client.import(player(mine, 3, 1_000_001), overwrite = false) }
            assertTrue("already" in refused.message!!, refused.message)
            // The phone's own save, with a trail, uploaded in place of that one.
            val phone = Wm6rSaves(Files.createTempDirectory("wm6r-port-phone").toFile(), log)
            phone.save(player(mine, 1, 1_000_001, 1_000_002))
            val trail = GhostTrail.newBuilder().setCarId(1_000_002).setArea(4).setTrail(ByteString.copyFromUtf8("t"))
                .fillRequired().build()
            phone.saveGhost(trail)
            val uploaded = client.upload(phone, overwrite = true)
            val there = Wm6rSaves(dir, log)
            assertEquals(uploaded.values.toSet(), there.byCard(mine.chipId, mine.accessCode)!!.carsList.map { it.car.carId }.toSet())
            assertEquals(listOf(trail.toBuilder().setCarId(uploaded.getValue(1_000_002)).build()), there.ghosts(uploaded.getValue(1_000_002)))
            // A server presenting another certificate is not talked to.
            val stranger = CertificateFactory.getInstance("X.509").generateCertificate(STRANGER.byteInputStream()) as X509Certificate
            assertFailsWith<IOException> { Wm6rPortClient("127.0.0.1", stranger, mine).card() }
        } finally {
            server.stop()
        }
    }

    private companion object {
        /** A self-signed certificate that is not the server's (openssl req -x509 -newkey rsa:2048, made for this test). */
        val STRANGER = """
            -----BEGIN CERTIFICATE-----
            MIIC6DCCAdCgAwIBAgIULw0cg2CkIzY9twRXMwcZK1cQF2gwDQYJKoZIhvcNAQEL
            BQAwEzERMA8GA1UEAwwIc3RyYW5nZXIwIBcNMjYxMjAxMTQ0MDA0WhgPMjEyNjEx
            MDcxNDQwMDRaMBMxETAPBgNVBAMMCHN0cmFuZ2VyMIIBIjANBgkqhkiG9w0BAQEF
            AAOCAQ8AMIIBCgKCAQEAvubRS+0Eza5ylIWfEUT7DQWK2bB6vSTQe+huNkAdGTai
            iIdZ4E4WwHDHfxRTVL0FnQSENp5fQhp6VtaaJJZc+eZ+yiceo4SXNiXq4bPnhdoq
            VgBqe0bA/xj50odU9wSPfwNS0TiQtOkCUy7MWz+PR7BOY/DDkvEddR7GTL28v+41
            1cM97yiVaJQfWm3EG1vtzp1OY1Z9NgtnLaQJrWAd/my8noPTC82tNa6kqfRZPrCN
            BoBg71H6JeD6M2uRvu/Y9aEr+1hsivE3frEmHMdCnNtgNZ6Pb6NFc1iMkpnAnMUf
            mHXCT+Hlc1JKawQsbSRg6sl6Ap98HFf/+9VUG657AwIDAQABozIwMDAdBgNVHQ4E
            FgQU12wdB6MAQ7FK4l4xA3J6dBAeOZswDwYDVR0TAQH/BAUwAwEB/zANBgkqhkiG
            9w0BAQsFAAOCAQEAZ5iPpA9fKx/6r0hGzIAQXDBLIjul8E/D8M/63o/AhwP8eI3J
            x7+M3dvWCDMjRCldf82yW6cffjkMf/vg4JReQ15yjguq8PIoRbRWasT0lDXNvKIF
            Tgwx8y+oKDgOzQ5gWOV9IGlsTb4TB2X/VPXnzZfjC40OHCeZwgszFUJU97hRyUYd
            1S1koYqtsHdQAWjh64f4NZ7ri/Js54HOW8XK6+05oQy5dkdfvXqsUWgTBuDBk6tM
            1XqTh0mEE8aciPtp93/yR+hgUOofOByVpySNzpCDBl6FFxkQ1CpH1Ffp/gxxnWAI
            mqhWp6Z58D5J30SBNuiUl16oOdOvE1SirgQkmw==
            -----END CERTIFICATE-----
        """.trimIndent()
    }
}
