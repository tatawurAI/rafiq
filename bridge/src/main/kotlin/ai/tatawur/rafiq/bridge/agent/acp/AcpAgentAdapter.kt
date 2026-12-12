// ResumeSessionRequest is marked unstable in the SDK. session/resume is what lets a resumed session
// skip a history replay, so it is used when the agent offers it.
@file:OptIn(UnstableApi::class)

package ai.tatawur.rafiq.bridge.agent.acp

import ai.tatawur.rafiq.bridge.agent.AgentAdapter
import ai.tatawur.rafiq.bridge.agent.AgentSession
import ai.tatawur.rafiq.bridge.agent.AgentUnavailableException
import ai.tatawur.rafiq.bridge.auth.AuthFlows
import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.AcpMethod
import com.agentclientprotocol.model.Implementation
import com.agentclientprotocol.model.InitializeRequest
import com.agentclientprotocol.model.LATEST_PROTOCOL_VERSION
import com.agentclientprotocol.model.LoadSessionRequest
import com.agentclientprotocol.model.NewSessionRequest
import com.agentclientprotocol.model.ResumeSessionRequest
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.protocol.JsonRpcException
import com.agentclientprotocol.protocol.Protocol
import com.agentclientprotocol.rpc.ACPJson
import com.agentclientprotocol.rpc.MethodName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.serializer
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Path
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Runs any agent that speaks the Agent Client Protocol (ACP) over stdio, one process per session.
 *
 * The bridge configures one instance per agent, for example `claude-code` with the command
 * `claude-agent-acp`. Each session starts [command] in the project folder, sends `initialize` with the
 * subagents capability (see [initializeParamsWithSubagents]), and opens the root session. The bridge
 * offers no file system or terminal capability, so the agent uses its own tools for both.
 *
 * [AgentSession.prompt] does not echo your text on [AgentSession.updates]. The bridge logs it as a user
 * message before calling the adapter, so every adapter gets this right without its own rule. An
 * agent's own echo of it, `user_message_chunk`, is dropped. After `session/prompt` is sent the main
 * thread reports working, and when the turn ends it reports waiting on you. Updates keep flowing after
 * that, because helpers launched in the background report back and the agent can follow up on its own.
 *
 * The SDK's JSON-RPC layer is driven directly rather than through its `Client`, see [AcpAgentSession].
 *
 * @param command the program and its arguments, for example `npx -y @agentclientprotocol/claude-agent-acp@0.109.0`.
 * @param clientVersion the bridge version, sent to the agent as the client's version.
 * @param ioDispatcher runs process I/O. Tests can pass their own.
 * @param startTimeout how long the agent may take to answer `initialize` and open the session.
 * @param stopGracePeriod how long the agent gets to exit after stdin closes, and again after a
 *   termination signal, before it is killed. Also how long the session waits for the agent's last
 *   lines after it exits.
 * @param newId makes event ids for messages and approvals, which must stay unique across resumes.
 * @param environment the environment the agent starts with. Every `RAFIQ_*` variable is removed
 *   first, so the bridge's settings and device token never reach the agent or its tools.
 * @param maxLineChars the longest stdout line the bridge reads. A longer one is dropped as it is
 *   read, and the session reports that something was left out.
 * @param signIns the bridge's sign-ins, through which every sign-in card a session finds is opened.
 */
