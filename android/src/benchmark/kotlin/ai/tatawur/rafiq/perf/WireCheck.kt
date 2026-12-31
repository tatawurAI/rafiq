package ai.tatawur.rafiq.perf

import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.api.AgentInfo
import ai.tatawur.rafiq.protocol.api.ApiError
import ai.tatawur.rafiq.protocol.api.ApprovalAnswer
import ai.tatawur.rafiq.protocol.api.AuthCallbackRequest
import ai.tatawur.rafiq.protocol.api.AuthCallbackResponse
import ai.tatawur.rafiq.protocol.api.CreateSessionRequest
import ai.tatawur.rafiq.protocol.api.FileContent
import ai.tatawur.rafiq.protocol.api.FileListing
import ai.tatawur.rafiq.protocol.api.GitDiff
import ai.tatawur.rafiq.protocol.api.Health
import ai.tatawur.rafiq.protocol.api.HookSetupPreview
import ai.tatawur.rafiq.protocol.api.HookSetupRequest
import ai.tatawur.rafiq.protocol.api.PairRequest
import ai.tatawur.rafiq.protocol.api.PairResponse
import ai.tatawur.rafiq.protocol.api.PortPreviewResponse
import ai.tatawur.rafiq.protocol.api.PreviewOpenRequest
import ai.tatawur.rafiq.protocol.api.PreviewOpenResponse
import ai.tatawur.rafiq.protocol.api.ProjectFolderListing
import ai.tatawur.rafiq.protocol.api.ProjectsOverview
import ai.tatawur.rafiq.protocol.api.PromptRequest
import ai.tatawur.rafiq.protocol.api.PushPayload
import ai.tatawur.rafiq.protocol.api.PushRegistration
import ai.tatawur.rafiq.protocol.api.SessionBacklog
import ai.tatawur.rafiq.protocol.api.SessionSummary
import ai.tatawur.rafiq.protocol.api.SetModeRequest
import ai.tatawur.rafiq.protocol.api.SignInRefusedError
import ai.tatawur.rafiq.protocol.api.SignInRequest
import ai.tatawur.rafiq.protocol.api.SignInStartResponse
import ai.tatawur.rafiq.protocol.api.SlotsBusyError
import ai.tatawur.rafiq.protocol.api.TerminalHistory
import ai.tatawur.rafiq.protocol.api.TerminalMessage
import ai.tatawur.rafiq.protocol.api.TerminalUnknown
import ai.tatawur.rafiq.protocol.api.UploadedImage
import ai.tatawur.rafiq.protocol.api.terminalJson
import ai.tatawur.rafiq.protocol.protocolJson
import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Proves that R8 left the wire format alone. Every event payload kind, every content block kind, every terminal
 * message, and every request and answer the app sends or reads must decode in the installed build and encode back
 * to the same fields.
 *
 * The JVM tests in :protocol check the same round trip on code R8 has not touched. This check lives in the
 * benchmark APK itself, so R8 shrinks it together with the app and it runs exactly the code a release runs. An
 * instrumented test in a separate APK cannot do that: it would share the app's libraries after R8 renamed them. Run
 * it with scripts/perf/wire-check.sh. CI does not run it, because it needs an emulator.
 *
 * A payload whose serializer R8 broke does not throw. The app's fallback decodes it to [EventPayload.Unknown] and
 * shows it as a plain message. So the check looks for that, not only for exceptions.
 */
