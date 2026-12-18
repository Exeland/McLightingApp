package com.example.mclightingapp.realtime

import com.example.mclightingapp.SessionException
import com.example.mclightingapp.SessionFailure
import com.example.mclightingapp.parseIpv4
import com.example.mclightingapp.realtime.LocalModulationStatus.ControllerPhase
import com.google.gson.JsonObject
import kotlinx.coroutines.*

internal enum class DirectMemberState { ACTIVE, UNKNOWN, ENDED }

internal class DirectUdpMember(val host: String, val client: RealtimeControlClient) {
    var reportedEnd: RealtimeControlClient.DirectEnd? = null
    @Volatile var phase = ControllerPhase.CHECKING
    var session = 0
    @Volatile var status = "Checking identity and authorization"
    @Volatile var state = DirectMemberState.UNKNOWN
        private set
    var initialTimeouts: Long? = null
        private set
    private var lastAccepted = 0L

    fun observe(result: RealtimeControlClient.DirectDiagnostics?, lastSent: Long) {
        if (state == DirectMemberState.ENDED) return
        state = when {
            result == null || result.sequence !in maxOf(1L, lastAccepted)..lastSent -> DirectMemberState.UNKNOWN
            result.active -> {
                lastAccepted = result.sequence
                if (initialTimeouts == null) initialTimeouts = result.timeouts
                DirectMemberState.ACTIVE
            }
            lastAccepted > 0 -> DirectMemberState.ENDED
            else -> DirectMemberState.UNKNOWN
        }
        status = when (state) {
            DirectMemberState.ACTIVE -> checkNotNull(result).summary
            DirectMemberState.UNKNOWN -> if (result == null) "Diagnostics unavailable" else "Session confirmation unavailable"
            DirectMemberState.ENDED -> "Session ended (sequence ${result?.sequence}, watchdog ${result?.timeouts})"
        }
        phase = when (state) {
            DirectMemberState.ACTIVE -> ControllerPhase.ACTIVE
            DirectMemberState.UNKNOWN -> ControllerPhase.UNKNOWN
            DirectMemberState.ENDED -> ControllerPhase.ENDED
        }
    }
}

internal suspend fun resolveBroadcastTargets(
    devices: List<Pair<String, String>>,
    discoverDeviceId: suspend (savedId: String, host: String) -> String?
): List<Pair<String, String>> {
    return devices.groupBy { (_, host) -> parseIpv4(host) }.values.map { entries ->
        if (entries.size == 1) return@map entries.single()
        val (savedId, host) = entries.first()
        val actualId = discoverDeviceId(savedId, host)
        entries.firstOrNull { it.first == actualId } ?: throw SessionException(SessionFailure.IDENTITY)
    }
}

internal suspend fun prepareDirectMembers(
    members: List<DirectUdpMember>, request: JsonObject, budgetMs: Long, report: () -> Unit
): String? = withTimeoutOrNull(budgetMs) {
    val group = request.has("stream")
    require(group || members.size == 1)
    val mask = requireNotNull(request["mask"]?.toString()?.toIntOrNull())
    require(mask in 1..7)
    val receipts = members.map { member ->
        async {
            try {
                member.status = "Opening ATAG v2"
                member.phase = ControllerPhase.OPENING
                report()
                val reply = member.client.openDirect(request) { member.session = it }
                require(reply["transport"]?.asString == "direct" &&
                    reply["version"]?.toString() == "2" &&
                    reply["port"]?.toString() == MODULATION_UDP_PORT.toString() &&
                    reply["mask"]?.toString() == mask.toString() &&
                    reply["stream"]?.asInt == (if (group) request["stream"].asInt else member.session))
                member.status = "Prepared"
                member.phase = ControllerPhase.PREPARED
                reply
            } catch (e: CancellationException) {
                member.status = "Preparation cancelled"
                member.phase = ControllerPhase.CANCELLED
                throw e
            } catch (e: Exception) {
                member.status = "ATAG v2 preparation rejected"
                member.phase = ControllerPhase.REJECTED
                throw e
            } finally {
                report()
            }
        }
    }.awaitAll()
    val token = (if (group) request else receipts.single())["token"].asString
    require(token.matches(Regex("[0-9a-f]{32}")))
    token
}

internal suspend fun closeDirectMembers(members: List<DirectUdpMember>) = withContext(NonCancellable) {
    members.filter { it.session > 0 && it.state != DirectMemberState.ENDED }.map { member ->
        launch {
            member.status += if (member.client.closeDirect(member.session)) " · closed" else " · awaiting expiry"
        }
    }.joinAll()
}

internal suspend fun readDirectDiagnostics(
    read: suspend () -> RealtimeControlClient.DirectDiagnostics?, onFailure: (RuntimeException) -> Unit
): RealtimeControlClient.DirectDiagnostics? = try {
    read()
} catch (e: CancellationException) {
    throw e
} catch (e: RuntimeException) {
    onFailure(e)
    null
}
