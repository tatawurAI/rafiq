package ai.tatawur.rafiq.client

import ai.tatawur.rafiq.client.sync.InMemoryEventStore
import ai.tatawur.rafiq.client.sync.earlierHistory
import ai.tatawur.rafiq.protocol.Event
import kotlinx.coroutines.runBlocking

/** [threadId]'s earlier conversations in [this], read back from a cache that holds [events], as its open row does. */
internal fun SessionScreenState.readEarlier(
    events: List<Event>,
    threadId: String = "main",
): EarlierHistory =
    runBlocking { InMemoryEventStore().apply { appendAll(events) }.earlierHistory(this@readEarlier, threadId) }
