package org.siloserver.silo.common.remote

import org.siloserver.silo.network.apiv2.RemoteDevice
import org.siloserver.silo.network.apiv2.RemoteOperation
import org.siloserver.silo.network.apiv2.RemoteReceipt
import org.siloserver.silo.network.apiv2.RemoteSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A phone plays and three TVs are ready. The house answers by the server's own rules. */
class RoomsPlanTest {
    private var now = 1_000L
    private var ids = 0
    private val plan = RoomsPlan({ now }, { "op${++ids}" })

    private val phone = RemoteDevice("phone", "Phone", "android", "p", "film", "1", 60.0)
    private var devices = listOf(phone, tv("bed"), tv("den"), tv("attic"))
    private val receipts = linkedMapOf<String, RemoteReceipt>()
    private var revision = 1L
    private val sent = mutableListOf<RemoteOperation>()

    private fun tv(id: String) = RemoteDevice(id, id, "android_tv")
    private fun roster() = RemoteSnapshot("phone", ++revision, now, devices, operations = receipts.values.toList())
    private fun requests() = sent.map { "${it.action} ${it.targetIds?.single()}" }

    /** Sends what the plan asks for now. [answer] is false while the server has not even heard it. */
    private fun send(answer: Boolean = true): List<RemoteOperation> {
        val out = plan.next(canMove = true, canGroup = true)
        sent += out
        if (answer) out.forEach(::hear)
        return out
    }
    private fun hear(op: RemoteOperation) {
        receipts[op.id] = RemoteReceipt(op.id, op.action, "pending")
        plan.accepted(op.id)
        plan.observe(roster())
    }
    private fun finish(op: RemoteOperation, reason: String? = null): List<RoomsPlan.Failure> {
        val room = op.targetIds!!.single()
        if (reason == null) when (op.action) {
            "add" -> play(playing() + room)
            "remove" -> play(playing() - room)
            else -> play(setOf(room))
        }
        receipts[op.id] = RemoteReceipt(op.id, op.action, if (reason == null) "completed" else "failed", reason)
        return plan.observe(roster())
    }
    private fun playing() = devices.filter { it.sessionId != null }.map { it.id }.toSet()
    private fun play(rooms: Set<String>) {
        val lead = rooms.filter { it != "phone" }.minOrNull() ?: rooms.firstOrNull()
        devices = devices.map {
            if (it.id !in rooms) RemoteDevice(it.id, it.name, it.platform)
            else it.copy(
                sessionId = it.sessionId ?: "s-${it.id}", contentId = "film", fileId = "1",
                groupId = "g".takeIf { rooms.size > 1 }, leader = rooms.size > 1 && it.id == lead,
            )
        }
    }
    private fun start(vararg rooms: String = arrayOf("phone")) {
        plan.clear()
        play(rooms.toSet())
        plan.control(devices.first { it.id == rooms.first() }, roster())
    }

    @Test fun severalRoomsSwitchAtOnceAndNoneWaitsForAnother() {
        start()
        plan.turn("bed", true)
        val bed = send().single()
        plan.turn("den", true)
        plan.turn("attic", true)
        val rest = send()
        assertEquals(listOf("add bed", "add den", "add attic"), requests())
        assertEquals(setOf("bed", "den", "attic"), plan.state.joining, "every check is on before anything answered")
        finish(rest[1])
        assertEquals(setOf("bed", "den"), plan.state.joining)
        finish(bed)
        finish(rest[0])
        assertEquals(setOf("phone", "bed", "den", "attic"), plan.state.playing)
        assertEquals(emptyList(), send(), "nothing is left to ask for")
    }

    @Test fun rapidTapsOnOneRoomEndAtTheLastOne() {
        start()
        plan.turn("bed", true)
        val add = send(answer = false).single()
        plan.turn("bed", false)
        // The server has not confirmed the add. A remove could arrive first and mean nothing.
        assertEquals(emptyList(), send())
        plan.turn("bed", true)
        assertEquals(emptyList(), send())
        plan.turn("bed", false)
        assertEquals(setOf("phone"), plan.state.on)
        hear(add)
        val undo = send().single()
        assertEquals("remove", undo.action)
        plan.turn("bed", true)
        assertEquals(emptyList(), send(), "it has to leave before it can come back")
        receipts[add.id] = RemoteReceipt(add.id, "add", "failed", "cancelled")
        assertEquals(emptyList(), finish(undo), "the viewer asked for this")
        assertEquals(listOf("add bed", "remove bed", "add bed"), requests() + send().map { "${it.action} ${it.targetIds?.single()}" })
    }

