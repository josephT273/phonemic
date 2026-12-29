package com.t273.mic.transport

import com.t273.mic.core.model.ReceiverEndpoint
import com.t273.mic.core.model.TransportCapability
import com.t273.mic.core.model.TransportType
import com.t273.mic.protocol.ProtocolPacket
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Observable lifecycle of one transport session. */
sealed interface TransportSessionState {
  data object Connected : TransportSessionState

  /**
   * The session is no longer usable.
   *
   * @param reason human-readable cause
   * @param expected true when close() was called by the app, false for EOF/socket/RFCOMM/USB loss
   */
  data class Closed(val reason: String?, val expected: Boolean) : TransportSessionState
}

/**
 * Abstract bidirectional packet session over any physical transport (USB, Wi-Fi, Bluetooth, or test loopback).
 */
interface TransportSession {
  val transportType: TransportType
  val endpoint: ReceiverEndpoint
  val isOpen: Boolean
  val incomingPackets: Flow<ProtocolPacket>
  val sessionState: StateFlow<TransportSessionState>

  suspend fun sendControlPacket(packet: ProtocolPacket)

  suspend fun sendAudioPacket(packet: ProtocolPacket)

  suspend fun close()
}

/**
 * Transport provider contract implemented independently by USB, Wi-Fi, and Bluetooth modules.
 */
interface AudioTransport {
  val type: TransportType
  val capability: StateFlow<TransportCapability>
  val discoveredEndpoints: StateFlow<List<ReceiverEndpoint>>

  fun refreshCapability()

  suspend fun startDiscovery()

  suspend fun stopDiscovery()

  suspend fun connect(endpoint: ReceiverEndpoint): TransportSession
}
