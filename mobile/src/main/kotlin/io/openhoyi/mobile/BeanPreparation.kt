package io.openhoyi.mobile

import io.openhoyi.bean.BeanInventory
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** Durable preparation intent, separate from both stock and machine state. Never rolls stock back. */
internal class BeanPreparation(
    private val storage: Storage,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    companion object {
        /** Passive physical lever shots only auto-claim a confirmed dose within this window. */
        const val PASSIVE_CLAIM_WINDOW_MS: Long = 2L * 60L * 60L * 1000L
    }
    interface Storage { fun read(): String?; fun write(value: String) }
    data class Dose(val eventId:String,val batchId:String,val beanId:String,val beanName:String,
        val amountMg:Long,val attempted:Boolean=false,val confirmed:Boolean=false,val shotId:String?=null,
        val associated:Boolean=false)
    private data class State(
        val dose: Dose?,
        val usedIds: Set<String>,
        val confirmedAtMs: Long? = null,
        val passiveClaimed: Boolean = false,
    )
    private var state = storage.read()?.let(::decode) ?: State(null, emptySet())
    @Synchronized fun current():Dose? = state.dose
    @Synchronized fun confirmedAtMs(): Long? = state.confirmedAtMs.takeIf { state.dose?.confirmed == true }
    @Synchronized fun isPassiveClaimed(shotId: String): Boolean =
        shotId.isNotBlank() && state.passiveClaimed && state.dose?.shotId == shotId
    @Synchronized fun select(eventId:String,batchId:String,beanId:String,beanName:String,amountMg:Long) {
        check(state.dose?.let { it.attempted && !it.associated } != true) { "Resolve existing consumption first" }
        require(eventId !in state.usedIds) { "Preparation ID already used" }
        val dose=Dose(eventId,batchId,beanId,beanName,amountMg)
        validate(dose)
        commit(State(dose, state.usedIds + eventId, confirmedAtMs = null, passiveClaimed = false))
    }
    /** Atomic one-step selection and stock confirmation; validates stock before mutating state. */
    @Synchronized fun selectAndConfirm(eventId:String,batchId:String,beanId:String,beanName:String,amountMg:Long,inventory:BeanInventory):Dose {
        check(state.dose?.let { it.attempted && !it.associated } != true) { "Resolve existing consumption first" }
        require(eventId !in state.usedIds) { "Preparation ID already used" }
        val batch = requireNotNull(inventory.batches().firstOrNull { it.batch.id == batchId && it.batch.bean.id == beanId }) {
            "Selected bean batch unavailable"
        }
        require(amountMg > 0 && amountMg <= batch.balanceMg) { "Insufficient batch balance" }
        select(eventId, batchId, beanId, beanName, amountMg)
        return confirm(inventory)
    }
    @Synchronized fun cancel() {
        check(state.dose?.let {it.attempted && !it.confirmed} != true) { "Consumption outcome needs reconciliation" }
        check(state.dose?.let {it.shotId!=null && !it.associated} != true) { "Journal association still pending" }
        commit(state.copy(dose = null, confirmedAtMs = null, passiveClaimed = false)) // A confirmed dose remains in the stock ledger; no refund.
    }
    /** Explicitly discard only after checking the authoritative ledger; never creates a refund. */
    @Synchronized fun discard(inventory:BeanInventory) {
        val dose=state.dose ?: return
        check(dose.shotId==null || dose.associated) { "Journal association still pending" }
        inventory.events().firstOrNull {it.eventId==dose.eventId}?.let {
            require(it.batchId==dose.batchId && it.deltaMg == -dose.amountMg &&
                it.kind == io.openhoyi.bean.InventoryEventKind.CONSUME) { "Conflicting consumption event" }
        }
        commit(state.copy(dose = null, confirmedAtMs = null, passiveClaimed = false))
    }
    @Synchronized fun confirm(inventory:BeanInventory):Dose {
        var dose=requireNotNull(state.dose)
        check(dose.shotId==null) { "Dose already assigned to a shot" }
        if(dose.confirmed) return verifyConfirmed(inventory)
        require(inventory.batches().any {it.batch.id==dose.batchId && it.batch.bean.id==dose.beanId}) {
            "Selected bean batch unavailable"
        }
        if(!dose.attempted) {
            dose=dose.copy(attempted=true)
            commit(state.copy(dose=dose)) // Persist stable ID before touching inventory.
        }
        val now = clock()
        val event = inventory.consume(dose.eventId, dose.batchId, dose.amountMg, occurredAtEpochMs = now)
        val confirmed = dose.copy(confirmed = true)
        commit(state.copy(dose = confirmed, confirmedAtMs = event.occurredAtEpochMs ?: now, passiveClaimed = false))
        return confirmed
    }
    @Synchronized fun verifyConfirmed(inventory:BeanInventory):Dose {
        val dose=requireNotNull(state.dose)
        require(dose.confirmed)
        require(inventory.events().any {it.eventId==dose.eventId && it.batchId==dose.batchId &&
            it.deltaMg == -dose.amountMg && it.kind==io.openhoyi.bean.InventoryEventKind.CONSUME}) {
            "Confirmed preparation has no matching consumption"
        }
        return dose
    }
    @Synchronized fun claim(shotId:String):Dose? {
        require(shotId.isNotBlank())
        val dose=state.dose?.takeIf {it.confirmed} ?: return null
        if(dose.shotId!=null) return dose.takeIf {it.shotId==shotId}
        val assigned=dose.copy(shotId=shotId)
        commit(state.copy(dose = assigned, passiveClaimed = false))
        return assigned
    }
    /**
     * Claims a confirmed, unclaimed dose for a committed physical-lever extraction only when
     * confirmed within [maxAgeMs] of [nowMs]. Legacy doses lacking a timestamp are never
     * silently claimed to avoid misattributing stale preparations.
     */
    @Synchronized fun claimPassive(
        shotId: String,
        nowMs: Long = clock(),
        maxAgeMs: Long = PASSIVE_CLAIM_WINDOW_MS,
    ): Dose? {
        require(shotId.isNotBlank())
        require(maxAgeMs > 0L)
        val dose = state.dose?.takeIf { it.confirmed } ?: return null
        if (dose.shotId != null) return dose.takeIf { it.shotId == shotId && state.passiveClaimed }
        val confirmedAt = state.confirmedAtMs ?: return null
        val ageMs = nowMs - confirmedAt
        if (ageMs < 0L || ageMs > maxAgeMs) return null
        val assigned = dose.copy(shotId = shotId)
        commit(state.copy(dose = assigned, passiveClaimed = true))
        return assigned
    }
    /** The start owner must have definitive proof that this shot did not dispatch. */
    @Synchronized fun releaseUnsentClaim(shotId:String) {
        val dose=state.dose?.takeIf {it.shotId==shotId && !it.associated} ?: return
        commit(state.copy(dose = dose.copy(shotId = null), passiveClaimed = false))
    }
    /** Releases an unassociated passive claim when the passive release is discarded as a rinse. */
    @Synchronized fun releasePassiveClaim(shotId: String): Boolean {
        val dose = state.dose?.takeIf { it.shotId == shotId && !it.associated && state.passiveClaimed } ?: return false
        commit(state.copy(dose = dose.copy(shotId = null), passiveClaimed = false))
        return true
    }
    /**
     * Reverts a passive-lever bean association back to pending so an accidental >12s flush
     * does not consume the user's prepared dose. Never alters stock ledger.
     */
    @Synchronized fun undoPassiveAssociation(
        shotId: String,
        journal: BrewJournal,
        inventory: BeanInventory,
    ): Boolean {
        val dose = state.dose?.takeIf { it.shotId == shotId && state.passiveClaimed } ?: return false
        verifyConfirmed(inventory)
        if (dose.associated) {
            synchronized(journal) {
                val entry = journal.find(shotId)
                if (entry != null) {
                    val notes = entry.notes
                    if (notes.beanId == dose.beanId && notes.doseMg == dose.amountMg) {
                        journal.edit(shotId, notes.copy(beanId = null, beanName = null, doseMg = null))
                    }
                }
            }
        }
        commit(state.copy(dose = dose.copy(shotId = null, associated = false), passiveClaimed = false))
        return true
    }
    @Synchronized fun markAssociated(shotId:String) {
        val dose=requireNotNull(state.dose)
        require(dose.shotId==shotId && dose.confirmed)
        if(!dose.associated) commit(state.copy(dose=dose.copy(associated=true)))
    }
    @Synchronized fun associatePending(journal:BrewJournal,inventory:BeanInventory) {
        val dose=state.dose?.takeIf {it.shotId!=null && !it.associated} ?: return
        verifyConfirmed(inventory)
        val shotId=requireNotNull(dose.shotId)
        synchronized(journal) {
            if (state.passiveClaimed && journal.isHiddenRinse(shotId)) {
                releasePassiveClaim(shotId)
                return
            }
            val found = journal.find(shotId)
            if (found == null && state.passiveClaimed) {
                // Passive rinse records may have been compacted away by BrewJournal before association.
                releasePassiveClaim(shotId)
                return
            }
            val entry = requireNotNull(found) { "Cannot invent a shot through preparation" }
            // Reserve the dose through scale preflight. A later cancellation may prove no START was sent.
            if (entry.observation.status == "STARTING") return
            // Passive lever shots wait until terminal status so a short rinse correction can still release the claim.
            if (state.passiveClaimed && entry.observation.status == "RUNNING") return
            // A failed local release can be retried from the durable, definitive history outcome.
            if (entry.observation.status == "NOT_STARTED") {
                releaseUnsentClaim(shotId)
                return
            }
            if (state.passiveClaimed && isShortManualRinse(
                    entry.observation.curveId,
                    ended = entry.observation.status == "ENDED",
                    seconds = entry.observation.observedMachineElapsedSeconds,
                    interrupted = entry.observation.machineTimingInterrupted,
                )) {
                releasePassiveClaim(shotId)
                return
            }
            val notes=entry.notes
            journal.edit(shotId,notes.copy(beanId=notes.beanId ?: dose.beanId,
                beanName=notes.beanName ?: dose.beanName,doseMg=notes.doseMg ?: dose.amountMg))
            markAssociated(shotId)
        }
    }
    private fun validate(dose:Dose) {
        require(listOf(dose.eventId,dose.batchId,dose.beanId).all {it.isNotBlank() && it.length<=1000})
        require(dose.beanName.isNotBlank() && dose.beanName.length<=4096)
        require(dose.amountMg>0)
        require(!dose.confirmed || dose.attempted)
        require(dose.shotId==null || (dose.confirmed && dose.shotId.isNotBlank()))
        require(!dose.associated || dose.shotId!=null)
    }
    private fun commit(next:State) {
        val data=JSONObject().put("usedIds",JSONArray(next.usedIds.sorted()))
        val dose=next.dose
        data.put("dose",dose?.let { JSONObject().put("eventId",it.eventId).put("batchId",it.batchId)
            .put("beanId",it.beanId).put("beanName",it.beanName).put("amountMg",it.amountMg)
            .put("attempted",it.attempted).put("confirmed",it.confirmed).put("shotId",it.shotId ?: JSONObject.NULL)
            .put("associated",it.associated) } ?: JSONObject.NULL)
        if (next.confirmedAtMs != null) data.put("confirmedAtMs", next.confirmedAtMs)
        if (next.passiveClaimed) data.put("passiveClaimed", true)
        val payload=data.toString()
        storage.write(JSONObject().put("version",1).put("payload",payload).put("sha256",hash(payload)).toString())
        state=next
    }
    private fun decode(value:String):State {
        try {
            val root=JSONObject(value)
            require(root.getInt("version")==1)
            val payload=root.getString("payload")
            require(root.getString("sha256")==hash(payload))
            val data=JSONObject(payload)
            val ids=data.getJSONArray("usedIds")
            val used=(0 until ids.length()).map {ids.getString(it)}
            require(used.toSet().size==used.size && used.all {it.isNotBlank()})
            val dose=if(data.isNull("dose")) null else data.getJSONObject("dose").let {
                Dose(it.getString("eventId"),it.getString("batchId"),it.getString("beanId"),it.getString("beanName"),
                    it.getLong("amountMg"),it.getBoolean("attempted"),it.getBoolean("confirmed"),
                    if(it.isNull("shotId")) null else it.getString("shotId"),it.optBoolean("associated",false))
            }
            val confirmedAtMs = if (data.has("confirmedAtMs") && !data.isNull("confirmedAtMs")) data.getLong("confirmedAtMs") else null
            val passiveClaimed = data.optBoolean("passiveClaimed", false)
            dose?.let { validate(it); require(it.eventId in used) }
            if (passiveClaimed) require(dose?.shotId != null && dose.confirmed)
            return State(dose, used.toSet(), confirmedAtMs = confirmedAtMs, passiveClaimed = passiveClaimed)
        } catch(error:Exception) { throw IllegalStateException("Preparation unavailable; original data retained",error) }
    }
    private fun hash(value:String):String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") {"%02x".format(it)}
}