    @Test fun oneRoomThatFailsSaysSoAndLeavesTheOthersAlone() {
        start()
        plan.turn("bed", true)
        plan.turn("den", true)
        val (bed, den) = send()
        assertEquals(listOf(RoomsPlan.Failure("bed", "timeout")), finish(bed, "timeout"))
        assertEquals(setOf("phone", "den"), plan.state.on)
        assertEquals("timeout", plan.state.failures["bed"]?.reason)
        finish(den)
        assertEquals(setOf("phone", "den"), plan.state.playing)
        assertEquals("timeout", plan.state.failures["bed"]?.reason, "the row keeps its reason")
        plan.turn("bed", true)
        assertTrue(plan.state.failures.isEmpty())
    }

    @Test fun aBusyRoomIsAskedAgainWhenAnotherChangeSettlesOrAfterAWhile() {
        start()
        plan.turn("bed", true)
        plan.turn("den", true)
        val (bed, den) = send()
        // An older server takes one change at a time.
        assertEquals(emptyList(), plan.rejected(den.id, conflict = true, reason = "conflict"))
        assertEquals(setOf("bed", "den"), plan.state.joining, "the viewer does not see the detour")
        assertEquals(emptyList(), send(), "not again at once")
        finish(bed)
        val again = send().single()
        assertEquals(listOf("den"), again.targetIds)
        plan.rejected(again.id, conflict = true, reason = "conflict")
        now = checkNotNull(plan.nextRetryAt)
        var last = send().single()
        repeat(20) {
            plan.rejected(last.id, conflict = true, reason = "conflict")
            now = plan.nextRetryAt ?: return@repeat
            last = send().single()
        }
        assertEquals("conflict", plan.state.failures["den"]?.reason, "it does not ask for ever")
        assertNull(plan.nextRetryAt)
    }

    @Test fun playingOnlyThereIsAMoveFromOneScreenAndAnAddFirstFromSeveral() {
        start()
        plan.set(setOf("bed"))
        val move = send().single()
        assertEquals("move bed", requests().single())
        play(emptySet<String>().ifEmpty { setOf("bed") })
        devices = devices.map { if (it.id == "bed") tv("bed") else it }
        plan.observe(roster())
        assertEquals(setOf("bed"), plan.state.on, "between the two screens nothing plays, and the picker stays")
        assertTrue(plan.state.moving)
        finish(move)
        assertEquals(setOf("bed"), plan.state.playing)
        assertEquals("bed", plan.state.source?.id)

        sent.clear()
        start("bed", "den")
        plan.set(setOf("attic"))
        val add = send().single()
        assertEquals("add", add.action, "the others keep playing until the new one does")
        finish(add)
        send()
        assertEquals(setOf("add attic", "remove bed", "remove den"), requests().toSet())
    }

    @Test fun aMoveThatFailsBringsTheSourceBack() {
        start()
        plan.set(setOf("bed"))
        val move = send().single()
        devices = devices.map { if (it.id == "phone") RemoteDevice("phone", "Phone", "android") else it }
        plan.observe(roster())
        devices = devices.map { if (it.id == "phone") phone.copy(sessionId = "again") else it }
        assertEquals(listOf(RoomsPlan.Failure("bed", "restored")), finish(move, "restored"))
        assertEquals(setOf("phone"), plan.state.on)
        assertEquals(setOf("phone"), plan.state.playing)
    }

    @Test fun aMoveTakenBackBeforeTheServerConfirmsItEndsWhereTheViewerWants() {
        start()
        plan.set(setOf("bed"))
        val move = send(answer = false).single()
        assertEquals("move", move.action)
        plan.set(setOf("phone"))
        assertEquals(emptyList(), send(), "the server may not have the move yet")
        assertEquals(setOf("phone"), plan.state.on)
        // Only its answer was lost. The move went through.
        hear(move)
        val asked = send()
        finish(move)
        val back = (asked + send()).single()
        assertEquals("phone", back.targetIds?.single())
        assertEquals("s-bed", back.sessionId, "it takes over from the room that plays now")
        finish(back)
        if (playing().size > 1) finish(send().single())
        assertEquals(setOf("phone"), playing())
        assertEquals(setOf("phone"), plan.state.on)
        assertEquals(emptyList(), send())
    }