class AcpAgentAdapter(
    override val agentId: String,
    private val command: List<String>,
    private val clientVersion: String,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val startTimeout: Duration = 60.seconds,
    private val stopGracePeriod: Duration = 5.seconds,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val environment: Map<String, String> = System.getenv(),
    private val maxLineChars: Int = DEFAULT_MAX_LINE_CHARS,
    private val signIns: AuthFlows = AuthFlows(),
) : AgentAdapter {
    init {
        require(command.isNotEmpty()) { "The ACP command for $agentId is empty." }
    }

    override suspend fun start(
        sessionId: String,
        projectPath: Path,
    ): AgentSession =
        open(sessionId, projectPath) { protocol, session, _ ->
            val request = NewSessionRequest(cwd = projectPath.toString(), mcpServers = emptyList())
            val response = send(protocol, AcpMethod.AgentMethods.V1.SessionNew.methodName, encode(request))
            val acpSessionId =
                (response as? JsonObject)?.string("sessionId")
                    ?: throw AgentUnavailableException("$agentId opened a session without an id.")
            session.acpModes.advertised(response)
            session.openedRoot(acpSessionId, replay = false)
        }

    override suspend fun resume(
        sessionId: String,
        projectPath: Path,
        agentSessionRef: String,
    ): AgentSession =
        open(sessionId, projectPath) { protocol, session, agent ->
            val cwd = projectPath.toString()
            val id = SessionId(agentSessionRef)
            when {
                // Resume reattaches without replaying history, which the event log already has.
                agent.canResume -> {
                    session.openedRoot(agentSessionRef, replay = false)
                    val request = ResumeSessionRequest(sessionId = id, cwd = cwd)
                    val answer = send(protocol, AcpMethod.AgentMethods.V1.SessionResume.methodName, encode(request))
                    session.acpModes.advertised(answer)
                }

                agent.canLoad -> {
                    session.openedRoot(agentSessionRef, replay = true)
                    val request = LoadSessionRequest(sessionId = id, cwd = cwd, mcpServers = emptyList())
                    // The session's consumer ends the replay at the answer, in wire order.
                    val answer = send(protocol, AcpMethod.AgentMethods.V1.SessionLoad.methodName, encode(request))
                    session.acpModes.advertised(answer)
                }

                else -> {
                    throw AgentUnavailableException("$agentId cannot resume sessions.")
                }
            }
        }

    /**
     * Starts the process, initializes it and runs [openRoot]. Any failure stops the process again and
     * surfaces as [AgentUnavailableException].
     */
    private suspend fun open(
        sessionId: String,
        projectPath: Path,
        openRoot: suspend (Protocol, AcpAgentSession, AgentFeatures) -> Unit,
    ): AgentSession {
        val process =
            try {
                AgentProcess.start(command, projectPath, environment, ioDispatcher, stopGracePeriod, maxLineChars)
            } catch (e: IOException) {
                // The command can carry paths and arguments, so it goes to the log, not to the client.
                logger.warn("could not start agent {} with {}: {}", agentId, command.first(), e.message)
                throw AgentUnavailableException("Could not start $agentId.", e)
            }
        val scope = CoroutineScope(SupervisorJob() + ioDispatcher + CoroutineName("acp-$agentId-$sessionId"))
        process.drainStderr(scope)
        val mapper = AcpEventMapper(sessionId, projectPath, newId, signIns)
        val session = AcpAgentSession(sessionId, process, scope, ioDispatcher, mapper, newId, stopGracePeriod)
        session.attach()
        val protocol = session.protocol
        var opened = false
        try {
            withTimeout(startTimeout) {
                val agent = initialize(protocol)
                session.acceptsImages = agent.images
                openRoot(protocol, session, agent)
            }
            opened = true
        } catch (e: CancellationException) {
            throw startFailure(e)
        } finally {
            if (!opened) withContext(NonCancellable) { session.close() }
        }
        return session
    }

    /**
     * Why the session did not open. The SDK cancels pending requests when the connection closes, for
     * example because the process exited, so only a cancellation of the caller itself stays one.
     */
    private suspend fun startFailure(e: CancellationException): Exception {
        if (e is TimeoutCancellationException) {
            return AgentUnavailableException("$agentId did not answer within $startTimeout.", e)
        }
        currentCoroutineContext().ensureActive()
        return AgentUnavailableException("$agentId exited before the session opened.", e)
    }

    /**
     * Sends `initialize` and reads back only what the bridge acts on. The rest of the answer is not
     * decoded: real agents send capability shapes the SDK's typed model rejects, for example an
     * object where it expects `auth.status` to be a boolean.
     */
    private suspend fun initialize(protocol: Protocol): AgentFeatures {
        val request =
            InitializeRequest(
                protocolVersion = LATEST_PROTOCOL_VERSION,
                clientInfo = Implementation(name = "rafiq-bridge", version = clientVersion),
            )
        val response =
            send(protocol, AcpMethod.AgentMethods.V1.Initialize.methodName, initializeParamsWithSubagents(request))
        val answer = response as? JsonObject ?: JsonObject(emptyMap())
        val version = (answer["protocolVersion"] as? JsonPrimitive)?.intOrNull
        if (version != LATEST_PROTOCOL_VERSION) {
            throw AgentUnavailableException("$agentId speaks ACP version $version, not $LATEST_PROTOCOL_VERSION.")
        }
        val capabilities = answer["agentCapabilities"] as? JsonObject ?: JsonObject(emptyMap())
        return AgentFeatures(
            canResume = (capabilities["sessionCapabilities"] as? JsonObject)?.get("resume") is JsonObject,
            canLoad = (capabilities["loadSession"] as? JsonPrimitive)?.booleanOrNull == true,
            images =
                ((capabilities["promptCapabilities"] as? JsonObject)?.get("image") as? JsonPrimitive)
                    ?.booleanOrNull == true,
        )
    }

    /** Sends a request and turns an agent-side error, or the agent going away, into [AgentUnavailableException]. */
    private suspend fun send(
        protocol: Protocol,
        method: MethodName,
        params: JsonElement,
    ): JsonElement =
        try {
            protocol.sendRequestRaw(method, params)
        } catch (e: JsonRpcException) {
            // The agent's own error text can say anything, so it is logged and the client gets a fixed message.
            logger.warn("agent {} refused {}: {}", agentId, method.name, e.message)
            throw AgentUnavailableException("$agentId refused `${method.name}`.", e)
        } catch (e: IllegalStateException) {
            // The SDK reports a closed connection this way, for example when the process has exited.
            throw AgentUnavailableException("$agentId closed the connection during `${method.name}`.", e)
        }
}

private val logger = LoggerFactory.getLogger(AcpAgentAdapter::class.java)

/** 8 MiB of text. A JSON-RPC message from an agent is far smaller unless something is wrong. */
private const val DEFAULT_MAX_LINE_CHARS = 8 * 1024 * 1024

private inline fun <reified T> encode(value: T): JsonElement = ACPJson.encodeToJsonElement(serializer<T>(), value)

/** What the agent said it can do, from its `initialize` answer. [images]: it takes image blocks in a prompt. */
private data class AgentFeatures(
    val canResume: Boolean,
    val canLoad: Boolean,
    val images: Boolean,
)
