package com.t273.mic.transport

import com.t273.mic.core.model.ReceiverEndpoint
import com.t273.mic.core.model.TransportCapability
import com.t273.mic.core.model.TransportType
import com.t273.mic.protocol.ProtocolPacket
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Abstract bidirectional packet session over any physical transport (USB, Wi-Fi, Bluetooth, or test loopback).
 */
interface TransportSession {
  val transportType: TransportType
  val endpoint: ReceiverEndpoint
  val isOpen: Boolean
  val incomingPackets: Flow<ProtocolPacket>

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