    @Test fun theLastRoomStaysOnUntilAnotherHasJoined() {
        start()
        assertFalse(plan.turn("phone", false))
        plan.turn("bed", true)
        val add = send().single()
        assertTrue(plan.turn("phone", false))
        assertEquals(setOf("bed"), plan.state.on)
        assertEquals(emptyList(), send(), "nothing would be left to join")
        assertFalse(plan.turn("bed", false), "it is the last one that is on, although it does not play yet")
        finish(add)
        assertEquals("remove phone", send().single().let { "${it.action} ${it.targetIds?.single()}" })
    }

    @Test fun tradingTheOnlyRoomForAnotherBecomesAMoveWhenTheAccountHasOneStream() {
        start()
        plan.turn("bed", true)
        val add = send().single()
        plan.turn("phone", false)
        assertEquals(emptyList(), finish(add, "stream_limit_reached"), "the viewer gave the old room up")
        assertEquals(setOf("bed"), plan.state.on)
        finish(send().single())
        assertEquals(listOf("add bed", "move bed"), requests())
        assertEquals(setOf("bed"), plan.state.playing)

        // Switched off only after the refusal, it is too late: the row already said why.
        assertEquals("den", finish(turnOn("den"), "stream_limit_reached").single().room)
        // Refused again, although a room was switched off: then it is the limit after all.
        val attic = turnOn("attic")
        plan.turn("bed", false)
        finish(attic, "stream_limit_reached")
        assertEquals("stream_limit_reached", finish(send().single(), "stream_limit_reached").single().reason)
        assertEquals(setOf("bed"), plan.state.on)
    }

    @Test fun tradingRoomsOfAGroupFreesAStreamFirstWhenNoneIsLeft() {
        start("bed", "den")
        plan.set(setOf("attic"))
        finish(send().single(), "stream_limit_reached")
        assertEquals("remove den", send().single().let { "${it.action} ${it.targetIds?.single()}" }, "one of them plays on")
        finish(sent.last())
        assertEquals("move attic", send().single().let { "${it.action} ${it.targetIds?.single()}" })

        sent.clear()
        start("bed", "den")
        plan.turn("attic", true)
        val add = send().single()
        plan.turn("den", false)
        val remove = send().single()
        assertEquals(emptyList(), finish(add, "stream_limit_reached"))
        assertEquals(emptyList(), send(), "den still holds its stream")
        finish(remove)
        assertEquals("add attic", send().single().let { "${it.action} ${it.targetIds?.single()}" })
    }

    private fun turnOn(room: String): RemoteOperation {
        plan.turn(room, true)
        return send().single()
    }

    @Test fun roomsThatWereToTakeOverAndFailLeaveTheOldOnePlaying() {
        start()
        plan.turn("bed", true)
        plan.turn("phone", false)
        finish(send().single(), "declined")
        assertEquals(setOf("phone"), plan.state.on)
        assertEquals(emptyList(), send())
    }

    @Test fun aJoinSomebodyElseCancelledIsNotAskedForAgain() {
        start()
        plan.turn("bed", true)
        assertEquals(emptyList(), finish(send().single(), "cancelled"), "Stop everywhere was pressed on another device")
        assertEquals(setOf("phone"), plan.state.on)
        assertEquals(emptyList(), send())

        plan.turn("bed", true)
        plan.turn("den", true)
        val (bed, den) = send()
        // Everything ended while the rooms were on their way. The next title is a new choice.
        play(emptySet())
        receipts[bed.id] = RemoteReceipt(bed.id, "add", "failed", "cancelled")
        receipts[den.id] = RemoteReceipt(den.id, "add", "failed", "source_changed")
        plan.observe(roster())
        assertTrue(plan.state.on.isEmpty())
        play(setOf("phone"))
        plan.observe(roster())
        assertEquals(setOf("phone"), plan.state.on)
        assertEquals(emptyList(), send())
    }

    @Test fun onlyARoomThatStillWaitsAsksToBeTriedAgain() {
        start()
        plan.turn("bed", true)
        plan.rejected(send().single().id, conflict = true, reason = "conflict")
        now = checkNotNull(plan.nextRetryAt)
        send()
        assertNull(plan.nextRetryAt, "its request is under way")
        now += 60_000
        assertNull(plan.nextRetryAt)
    }

