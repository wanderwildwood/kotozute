package org.whispersystems.signalservice.api.websocket

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.hasSize
import assertk.assertions.isInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.reactivex.rxjava3.core.Observable
import okio.ByteString.Companion.toByteString
import org.junit.Test
import org.signal.network.websocket.WebSocketRequestMessage
import org.whispersystems.signalservice.api.messages.EnvelopeResponse
import org.whispersystems.signalservice.internal.push.Envelope
import org.whispersystems.signalservice.internal.websocket.WebSocketConnection
import java.io.IOException
import java.util.Optional

/**
 * Signal-Android 27ee59c39d: an ack id is numbered per connection, so an envelope is acked only on the
 * connection that delivered it, and a batch is read from one connection only.
 */
class SignalWebSocketAckTest {

  private val connections = mutableListOf<WebSocketConnection>()
  private val webSocket = SignalWebSocket.AuthenticatedWebSocket(
    WebSocketFactory { newConnection().also { connections += it } },
    { true },
    { },
    60_000
  )

  @Test
  fun `the ack goes to the connection that delivered the envelope`() {
    val batch = readOneEnvelope()

    webSocket.sendAck(batch.single())

    verify(exactly = 1) { connections.single().sendResponse(any()) }
  }

  @Test
  fun `after a reconnect the ack throws and is not sent on the new connection`() {
    val batch = readOneEnvelope()
    val first = connections.single()
    every { first.isDead() } returns true
    webSocket.connect()
    val second = connections[1]

    assertFailure { webSocket.sendAck(batch.single()) }.isInstanceOf(IOException::class)

    verify(exactly = 0) { second.sendResponse(any()) }
    verify(exactly = 0) { first.sendResponse(any()) }
  }

  @Test
  fun `a connection that dies in the middle of a batch is not replaced by the batch`() {
    webSocket.connect()
    val connection = connections.single()
    every { connection.readRequest(any()) } returns envelopeRequest(id = 1)
    every { connection.readRequestIfAvailable() } answers {
      every { connection.isDead() } returns true
      Optional.of(envelopeRequest(id = 2))
    } andThen Optional.of(queueEmptyRequest())

    val batch = mutableListOf<EnvelopeResponse>()
    webSocket.readMessageBatch(1000, 30) { batch += it }

    assertThat(connections).hasSize(1)
    assertThat(batch).hasSize(2)
  }

  private fun readOneEnvelope(): List<EnvelopeResponse> {
    webSocket.connect()
    val connection = connections.single()
    every { connection.readRequest(any()) } returns envelopeRequest(id = 1)
    every { connection.readRequestIfAvailable() } returns Optional.of(queueEmptyRequest())
    val batch = mutableListOf<EnvelopeResponse>()
    webSocket.readMessageBatch(1000, 30) { batch += it }
    return batch
  }

  private fun newConnection(): WebSocketConnection {
    return mockk(relaxed = true) {
      every { name } returns "test"
      every { isDead() } returns false
      every { connect() } returns Observable.never()
    }
  }

  private fun envelopeRequest(id: Long): WebSocketRequestMessage {
    return WebSocketRequestMessage(
      verb = "PUT",
      path = "/api/v1/message",
      id = id,
      body = Envelope(clientTimestamp = id).encode().toByteString()
    )
  }

  private fun queueEmptyRequest(): WebSocketRequestMessage {
    return WebSocketRequestMessage(verb = "PUT", path = "/api/v1/queue/empty", id = 100)
  }
}
