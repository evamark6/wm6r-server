package dev.wm6rport.server

import com.google.protobuf.DynamicMessage
import com.google.protobuf.InvalidProtocolBufferException
import com.google.protobuf.Message
import com.google.protobuf.Parser
import dev.arcadeport.server.HttpHandler
import dev.arcadeport.server.HttpRequest
import dev.arcadeport.server.HttpResponse
import dev.arcadeport.server.Recorder
import dev.arcadeport.server.ServerLog
import dev.wm6rport.proto.wm.Service
import dev.wm6rport.proto.wm.SystemConstant

/**
 * The game's own server (HTTPS port 9002, the PowerOn answer's uri): calls `POST /method/<rpc>` with the request
 * message as the body, and resources `GET /resource/<name>`; answers are bare messages (the community server Bayshore
 * mounts the same paths under /wmmt6/ too). The rpcs are the game's service `Rpc` (service.proto): one without a
 * handler ([method]) gets its response type with every required field at its default (error ERR_SUCCESS), which the
 * game accepts as "nothing to report"; a resource without one ([resource]) an empty answer. One log line per call;
 * every call's request and answer into [recorder] when there is one (tests).
 */
class GameApi(private val log: ServerLog, private val recorder: Recorder? = null) : HttpHandler {
    private val rpc = Service.getDescriptor().findServiceByName("Rpc")
    private val methods = mutableMapOf<String, (ByteArray) -> Pair<Message, Message.Builder>>()
    private val resources = mutableMapOf<String, (HttpRequest) -> Message.Builder?>()

    /** Handles rpc [name], whose request [parser] reads. */
    fun <Q : Message> method(name: String, parser: Parser<Q>, handle: (Q) -> Message.Builder) {
        require(rpc.findMethodByName(name) != null) { "no rpc $name in service.proto" }
        methods[name] = { body -> parser.parseFrom(body).let { it to handle(it) } }
    }

    /** Handles resource [name] (null: nothing to give, an empty answer). */
    fun resource(name: String, handle: (HttpRequest) -> Message.Builder?) {
        resources[name] = handle
    }

    override fun answer(request: HttpRequest): HttpResponse? {
        val path = request.path.removePrefix("/wmmt6").substringBefore('?')
        val name = path.substringAfterLast('/')
        val response = when {
            path.startsWith("/method/") -> call(name, request.body)
            path.startsWith("/resource/") -> {
                val handle = resources[name]
                if (handle == null) log.w("game: resource $name: not handled, empty answer")
                handle?.invoke(request)?.fillRequired()?.build()?.also { log.i("game: resource $name -> ${it.summary()}") }
            }
            else -> return null
        }
        return HttpResponse(response?.toByteArray() ?: ByteArray(0), contentType = CONTENT_TYPE,
            extraHeaders = "Server: v388 wangan\r\n")
    }

    private fun call(name: String, body: ByteArray): Message? =
        answerCall(name, body).also { recorder?.record(name, body, it?.toByteArray() ?: ByteArray(0)) }

    private fun answerCall(name: String, body: ByteArray): Message? {
        val method = rpc.findMethodByName(name)
        if (method == null) {
            log.w("game: $name: not an rpc of service.proto, empty answer")
            return null
        }
        val handle = methods[name]
        return try {
            if (handle != null) {
                val (request, builder) = handle(body)
                builder.fillRequired().build().also { log.i("game: $name ${request.summary(200)} -> ${it.summary()}") }
            } else {
                val request = DynamicMessage.parseFrom(method.inputType, body)
                DynamicMessage.newBuilder(method.outputType).fillRequired().build()
                    .also { log.i("game: $name ${request.summary(200)} -> default ${it.summary()}") }
            }
        } catch (e: InvalidProtocolBufferException) {
            log.e("game: $name: request does not parse: $e")
            DynamicMessage.newBuilder(method.outputType).fillRequired().build()
        }
    }

    private companion object {
        val CONTENT_TYPE = "application/x-protobuf; revision=${SystemConstant.PROTOBUF_MESSAGE_REVISION_VALUE}"
    }
}

/** Query parameter [name] of the request's path (`/resource/ghost_trail?car_id=1&area=3`); the game sends numbers. */
fun HttpRequest.query(name: String): String? =
    path.substringAfter('?', "").split('&').map { it.split('=', limit = 2) }
        .firstOrNull { it.size == 2 && it[0] == name }?.get(1)