    @Test fun stoppingEverythingStillFollowsATitleThatIsOnItsWay() {
        start()
        plan.set(setOf("bed"))
        val move = send().single()
        plan.stop()
        assertTrue(plan.state.joining.isEmpty(), "nothing is wanted any more")
        play(emptySet())
        plan.observe(roster())
        assertTrue(plan.underWay.isNotEmpty(), "it has not arrived yet")
        assertEquals(emptyList(), finish(move))
        assertFalse(plan.underWay.isNotEmpty())
        assertEquals("bed", plan.state.source?.id, "this is what has to stop now")
        assertEquals(emptyList(), send())
    }

    @Test fun aRoomThatCannotBeTakenBackInTimeLeavesOnceItHasJoined() {
        val refusals = listOf<(RemoteOperation) -> List<RoomsPlan.Failure>>(
            { plan.rejected(it.id, conflict = true, reason = "conflict") },
            { plan.rejected(it.id, conflict = false, reason = "failed") },
            // The server took it first, and could not carry it out.
            { hear(it); finish(it, "timeout") },
        )
        for (refuse in refusals) {
            receipts.clear()
            start()
            plan.turn("bed", true)
            val add = send().single()
            plan.turn("bed", false)
            val undo = send(answer = false).single()
            assertEquals("remove", undo.action)
            assertEquals(emptyList(), refuse(undo), "the row already says off")
            plan.observe(roster())
            assertEquals(setOf("phone"), plan.state.on, "the viewer's choice stands")
            // The server had already started it.
            finish(add)
            assertEquals(setOf("phone"), plan.state.on)
            now += 10_000
            assertEquals("remove", send().single().action)
        }
    }

    @Test fun withoutAMoveARoomThatGetsNoStreamSaysSoAndTheOldOnePlaysOn() {
        start()
        plan.turn("bed", true)
        plan.turn("phone", false)
        val failed = mutableListOf<RoomsPlan.Failure>()
        repeat(5) {
            plan.next(canMove = false, canGroup = true).forEach {
                assertEquals("add", it.action)
                hear(it)
                failed += finish(it, "stream_limit_reached")
            }
            now += 10_000
        }
        assertEquals(listOf(RoomsPlan.Failure("bed", "stream_limit_reached")), failed)
        assertEquals("stream_limit_reached", plan.state.failures["bed"]?.reason)
        assertEquals(setOf("phone"), plan.state.on)
        assertTrue(plan.state.joining.isEmpty())
    }

    @Test fun aRoomThatWouldNotStopIsNotSaidToHaveNotStarted() {
        start("phone", "bed")
        plan.turn("bed", false)
        val failure = finish(send().single(), "timeout").single()
        assertEquals(RoomsPlan.Failure("bed", "timeout", leaving = true), failure)
        assertEquals(setOf("phone", "bed"), plan.state.on)
        assertTrue(plan.state.failures.getValue("bed").leaving)
    }

    @Test fun everywhereGoesBackToTheRoomsFromBefore() {
        start("phone", "den")
        val tvs = setOf("bed", "den", "attic")
        plan.everywhere(tvs, on = true, home = "phone")
        assertEquals(setOf("phone") + tvs, plan.state.on)
        assertEquals(setOf("add bed", "add attic"), send().map { "${it.action} ${it.targetIds?.single()}" }.toSet())
        plan.everywhere(tvs, on = false, home = "phone")
        assertEquals(setOf("phone", "den"), plan.state.on)
    }

    @Test fun aNewLeaderAnEpisodeAndARestartKeepTheRoomsAndTheirWishes() {
        start()
        plan.turn("bed", true)
        plan.turn("den", true)
        val (bed, den) = send()
        finish(bed)
        assertEquals("bed", plan.state.source?.id, "a TV leads as soon as there is one")
        devices = devices.map { if (it.sessionId != null) it.copy(contentId = "next", sessionId = "${it.id}-2") else it }
        plan.observe(roster())
        assertEquals(setOf("phone", "bed"), plan.state.playing)
        assertEquals(setOf("den"), plan.state.joining)
        assertEquals("next", plan.state.source?.contentId)
        assertTrue(den.id in receipts)
    }

    @Test fun theRemoteFollowsATitleThatWasSentToAnotherTv() {
        start("bed", "den")
        plan.turn("bed", false)
        finish(send().single())
        val (ended, to) = checkNotNull(plan.departures())
        assertEquals(listOf("s-bed"), ended)
        assertEquals("den", to.id)
        assertNull(plan.departures(), "said once")
        // A TV somebody switched off themselves is not one the viewer sent away.
        plan.turn("bed", true)
        finish(send().single())
        play(setOf("den"))
        plan.observe(roster())
        assertNull(plan.departures())
    }
}