class WireCheck : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    // Any crash, including a missing class R8 removed, is a result to report. Without the catch the
    // instrumentation would end with no report at all.
    @Suppress("TooGenericExceptionCaught")
    override fun onStart() {
        val failures =
            try {
                val samples = readSamples()
                samples.flatMap { (type, text) -> checkSample(type, text) } + checkCoverage(samples)
            } catch (e: Throwable) {
                listOf("the check crashed: ${e.stackTraceToString()}")
            }
        val report =
            if (failures.isEmpty()) {
                "$PASSED: ${WIRES.size} wire types and every event kind round-trip.\n"
            } else {
                "$FAILED:\n" + failures.joinToString("\n") { "- $it" } + "\n"
            }
        val code = if (failures.isEmpty()) Activity.RESULT_OK else Activity.RESULT_CANCELED
        finish(code, Bundle().apply { putString(REPORT_KEY_STREAMRESULT, report) })
    }

    private fun readSamples(): List<Pair<String, String>> =
        context.assets
            .open(SAMPLES)
            .bufferedReader()
            .use { it.readLines() }
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { it.substringBefore('\t') to it.substringAfter('\t') }

    // A sample that fails in any way is one failure in the report, and the other samples still run.
    @Suppress("TooGenericExceptionCaught")
    private fun checkSample(
        type: String,
        text: String,
    ): List<String> {
        val wire = WIRES[type] ?: return listOf("no serializer for sample type $type")
        return try {
            val (value, again) = wire.roundTrip(text)
            unknownParts(type, value) + differences(type, Json.parseToJsonElement(text), again)
        } catch (e: Exception) {
            listOf("$type: ${e::class.java.name}: ${e.message}")
        }
    }

    // Keeps the samples complete: a payload, content block or terminal message kind without a sample fails here.
    // The kinds come from the minified serializers themselves, so a kind R8 dropped also fails.
    private fun checkCoverage(samples: List<Pair<String, String>>): List<String> {
        val events = samples.filter { it.first == "event" }.map { Json.parseToJsonElement(it.second).jsonObject }
        val payloads = events.map { it.getValue("payload").jsonObject }
        val blocks = payloads.flatMap { (it["content"] as? JsonArray).orEmpty().map { block -> block.jsonObject } }
        val terminal = samples.filter { it.first == "terminal" }.map { Json.parseToJsonElement(it.second).jsonObject }
        return listOfNotNull(
            sameSet("payload kinds", kindsOf(EventPayload.Known.serializer()), payloads.map(::typeOf)),
            sameSet("content block kinds", kindsOf(ContentBlock.Known.serializer()), blocks.map(::typeOf)),
            sameSet(
                "terminal message kinds",
                kindsOf(TerminalMessage.serializer()) - TERMINAL_UNKNOWN,
                terminal.map(::typeOf),
            ),
            sameSet("wire types", WIRES.keys, samples.map { it.first }),
        )
    }

    private fun sameSet(
        what: String,
        expected: Set<String>,
        sampled: List<String>,
    ): String? {
        val missing = expected - sampled.toSet()
        val extra = sampled.toSet() - expected
        return if (missing.isEmpty() && extra.isEmpty()) null else "$what: no sample for $missing, unknown $extra"
    }

    private fun typeOf(value: JsonObject): String = value.getValue("type").jsonPrimitive.content

    // A sealed serializer's descriptor has a "type" element and a "value" element named after each subtype.
    private fun kindsOf(serializer: KSerializer<*>): Set<String> =
        serializer.descriptor
            .getElementDescriptor(1)
            .elementNames
            .toSet()

    private fun unknownParts(
        type: String,
        value: Any?,
    ): List<String> {
        val payload = (value as? Event)?.payload
        val blocks = (payload as? EventPayload.Message)?.content.orEmpty()
        return listOfNotNull(
            "$type decoded to TerminalUnknown".takeIf { value is TerminalUnknown },
            "$type decoded to an unknown payload: $payload".takeIf { payload is EventPayload.Unknown },
            "$type has an unknown content block: $blocks".takeIf { blocks.any { it is ContentBlock.Unknown } },
        )
    }

    // Every field in the sample is in the re-encoded value with the same value. Fields the sample leaves out may be
    // added as defaults, so a type that gains a field still passes with its old sample.
    private fun differences(
        path: String,
        expected: JsonElement,
        actual: JsonElement,
    ): List<String> =
        when (expected) {
            is JsonObject -> {
                if (actual !is JsonObject) {
                    listOf("$path: expected an object, got $actual")
                } else {
                    expected.flatMap { (key, value) ->
                        actual[key]?.let { differences("$path.$key", value, it) }
                            ?: listOf("$path.$key is missing after the round trip")
                    }
                }
            }

            is JsonArray -> {
                if (actual !is JsonArray || actual.size != expected.size) {
                    listOf("$path: expected ${expected.size} items, got $actual")
                } else {
                    expected.indices.flatMap { differences("$path[$it]", expected[it], actual[it]) }
                }
            }

            else -> {
                if (expected == actual) emptyList() else listOf("$path: expected $expected, got $actual")
            }
        }

    /** One wire type: the Json configuration the app uses for it and its generated serializer. */
    private class Wire<T>(
        val json: Json,
        val serializer: KSerializer<T>,
    ) {
        /** Decodes [text], encodes it again, and checks that the second decode gives the same value. */
        fun roundTrip(text: String): Pair<T, JsonElement> {
            val value = json.decodeFromString(serializer, text)
            val again = json.encodeToJsonElement(serializer, value)
            check(json.decodeFromJsonElement(serializer, again) == value) { "a second decode gave another value" }
            return value to again
        }
    }

    private companion object {
        const val SAMPLES = "wire-samples.txt"
        const val PASSED = "WIRE CHECK PASSED"
        const val FAILED = "WIRE CHECK FAILED"
        const val TERMINAL_UNKNOWN = "unknown"

        val WIRES: Map<String, Wire<*>> =
            mapOf(
                "event" to Wire(protocolJson, Event.serializer()),
                "terminal" to Wire(terminalJson, TerminalMessage.serializer()),
                "session" to Wire(protocolJson, Session.serializer()),
                "session_summary" to Wire(protocolJson, SessionSummary.serializer()),
                "session_backlog" to Wire(protocolJson, SessionBacklog.serializer()),
                "agent_info" to Wire(protocolJson, AgentInfo.serializer()),
                "projects_overview" to Wire(protocolJson, ProjectsOverview.serializer()),
                "project_folder_listing" to Wire(protocolJson, ProjectFolderListing.serializer()),
                "file_listing" to Wire(protocolJson, FileListing.serializer()),
                "file_content" to Wire(protocolJson, FileContent.serializer()),
                "git_diff" to Wire(protocolJson, GitDiff.serializer()),
                "uploaded_image" to Wire(protocolJson, UploadedImage.serializer()),
                "hook_setup_preview" to Wire(protocolJson, HookSetupPreview.serializer()),
                "terminal_history" to Wire(protocolJson, TerminalHistory.serializer()),
                "push_payload" to Wire(protocolJson, PushPayload.serializer()),
                "pair_response" to Wire(protocolJson, PairResponse.serializer()),
                "health" to Wire(protocolJson, Health.serializer()),
                "api_error" to Wire(protocolJson, ApiError.serializer()),
                "preview_open_response" to Wire(protocolJson, PreviewOpenResponse.serializer()),
                "port_preview_response" to Wire(protocolJson, PortPreviewResponse.serializer()),
                "slots_busy_error" to Wire(protocolJson, SlotsBusyError.serializer()),
                "sign_in_start_response" to Wire(protocolJson, SignInStartResponse.serializer()),
                "sign_in_refused_error" to Wire(protocolJson, SignInRefusedError.serializer()),
                "auth_callback_response" to Wire(protocolJson, AuthCallbackResponse.serializer()),
                "pair_request" to Wire(protocolJson, PairRequest.serializer()),
                "create_session_request" to Wire(protocolJson, CreateSessionRequest.serializer()),
                "set_mode_request" to Wire(protocolJson, SetModeRequest.serializer()),
                "prompt_request" to Wire(protocolJson, PromptRequest.serializer()),
                "hook_setup_request" to Wire(protocolJson, HookSetupRequest.serializer()),
                "approval_answer" to Wire(protocolJson, ApprovalAnswer.serializer()),
                "push_registration" to Wire(protocolJson, PushRegistration.serializer()),
                "preview_open_request" to Wire(protocolJson, PreviewOpenRequest.serializer()),
                "sign_in_request" to Wire(protocolJson, SignInRequest.serializer()),
                "auth_callback_request" to Wire(protocolJson, AuthCallbackRequest.serializer()),
            )
    }
}
