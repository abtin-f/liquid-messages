package com.liquidglass.messages.data.sms

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import androidx.core.content.ContextCompat
import com.liquidglass.messages.data.model.Contact
import com.liquidglass.messages.data.model.Conversation
import com.liquidglass.messages.data.model.Message
import com.liquidglass.messages.data.model.MessageStatus
import com.liquidglass.messages.data.mms.MmsCoordinator
import com.liquidglass.messages.data.mms.MmsStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * [SmsRepository] backed directly by the system Telephony provider. No private
 * database is kept; the provider is the single source of truth and we observe it
 * with [ContentObserver]s, surfacing changes as cold [Flow]s.
 *
 * Every provider interaction runs on [ioDispatcher] and is wrapped to degrade
 * gracefully on missing permissions (SecurityException) or OEM provider quirks.
 */
class SmsRepositoryImpl(
    private val context: Context,
    private val sender: SmsSender,
    private val contactsHelper: ContactsHelper,
    private val ioDispatcher: CoroutineDispatcher,
    private val mmsStore: MmsStore,
    private val mms: MmsCoordinator,
    private val trash: com.liquidglass.messages.data.local.TrashStore? = null,
) : SmsRepository {

    private val appContext: Context = context.applicationContext
    private val resolver get() = appContext.contentResolver
    private val inboxCache = com.liquidglass.messages.data.local.ConversationCache(appContext)

    override fun cachedConversations(): List<Conversation>? = inboxCache.load()?.let(::visibleOnly)

    // --- permissions -------------------------------------------------------

    private fun hasReadSms(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.READ_SMS
        ) == PackageManager.PERMISSION_GRANTED

    // --- conversations -----------------------------------------------------

    override fun observeConversations(): Flow<List<Conversation>> = callbackFlow {
        // Re-read and emit on every provider change; collisions are coalesced by
        // the single-capacity conflated channel so we never queue stale reads.
        suspend fun emitSnapshot() {
            // A provider hiccup must not blank the inbox (or overwrite the
            // cache with an empty list): keep what is shown and retry once.
            val fresh = readConversationsOrNull()
                ?: run { kotlinx.coroutines.delay(RETRY_DELAY_MS); readConversationsOrNull() }
                ?: return
            trySend(fresh)
            if (hasReadSms()) inboxCache.save(fresh)
        }

        // Show the last known inbox immediately; the real read follows.
        inboxCache.load()?.let { trySend(visibleOnly(it)) }

        // One reader, debounced: a single send fires several provider
        // notifications, which used to start several full reads in parallel.
        val changes = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                changes.trySend(Unit)
            }
        }
        // Observe both the unified mms-sms surface and plain sms, since OEMs
        // notify on different uris.
        resolver.registerContentObserver(Telephony.MmsSms.CONTENT_URI, true, observer)
        resolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, observer)
        resolver.registerContentObserver(CONVERSATIONS_URI, true, observer)
        // Deleting / recovering changes what's visible without touching the provider.
        // (drop(1): the StateFlow's current value is not a change, and used to
        // trigger a second full read right after the first.)
        trash?.let { t -> launch { t.state.drop(1).collect { changes.trySend(Unit) } } }

        launch {
            emitSnapshot()
            for (unit in changes) {
                kotlinx.coroutines.delay(CHANGE_DEBOUNCE_MS)
                changes.tryReceive()
                emitSnapshot()
            }
        }

        awaitClose { resolver.unregisterContentObserver(observer) }
    }
        .conflate()
        .flowOn(ioDispatcher)

    /** The inbox, or null when the provider failed (as opposed to being empty). */
    private suspend fun readConversationsOrNull(): List<Conversation>? = withContext(ioDispatcher) {
        if (!hasReadSms()) return@withContext emptyList()
        try {
            visibleOnly(readConversations())
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun getConversations(): List<Conversation> =
        withContext(ioDispatcher) {
            if (!hasReadSms()) return@withContext emptyList()
            try {
                visibleOnly(readConversations())
            } catch (_: SecurityException) {
                emptyList()
            } catch (_: Exception) {
                emptyList()
            }
        }

    /**
     * Builds the conversation list by grouping content://sms by thread_id. This
     * is more portable than the `?simple=true` thread summary, which several OEM
     * providers omit columns from, and lets us compute an accurate unread count.
     */
    private suspend fun readConversations(): List<Conversation> =
        runCatching { readConversationsFast() }.getOrNull() ?: readConversationsByScan()

    /**
     * Fast path: the provider's own threads table already has one row per
     * conversation (date, snippet, count, participants), so the inbox needs a
     * handful of small queries instead of walking every message on the phone.
     * Returns null when an OEM provider lacks the table or columns; the full
     * scan below is then the fallback.
     */
    private suspend fun readConversationsFast(): List<Conversation>? {
        class Row(val id: Long, val date: Long, val count: Int, val recipientIds: List<Long>, val snippet: String)

        val rows = ArrayList<Row>()
        resolver.query(
            CONVERSATIONS_URI.buildUpon().appendQueryParameter("simple", "true").build(),
            arrayOf("_id", "date", "message_count", "recipient_ids", "snippet"),
            null, null, "date DESC",
        )?.use { c ->
            while (c.moveToNext()) {
                val count = c.getInt(2)
                if (count <= 0) continue
                rows += Row(
                    id = c.getLong(0),
                    date = c.getLong(1),
                    count = count,
                    recipientIds = c.getString(3)?.split(' ')?.mapNotNull { it.trim().toLongOrNull() }.orEmpty(),
                    snippet = c.getString(4).orEmpty(),
                )
            }
        } ?: return null
        if (rows.isEmpty()) return null

        val canonical = HashMap<Long, String>()
        resolver.query(Uri.parse("content://mms-sms/canonical-addresses"), null, null, null, null)?.use { c ->
            val idCol = c.getColumnIndex("_id")
            val addrCol = c.getColumnIndex("address")
            if (idCol >= 0 && addrCol >= 0) {
                while (c.moveToNext()) canonical[c.getLong(idCol)] = c.getString(addrCol).orEmpty()
            }
        }

        // Unread SMS per thread: only unread rows are touched.
        val unread = HashMap<Long, Int>()
        resolver.query(
            Telephony.Sms.CONTENT_URI, arrayOf(SmsColumns.THREAD_ID),
            "${SmsColumns.READ} = 0 AND ${SmsColumns.TYPE} = ${SmsColumns.MESSAGE_TYPE_INBOX}", null, null,
        )?.use { c -> while (c.moveToNext()) unread.merge(c.getLong(0), 1, Int::plus) }

        // Direction of the newest SMS per thread (preview colour), from recent rows only.
        val outgoing = HashMap<Long, Boolean>()
        resolver.query(
            Telephony.Sms.CONTENT_URI, arrayOf(SmsColumns.THREAD_ID, SmsColumns.TYPE),
            null, null, "${SmsColumns.DATE} DESC LIMIT 500",
        )?.use { c ->
            while (c.moveToNext()) {
                val t = c.getLong(0)
                if (!outgoing.containsKey(t)) outgoing[t] = c.getInt(1) != SmsColumns.MESSAGE_TYPE_INBOX
            }
        }

        // Only recent MMS: the threads table already has every count and date.
        val mmsSummaries = mmsStore.threadSummaries(recentRows = RECENT_MMS_ROWS)
        val result = ArrayList<Conversation>(rows.size)
        for (row in rows) {
            val recipients = row.recipientIds.mapNotNull { canonical[it]?.takeIf(String::isNotBlank) }
            val address = recipients.firstOrNull() ?: continue
            val mms = mmsSummaries[row.id]
            // The threads table may hold an undecoded MMS subject; prefer our own
            // MMS summary whenever an MMS is the newest message.
            val mmsNewest = mms != null && mms.dateMillis >= row.date - 1000
            val snippet = if (mmsNewest || row.snippet.isBlank()) mms?.snippet ?: row.snippet else row.snippet
            val contact = contactsHelper.resolveContact(address)
            result += Conversation(
                threadId = row.id,
                address = address,
                contactName = contact.name,
                snippet = snippet,
                timestamp = maxOf(row.date, mms?.dateMillis ?: 0L),
                unreadCount = (unread[row.id] ?: 0) + (mms?.unread ?: 0),
                messageCount = row.count,
                isOutgoingSnippet = if (mmsNewest) mms!!.outgoing else outgoing[row.id] ?: false,
                photoUri = contact.photoUri,
                recipients = recipients,
                recipientNames = if (recipients.size > 1) recipients.map { contactsHelper.resolveContact(it).displayName } else emptyList(),
            )
        }
        result.sortByDescending { it.timestamp }
        return result
    }

    /** Portable fallback: builds the inbox by grouping every SMS row by thread. */
    private suspend fun readConversationsByScan(): List<Conversation> {
        data class Acc(
            var address: String,
            var snippet: String,
            var timestamp: Long,
            var messageCount: Int,
            var unreadCount: Int,
            var latestType: Int
        )

        val byThread = LinkedHashMap<Long, Acc>()

        // Scan without message bodies (the expensive column); only each
        // thread's newest body is fetched afterwards, in one batched query.
        val projection = arrayOf(
            SmsColumns.ID,
            SmsColumns.THREAD_ID,
            SmsColumns.ADDRESS,
            SmsColumns.DATE,
            SmsColumns.TYPE,
            SmsColumns.READ
        )
        val newestId = HashMap<Long, Long>()

        resolver.query(
            Telephony.Sms.CONTENT_URI,
            projection,
            null,
            null,
            "${SmsColumns.DATE} DESC"
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val threadId = cursor.getLongOrZero(SmsColumns.THREAD_ID)
                if (threadId == 0L) continue

                val address = cursor.getStringOrNull(SmsColumns.ADDRESS)?.trim().orEmpty()
                val date = cursor.getLongOrZero(SmsColumns.DATE)
                val type = cursor.getIntOrDefault(SmsColumns.TYPE, SmsColumns.MESSAGE_TYPE_INBOX)
                val read = cursor.getIntOrDefault(SmsColumns.READ, 1)

                val acc = byThread[threadId]
                if (acc == null) {
                    // First (newest, since DESC) row for this thread defines the snippet.
                    newestId[threadId] = cursor.getLongOrZero(SmsColumns.ID)
                    byThread[threadId] = Acc(
                        address = address,
                        snippet = "",
                        timestamp = date,
                        messageCount = 1,
                        unreadCount = if (type == SmsColumns.MESSAGE_TYPE_INBOX && read == 0) 1 else 0,
                        latestType = type
                    )
                } else {
                    acc.messageCount += 1
                    if (acc.address.isEmpty() && address.isNotEmpty()) acc.address = address
                    if (type == SmsColumns.MESSAGE_TYPE_INBOX && read == 0) acc.unreadCount += 1
                }
            }
        }

        if (newestId.isNotEmpty()) {
            val threadOf = newestId.entries.associate { (thread, id) -> id to thread }
            threadOf.keys.chunked(400).forEach { ids ->
                resolver.query(
                    Telephony.Sms.CONTENT_URI,
                    arrayOf(SmsColumns.ID, SmsColumns.BODY),
                    "${SmsColumns.ID} IN (${ids.joinToString(",")})",
                    null,
                    null,
                )?.use { c ->
                    while (c.moveToNext()) {
                        val thread = threadOf[c.getLongOrZero(SmsColumns.ID)] ?: continue
                        byThread[thread]?.snippet = c.getStringOrNull(SmsColumns.BODY).orEmpty()
                    }
                }
            }
        }

        // Fold in MMS: newer MMS take over the snippet; MMS-only (e.g. group)
        // threads get their participants from the threads table.
        val mmsSummaries = mmsStore.threadSummaries()
        val threadRecipients = readThreadRecipients()
        val outgoingByThread = HashMap<Long, Boolean>()
        byThread.forEach { (id, acc) -> outgoingByThread[id] = acc.latestType != SmsColumns.MESSAGE_TYPE_INBOX }
        for ((threadId, m) in mmsSummaries) {
            val acc = byThread[threadId]
            if (acc == null) {
                val address = threadRecipients[threadId]?.firstOrNull().orEmpty()
                byThread[threadId] = Acc(address, m.snippet, m.dateMillis, m.count, m.unread, 0)
                outgoingByThread[threadId] = m.outgoing
            } else {
                acc.messageCount += m.count
                acc.unreadCount += m.unread
                if (m.dateMillis > acc.timestamp) {
                    acc.snippet = m.snippet
                    acc.timestamp = m.dateMillis
                    outgoingByThread[threadId] = m.outgoing
                }
            }
        }

        // Resolve contact names (cached) and build the immutable model list.
        val result = ArrayList<Conversation>(byThread.size)
        for ((threadId, acc) in byThread) {
            val recipients = threadRecipients[threadId]?.takeIf { it.isNotEmpty() } ?: listOf(acc.address)
            val address = acc.address.ifBlank { recipients.first() }
            val contact: Contact = contactsHelper.resolveContact(address)
            val names = if (recipients.size > 1) {
                recipients.map { contactsHelper.resolveContact(it).displayName }
            } else {
                emptyList()
            }
            result.add(
                Conversation(
                    threadId = threadId,
                    address = address,
                    contactName = contact.name,
                    snippet = acc.snippet,
                    timestamp = acc.timestamp,
                    unreadCount = acc.unreadCount,
                    messageCount = acc.messageCount,
                    isOutgoingSnippet = outgoingByThread[threadId] ?: false,
                    photoUri = contact.photoUri,
                    recipients = recipients,
                    recipientNames = names,
                )
            )
        }

        result.sortByDescending { it.timestamp }
        return result
    }

    // --- messages ----------------------------------------------------------

    /** Recently opened threads, newest use last; a chat re-opens with no wait. */
    private val messageCache = object : LinkedHashMap<Long, List<Message>>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<Long, List<Message>>): Boolean = size > MESSAGE_CACHE_THREADS
    }

    /** Thread ids whose open chats should re-read now (see [refreshMessages]). */
    private val refreshRequests = kotlinx.coroutines.flow.MutableSharedFlow<Long>(
        extraBufferCapacity = 8,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )

    override fun cachedMessages(threadId: Long): List<Message>? =
        synchronized(messageCache) { messageCache[threadId] }

    override fun refreshMessages(threadId: Long) {
        refreshRequests.tryEmit(threadId)
    }

    override fun observeMessages(threadId: Long): Flow<List<Message>> = callbackFlow {
        var last: List<Message>? = cachedMessages(threadId)
        // A chat opened before shows its last known messages on the first frame.
        last?.let { trySend(it) }

        /** Reads and emits; false when the provider failed (nothing is emitted then). */
        suspend fun emitSnapshot(limit: Int? = null): Boolean {
            val fresh = readThreadOrNull(threadId, limit) ?: return false
            if (limit == null || fresh.size < limit) {
                synchronized(messageCache) { messageCache[threadId] = fresh }
            }
            if (fresh != last) {
                last = fresh
                trySend(fresh)
            }
            return true
        }

        suspend fun emitFull() {
            // A failed read used to emit an EMPTY list, which blanked the chat
            // until the next change ("leave and re-open to see the message").
            if (!emitSnapshot()) {
                kotlinx.coroutines.delay(RETRY_DELAY_MS)
                emitSnapshot()
            }
        }

        val changes = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                changes.trySend(Unit)
            }
        }
        resolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, observer)
        resolver.registerContentObserver(Telephony.MmsSms.CONTENT_URI, true, observer)
        resolver.registerContentObserver(Telephony.Mms.CONTENT_URI, true, observer)
        trash?.let { t -> launch { t.state.drop(1).collect { changes.trySend(Unit) } } }
        launch { refreshRequests.collect { if (it == threadId) changes.trySend(Unit) } }

        launch {
            if (last == null) {
                // First open: paint the newest messages at once, then the history.
                val partial = readThreadOrNull(threadId, FIRST_PAINT_MESSAGES)
                if (partial != null) {
                    last = partial
                    trySend(partial)
                    if (partial.size < FIRST_PAINT_MESSAGES) {
                        synchronized(messageCache) { messageCache[threadId] = partial }
                    }
                }
                if (partial == null || partial.size >= FIRST_PAINT_MESSAGES) emitFull()
            } else {
                emitFull()
            }
            for (unit in changes) {
                // Shorter than the inbox: sent/delivered ticks should feel instant.
                kotlinx.coroutines.delay(CHANGE_DEBOUNCE_MS / 2)
                changes.tryReceive()
                emitFull()
            }
        }

        awaitClose { resolver.unregisterContentObserver(observer) }
    }
        .conflate()
        .flowOn(ioDispatcher)

    override suspend fun getMessages(threadId: Long): List<Message> =
        withContext(ioDispatcher) {
            readThreadOrNull(threadId, null)
                ?.also { fresh -> synchronized(messageCache) { messageCache[threadId] = fresh } }
                ?: emptyList()
        }

    /**
     * SMS + MMS of a thread merged into one timeline, oldest first; with [limit]
     * only the newest [limit]. Null when the provider failed.
     */
    private suspend fun readThreadOrNull(threadId: Long, limit: Int?): List<Message>? =
        withContext(ioDispatcher) {
            if (!hasReadSms()) return@withContext emptyList()
            try {
                val t = trash?.state?.value
                val merged = (readMessages(threadId, limit) + mmsStore.readThread(threadId, limit, throwOnError = true))
                    .filter { t == null || !t.hides(threadId, it.id, it.timestamp) }
                    .sortedBy { it.timestamp }
                if (limit != null && merged.size > limit) merged.takeLast(limit) else merged
            } catch (_: Exception) {
                null
            }
        }

    private fun readMessages(threadId: Long, limit: Int? = null): List<Message> {
        val projection = arrayOf(
            SmsColumns.ID,
            SmsColumns.THREAD_ID,
            SmsColumns.ADDRESS,
            SmsColumns.BODY,
            SmsColumns.DATE,
            SmsColumns.TYPE,
            SmsColumns.READ,
            SmsColumns.STATUS,
            SmsColumns.SUBSCRIPTION_ID
        )

        val messages = ArrayList<Message>()

        resolver.query(
            Telephony.Sms.CONTENT_URI,
            projection,
            "${SmsColumns.THREAD_ID} = ?",
            arrayOf(threadId.toString()),
            if (limit != null) "${SmsColumns.DATE} DESC LIMIT $limit" else "${SmsColumns.DATE} ASC"
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLongOrZero(SmsColumns.ID)
                val address = cursor.getStringOrNull(SmsColumns.ADDRESS)?.trim().orEmpty()
                val body = cursor.getStringOrNull(SmsColumns.BODY).orEmpty()
                val date = cursor.getLongOrZero(SmsColumns.DATE)
                val type = cursor.getIntOrDefault(SmsColumns.TYPE, SmsColumns.MESSAGE_TYPE_INBOX)
                val readInt = cursor.getIntOrDefault(SmsColumns.READ, 1)
                val statusRaw = cursor.getIntOrDefault(SmsColumns.STATUS, SmsColumns.STATUS_NONE)
                val subId = cursor.getIntOrDefault(SmsColumns.SUBSCRIPTION_ID, -1)

                val isOutgoing = type != SmsColumns.MESSAGE_TYPE_INBOX
                val status = mapStatus(type, statusRaw)

                messages.add(
                    Message(
                        id = id,
                        threadId = threadId,
                        address = address,
                        body = body,
                        timestamp = date,
                        isOutgoing = isOutgoing,
                        status = status,
                        subscriptionId = normalizeSubscriptionId(subId),
                        read = readInt != 0
                    )
                )
            }
        }

        if (limit != null) messages.reverse()
        return messages
    }

    /**
     * Maps the provider's `type` + `status` columns onto our [MessageStatus].
     *
     * `type` carries the lifecycle bucket (inbox/sent/outbox/failed/queued) and,
     * for outgoing messages, `status` refines it (complete = delivered).
     */
    private fun mapStatus(type: Int, status: Int): MessageStatus {
        return when (type) {
            SmsColumns.MESSAGE_TYPE_INBOX -> MessageStatus.RECEIVED
            SmsColumns.MESSAGE_TYPE_OUTBOX,
            SmsColumns.MESSAGE_TYPE_QUEUED -> MessageStatus.SENDING
            SmsColumns.MESSAGE_TYPE_FAILED -> MessageStatus.FAILED
            SmsColumns.MESSAGE_TYPE_SENT -> when (status) {
                SmsColumns.STATUS_COMPLETE -> MessageStatus.DELIVERED
                SmsColumns.STATUS_FAILED -> MessageStatus.FAILED
                SmsColumns.STATUS_PENDING -> MessageStatus.SENT
                else -> MessageStatus.SENT // STATUS_NONE / unknown
            }
            else -> MessageStatus.NONE
        }
    }

    // --- sending -----------------------------------------------------------

    override suspend fun sendMessage(
        address: String,
        body: String,
        subscriptionId: Int
    ): Result<Unit> = withContext(ioDispatcher) {
        try {
            val threadId = getOrCreateThreadId(address)

            // Insert an outbox row first so the UI reflects the message immediately.
            val values = ContentValues().apply {
                put(Telephony.Sms.ADDRESS, address)
                put(Telephony.Sms.BODY, body)
                put(Telephony.Sms.DATE, System.currentTimeMillis())
                put(Telephony.Sms.READ, 1)
                put(Telephony.Sms.SEEN, 1)
                put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_OUTBOX)
                // Only pin the thread id when we resolved a valid one; otherwise
                // let the provider assign one from the address on insert.
                if (threadId > 0) {
                    put(Telephony.Sms.THREAD_ID, threadId)
                }
                if (subscriptionId >= 0) {
                    put(Telephony.Sms.SUBSCRIPTION_ID, subscriptionId)
                }
            }

            // Insert into content://sms; the OUTBOX type governs the bucket so the
            // UI shows the message immediately as "sending".
            val insertedUri: Uri? = try {
                resolver.insert(Telephony.Sms.CONTENT_URI, values)
            } catch (_: SecurityException) {
                // Not the default SMS app: still attempt to send, just without a row.
                null
            }

            // Hand off to the platform. The "sent" PendingIntent ALWAYS fires, so
            // SmsSender's internal receiver is the authoritative updater that flips
            // the OUTBOX row to SENT (or FAILED) based on the real carrier result —
            // we deliberately do not optimistically overwrite the status here, to
            // avoid racing that broadcast.
            val handedOff = sender.sendTextMessage(address, body, subscriptionId, insertedUri)
            if (!handedOff) {
                // Refused before reaching the radio: no status broadcast will ever
                // come, so fail the row now instead of leaving it "Sending…".
                insertedUri?.let { markFailed(it) }
                return@withContext Result.failure(IllegalStateException("SMS was not sent"))
            }

            Result.success(Unit)
        } catch (e: SecurityException) {
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun resendMessage(messageId: Long): Result<Unit> = withContext(ioDispatcher) {
        if (Message.isMmsId(messageId)) {
            return@withContext if (mms.resend(messageId - Message.MMS_ID_OFFSET, -1)) Result.success(Unit)
            else Result.failure(IllegalStateException("MMS resend failed"))
        }
        val uri = ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, messageId)
        try {
            val row = resolver.query(
                uri,
                arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.SUBSCRIPTION_ID),
                null, null, null,
            )?.use { c ->
                if (!c.moveToFirst()) null
                else Triple(c.getString(0), c.getString(1), if (c.isNull(2)) -1 else c.getInt(2))
            } ?: return@withContext Result.failure(IllegalArgumentException("No such message"))
            val (address, body, subId) = row
            if (address.isNullOrBlank() || body.isNullOrEmpty()) {
                return@withContext Result.failure(IllegalArgumentException("Message has no address/body"))
            }

            // Back to the outbox, stamped "now" so it moves to the bottom like iMessage.
            val values = ContentValues().apply {
                put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_OUTBOX)
                put(Telephony.Sms.STATUS, Telephony.Sms.STATUS_NONE)
                put(Telephony.Sms.ERROR_CODE, 0)
                put(Telephony.Sms.DATE, System.currentTimeMillis())
            }
            resolver.update(uri, values, null, null)

            if (!sender.sendTextMessage(address, body, subId, uri)) {
                markFailed(uri)
                return@withContext Result.failure(IllegalStateException("SMS was not sent"))
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun markFailed(uri: Uri) {
        try {
            val values = ContentValues().apply {
                put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_FAILED)
            }
            resolver.update(uri, values, null, null)
        } catch (_: Exception) {
            // Can't write (not default app) — nothing more we can do.
        }
    }

    // --- incoming persistence ---------------------------------------------

    override suspend fun persistIncomingSms(
        address: String,
        body: String,
        timestampMillis: Long,
        subscriptionId: Int
    ): Long = withContext(ioDispatcher) {
        try {
            val values = ContentValues().apply {
                put(Telephony.Sms.ADDRESS, address)
                put(Telephony.Sms.BODY, body)
                // Like AOSP Messaging: DATE is when WE received it (keeps the thread
                // ordered even if the sender's clock is wrong), DATE_SENT is the
                // service-centre timestamp from the PDU.
                put(Telephony.Sms.DATE, System.currentTimeMillis())
                put(Telephony.Sms.DATE_SENT, timestampMillis)
                put(Telephony.Sms.READ, 0)
                put(Telephony.Sms.SEEN, 0)
                put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_INBOX)
                if (subscriptionId >= 0) {
                    put(Telephony.Sms.SUBSCRIPTION_ID, subscriptionId)
                }
            }
            val uri = resolver.insert(Telephony.Sms.Inbox.CONTENT_URI, values)
            uri?.let { ContentUris.parseId(it) } ?: -1L
        } catch (_: SecurityException) {
            -1L
        } catch (_: Exception) {
            -1L
        }
    }

    // --- MMS --------------------------------------------------------------

    override suspend fun sendMms(
        recipients: List<String>,
        text: String,
        attachments: List<Uri>,
        subscriptionId: Int,
    ): Result<Unit> = withContext(ioDispatcher) {
        if (mms.send(recipients, text, attachments, subscriptionId)) Result.success(Unit)
        else Result.failure(IllegalStateException("MMS was not sent"))
    }

    override suspend fun getRecipients(threadId: Long): List<String> = withContext(ioDispatcher) {
        // One thread's row and only its canonical addresses — the chat used to
        // read every thread and every address on the phone before showing up.
        runCatching {
            val ids = resolver.query(
                Uri.parse("content://mms-sms/conversations?simple=true"),
                arrayOf(SmsColumns.THREADS_RECIPIENT_IDS),
                "${SmsColumns.THREADS_ID} = ?", arrayOf(threadId.toString()), null,
            )?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.split(' ')?.mapNotNull { it.trim().toLongOrNull() }.orEmpty() else emptyList()
            }.orEmpty()
            if (ids.isEmpty()) return@runCatching null
            val byId = HashMap<Long, String>()
            resolver.query(
                Uri.parse("content://mms-sms/canonical-addresses"),
                arrayOf("_id", "address"),
                "_id IN (${ids.joinToString(",")})", null, null,
            )?.use { c -> while (c.moveToNext()) byId[c.getLong(0)] = c.getString(1).orEmpty() }
            ids.mapNotNull { byId[it]?.takeIf(String::isNotBlank) }.takeIf { it.size == ids.size }
        }.getOrNull() ?: readThreadRecipients()[threadId].orEmpty()
    }

    /**
     * thread id → participant addresses, from the threads table
     * (`recipient_ids` → content://mms-sms/canonical-addresses).
     */
    private fun readThreadRecipients(): Map<Long, List<String>> = try {
        val canonical = HashMap<Long, String>()
        resolver.query(Uri.parse("content://mms-sms/canonical-addresses"), null, null, null, null)?.use { c ->
            val idCol = c.getColumnIndex("_id")
            val addrCol = c.getColumnIndex("address")
            if (idCol >= 0 && addrCol >= 0) {
                while (c.moveToNext()) canonical[c.getLong(idCol)] = c.getString(addrCol) ?: ""
            }
        }
        val out = HashMap<Long, List<String>>()
        resolver.query(
            Uri.parse("content://mms-sms/conversations?simple=true"),
            arrayOf(SmsColumns.THREADS_ID, SmsColumns.THREADS_RECIPIENT_IDS),
            null, null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                val ids = c.getString(1)?.split(' ')?.mapNotNull { it.trim().toLongOrNull() }.orEmpty()
                out[c.getLong(0)] = ids.mapNotNull { canonical[it]?.takeIf(String::isNotBlank) }
            }
        }
        out
    } catch (_: Exception) {
        emptyMap()
    }

    // --- mutations ---------------------------------------------------------

    override suspend fun markThreadRead(threadId: Long) {
        withContext(ioDispatcher) {
            try {
                val values = ContentValues().apply {
                    put(Telephony.Sms.READ, 1)
                    put(Telephony.Sms.SEEN, 1)
                }
                resolver.update(
                    Telephony.Sms.CONTENT_URI,
                    values,
                    "${SmsColumns.THREAD_ID} = ? AND ${SmsColumns.READ} = 0",
                    arrayOf(threadId.toString())
                )
                val mmsValues = ContentValues().apply {
                    put(Telephony.Mms.READ, 1)
                    put(Telephony.Mms.SEEN, 1)
                }
                resolver.update(
                    Telephony.Mms.CONTENT_URI,
                    mmsValues,
                    "${Telephony.Mms.THREAD_ID} = ? AND ${Telephony.Mms.READ} = 0",
                    arrayOf(threadId.toString())
                )
            } catch (_: SecurityException) {
                // Not default app / no write permission — ignore.
            } catch (_: Exception) {
                // Ignore provider hiccups.
            }
        }
    }

    override suspend fun markThreadUnread(threadId: Long) {
        withContext(ioDispatcher) {
            runCatching {
                // The newest received SMS in the thread becomes unread again.
                val id = resolver.query(
                    Telephony.Sms.CONTENT_URI,
                    arrayOf(Telephony.Sms._ID),
                    "${SmsColumns.THREAD_ID} = ? AND ${Telephony.Sms.TYPE} = ${Telephony.Sms.MESSAGE_TYPE_INBOX}",
                    arrayOf(threadId.toString()),
                    "${Telephony.Sms.DATE} DESC LIMIT 1",
                )?.use { if (it.moveToFirst()) it.getLong(0) else null } ?: return@runCatching
                resolver.update(
                    ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, id),
                    ContentValues().apply { put(Telephony.Sms.READ, 0) },
                    null, null,
                )
            }
        }
    }

    override suspend fun deleteOlderThan(cutoffMillis: Long): Int = withContext(ioDispatcher) {
        runCatching {
            val sms = resolver.delete(Telephony.Sms.CONTENT_URI, "${Telephony.Sms.DATE} < ?", arrayOf(cutoffMillis.toString()))
            // MMS dates are stored in seconds.
            val mms = resolver.delete(Telephony.Mms.CONTENT_URI, "${Telephony.Mms.DATE} < ?", arrayOf((cutoffMillis / 1000).toString()))
            sms + mms
        }.getOrDefault(0)
    }

    /** Hides conversations whose every message is in Recently Deleted. */
    private fun visibleOnly(list: List<Conversation>): List<Conversation> {
        val t = trash?.state?.value ?: return list
        if (t.threads.isEmpty()) return list
        return list.filter { c -> t.threads[c.threadId]?.let { c.timestamp > it.cutoff } ?: true }
    }

    override suspend fun deleteThread(threadId: Long) {
        val t = trash ?: return deleteThreadPermanently(threadId)
        withContext(ioDispatcher) {
            val snapshot = inboxCache.load()?.firstOrNull { it.threadId == threadId }
            val address = snapshot?.address ?: getRecipients(threadId).firstOrNull().orEmpty()
            val contact = if (address.isNotBlank()) contactsHelper.resolveContact(address) else null
            val now = System.currentTimeMillis()
            t.trashThread(
                com.liquidglass.messages.data.local.TrashStore.TrashedThread(
                    threadId = threadId,
                    cutoff = maxOf(now, snapshot?.timestamp ?: 0L),
                    deletedAt = now,
                    address = address,
                    name = snapshot?.let { if (it.isGroup) it.displayName else it.contactName } ?: contact?.name,
                    snippet = snapshot?.snippet.orEmpty(),
                    messageCount = snapshot?.messageCount ?: 0,
                ),
            )
        }
    }

    override suspend fun restoreThread(threadId: Long) {
        trash?.forgetThread(threadId)
    }

    override suspend fun restoreMessage(messageId: Long) {
        trash?.forgetMessage(messageId)
    }

    override suspend fun purgeThread(threadId: Long) {
        val entry = trash?.state?.value?.threads?.get(threadId) ?: return deleteThreadPermanently(threadId)
        withContext(ioDispatcher) {
            runCatching {
                resolver.delete(
                    Telephony.Sms.CONTENT_URI,
                    "${SmsColumns.THREAD_ID} = ? AND ${SmsColumns.DATE} <= ?",
                    arrayOf(threadId.toString(), entry.cutoff.toString()),
                )
                resolver.delete(
                    Telephony.Mms.CONTENT_URI,
                    "${Telephony.Mms.THREAD_ID} = ? AND ${Telephony.Mms.DATE} <= ?",
                    arrayOf(threadId.toString(), (entry.cutoff / 1000).toString()),
                )
            }
        }
        // Individually deleted messages of that thread went with it.
        val ids = trash.state.value.messages.values.filter { it.threadId == threadId }.map { it.messageId }
        ids.forEach { deleteMessagePermanently(it) }
        trash.forgetThread(threadId)
    }

    override suspend fun purgeMessage(messageId: Long) {
        deleteMessagePermanently(messageId)
        trash?.forgetMessage(messageId)
    }

    override suspend fun purgeExpired() {
        val t = trash ?: return
        val expired = t.expired()
        expired.threads.keys.forEach { purgeThread(it) }
        expired.messages.keys.forEach { purgeMessage(it) }
    }

    private suspend fun deleteThreadPermanently(threadId: Long) {
        withContext(ioDispatcher) {
            try {
                // Preferred: dedicated conversations endpoint deletes MMS+SMS.
                val convoUri = ContentUris.withAppendedId(CONVERSATIONS_URI, threadId)
                val deleted = resolver.delete(convoUri, null, null)
                if (deleted <= 0) {
                    // Fallback: delete all sms rows in the thread directly.
                    resolver.delete(
                        Telephony.Sms.CONTENT_URI,
                        "${SmsColumns.THREAD_ID} = ?",
                        arrayOf(threadId.toString())
                    )
                }
                Unit
            } catch (_: SecurityException) {
                // Ignore.
            } catch (_: Exception) {
                // Fallback path on any failure of the conversations endpoint.
                try {
                    resolver.delete(
                        Telephony.Sms.CONTENT_URI,
                        "${SmsColumns.THREAD_ID} = ?",
                        arrayOf(threadId.toString())
                    )
                } catch (_: Exception) {
                    // Give up silently.
                }
            }
        }
    }

    override suspend fun deleteMessage(messageId: Long) {
        val t = trash ?: return deleteMessagePermanently(messageId)
        withContext(ioDispatcher) {
            // Snapshot the text and thread so Recently Deleted can list it.
            val row: Triple<Long, String, String>? = runCatching {
                if (Message.isMmsId(messageId)) {
                    resolver.query(
                        ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, messageId - Message.MMS_ID_OFFSET),
                        arrayOf(Telephony.Mms.THREAD_ID), null, null, null,
                    )?.use { c -> if (c.moveToFirst()) Triple(c.getLong(0), "", "MMS") else null }
                } else {
                    resolver.query(
                        ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, messageId),
                        arrayOf(SmsColumns.THREAD_ID, SmsColumns.ADDRESS, SmsColumns.BODY), null, null, null,
                    )?.use { c -> if (c.moveToFirst()) Triple(c.getLong(0), c.getString(1).orEmpty(), c.getString(2).orEmpty()) else null }
                }
            }.getOrNull()
            val threadId = row?.first ?: -1L
            val address = row?.second?.ifBlank { null } ?: if (threadId > 0) getRecipients(threadId).firstOrNull().orEmpty() else ""
            t.trashMessage(
                com.liquidglass.messages.data.local.TrashStore.TrashedMessage(
                    messageId = messageId,
                    threadId = threadId,
                    deletedAt = System.currentTimeMillis(),
                    address = address,
                    snippet = com.liquidglass.messages.data.model.MessageText.visible(row?.third.orEmpty()),
                ),
            )
        }
    }

    private suspend fun deleteMessagePermanently(messageId: Long) {
        withContext(ioDispatcher) {
            try {
                val uri = if (Message.isMmsId(messageId)) {
                    ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, messageId - Message.MMS_ID_OFFSET)
                } else {
                    ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, messageId)
                }
                resolver.delete(uri, null, null)
            } catch (_: SecurityException) {
                // Ignore.
            } catch (_: Exception) {
                // Ignore.
            }
        }
    }

    override suspend fun getOrCreateGroupThreadId(addresses: List<String>): Long =
        withContext(ioDispatcher) {
            runCatching { Telephony.Threads.getOrCreateThreadId(appContext, addresses.toSet()) }.getOrDefault(-1L)
        }

    override suspend fun getOrCreateThreadId(address: String): Long =
        withContext(ioDispatcher) {
            try {
                Telephony.Threads.getOrCreateThreadId(appContext, address)
            } catch (_: Exception) {
                // Some providers throw for malformed addresses; -1 signals failure.
                -1L
            }
        }

    // --- contacts (delegated) ---------------------------------------------

    override suspend fun resolveContact(address: String): Contact =
        contactsHelper.resolveContact(address)

    override suspend fun searchContacts(query: String): List<Contact> =
        contactsHelper.searchContacts(query)

    private companion object {
        /** content://mms-sms/conversations — deletes/queries across MMS+SMS. */
        /** Coalesces bursts of provider notifications into one re-read. */
        const val CHANGE_DEBOUNCE_MS = 120L

        /** Pause before re-trying a provider read that threw. */
        const val RETRY_DELAY_MS = 250L

        /** Newest messages shown first when a long thread opens. */
        const val FIRST_PAINT_MESSAGES = 120

        /** Threads whose messages stay in memory for an instant re-open. */
        const val MESSAGE_CACHE_THREADS = 8

        /** MMS rows scanned for inbox snippets (the threads table has the rest). */
        const val RECENT_MMS_ROWS = 400

        val CONVERSATIONS_URI: Uri =
            Uri.parse("content://mms-sms/conversations")
    }
}
