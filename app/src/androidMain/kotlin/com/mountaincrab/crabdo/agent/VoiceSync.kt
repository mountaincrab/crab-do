package com.mountaincrab.crabdo.agent

import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.*
import com.mountaincrab.crabdo.data.local.dao.VoiceDao
import com.mountaincrab.crabdo.data.local.entity.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await

class VoiceSync(
    private val dao: VoiceDao,
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth
) {
    private val mutex = Mutex()
    private fun root(uid: String): DocumentReference {
        check(auth.currentUser?.uid == uid)
        return db.collection("users").document(uid).collection("voiceThreads").document("main")
    }

    fun watch(uid: String) = callbackFlow {
        val registration = root(uid).addSnapshotListener(MetadataChanges.INCLUDE) { doc, error ->
            if (error != null) close(error)
            else if (doc != null && !doc.metadata.hasPendingWrites()) trySend(!doc.metadata.isFromCache)
        }
        awaitClose { registration.remove() }
    }.conflate()

    // The worker calls this only for accounts which have used chat.
    suspend fun flush(uid: String) {
        if (dao.thread(uid) != null) sync(uid)
    }

    suspend fun sync(uid: String): VoiceThread = mutex.withLock {
        val ref = root(uid)
        // A transaction orders one message and its optional receipt. It never runs tools.
        while (true) {
            val pending = dao.pending(uid)
            if (pending.isNotEmpty()) publish(ref, pending)
            val head = ref.get(Source.SERVER).await()
            val generation = head.getLong("generation") ?: 0L
            val local = dao.thread(uid)
            val after = if (local?.generation == generation) local.lastSeq else head.getLong("clearedThrough") ?: 0L
            val end = head.getLong("lastSeq") ?: 0L
            val thread = VoiceThread(uid, generation, end, head.getString("summary").orEmpty(),
                head.getLong("summarizedThroughSeq") ?: 0L, head.getLong("updatedAt") ?: 0L)
            val messages = mutableListOf<VoiceMessage>()
            val calls = mutableListOf<ToolCall>()
            if (after < end) {
                val docs = ref.collection("messages").whereGreaterThan("seq", after)
                    .whereLessThanOrEqualTo("seq", end).orderBy("seq").get(Source.SERVER).await()
                for (doc in docs) {
                    check(doc.getLong("generation") == generation)
                    messages += VoiceMessage(doc.id, uid, generation, doc.string("turnId"), doc.string("role"),
                        doc.string("text"), doc.getLong("createdAt")!!, doc.getLong("seq")!!)
                }
                check(messages.size.toLong() == end - after)
                val receipts = ref.collection("toolCalls").whereGreaterThan("seq", after)
                    .whereLessThanOrEqualTo("seq", end).get(Source.SERVER).await()
                for (doc in receipts) {
                    check(doc.getLong("generation") == generation)
                    calls += ToolCall(doc.id, uid, doc.id, doc.string("callId"), doc.string("name"),
                        doc.string("argsJson"), doc.string("status"), doc.string("resultJson"),
                        doc.getString("entityId"), doc.getString("beforeJson"), doc.getString("writtenVersion"))
                }
                check(messages.filter { it.role == "tool" }.map { it.messageId }.toSet() ==
                    calls.map { it.operationId }.toSet())
            }
            check(auth.currentUser?.uid == uid)
            dao.importPage(thread, messages, calls)
            if (head.getBoolean("purge") == true) purge(ref, generation)
            if (pending.size < 100) break
        }
        checkNotNull(dao.thread(uid))
    }

    private suspend fun publish(ref: DocumentReference, pending: List<VoiceMessage>) {
        val entries = pending.map { it to dao.call(it.userId, it.messageId) }
        db.runTransaction { tx ->
            val head = tx.get(ref)
            val generation = head.getLong("generation") ?: 0L
            var seq = head.getLong("lastSeq") ?: 0L
            val fresh = entries.filter { (m, _) ->
                m.generation == generation && !tx.get(ref.collection("messages").document(m.messageId)).exists()
            }
            for ((m, c) in fresh) {
                val order = mapOf("generation" to generation, "seq" to ++seq)
                tx.set(ref.collection("messages").document(m.messageId), order + mapOf(
                    "turnId" to m.turnId, "role" to m.role, "text" to m.text, "createdAt" to m.createdAt))
                if (c != null) tx.set(ref.collection("toolCalls").document(c.operationId), order + mapOf(
                    "messageId" to m.messageId, "callId" to c.callId, "name" to c.name, "argsJson" to c.argsJson,
                    "status" to c.status, "resultJson" to c.resultJson, "entityId" to c.entityId,
                    "beforeJson" to c.beforeJson, "writtenVersion" to c.writtenVersion))
            }
            if (fresh.isNotEmpty()) tx.set(ref, mapOf("generation" to generation, "lastSeq" to seq,
                "updatedAt" to System.currentTimeMillis()), SetOptions.merge())
            true
        }.await()
    }

    suspend fun summarize(head: VoiceThread, through: Long, summary: String) {
        val ref = root(head.userId)
        db.runTransaction { tx ->
            val current = tx.get(ref)
            if (current.getLong("generation") == head.generation &&
                (current.getLong("summarizedThroughSeq") ?: 0L) == head.summarizedThroughSeq &&
                current.getLong("lastSeq") == head.lastSeq) {
                tx.update(ref, mapOf("summary" to summary, "summarizedThroughSeq" to through))
            }
            true
        }.await()
    }

    suspend fun clear(uid: String) {
        val ref = root(uid)
        db.runTransaction { tx ->
            val head = tx.get(ref)
            val end = head.getLong("lastSeq") ?: 0L
            tx.set(ref, mapOf("generation" to (head.getLong("generation") ?: 0L) + 1,
                "lastSeq" to end, "clearedThrough" to end, "summary" to "",
                "summarizedThroughSeq" to end, "purge" to true, "updatedAt" to System.currentTimeMillis()))
        }.await()
        sync(uid)
    }

    private suspend fun purge(ref: DocumentReference, generation: Long) {
        for (name in listOf("messages", "toolCalls")) {
            while (true) {
                val old = ref.collection(name).whereLessThan("generation", generation).limit(400)
                    .get(Source.SERVER).await().documents
                if (old.isEmpty()) break
                db.runBatch { batch -> old.forEach { batch.delete(it.reference) } }.await()
            }
        }
        db.runTransaction { tx ->
            if (tx.get(ref).getLong("generation") == generation) tx.update(ref, "purge", false)
            true
        }.await()
    }

    private fun DocumentSnapshot.string(key: String) = requireNotNull(getString(key))
}
