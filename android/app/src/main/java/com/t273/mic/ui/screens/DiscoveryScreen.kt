package com.t273.mic.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.t273.mic.core.model.ReceiverEndpoint
import com.t273.mic.core.model.TransportType
import com.t273.mic.designsystem.components.SectionHeader
import com.t273.mic.designsystem.components.StatusPill
import com.t273.mic.designsystem.components.StudioCard
import com.t273.mic.designsystem.theme.LocalMonoFontFamily
import com.t273.mic.designsystem.theme.LocalPhoneMicColors
import com.t273.mic.ui.PhoneMicUiState

@Composable
fun DiscoveryScreen(
  state: PhoneMicUiState,
  onScan: () -> Unit,
  onConnectEndpoint: (ReceiverEndpoint) -> Unit,
  onConnectManualWifi: (host: String, port: String, name: String) -> Unit,
  onRemovePaired: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  val semantic = LocalPhoneMicColors.current
  val mono = LocalMonoFontFamily.current

  var manualHost by rememberSaveable { mutableStateOf("") }
  var manualPort by rememberSaveable { mutableStateOf(ReceiverEndpoint.DEFAULT_PORT.toString()) }
  var manualName by rememberSaveable { mutableStateOf("") }

  LazyColumn(
    modifier = modifier.fillMaxSize(),
    contentPadding = PaddingValues(16.dp),
    verticalArrangement = Arrangement.spacedBy(14.dp),
  ) {
    item {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = "Device Discovery",
            style = MaterialTheme.typography.headlineSmall,
          )
          Text(
            text = "Find `phonemic` desktop receivers over USB, local Wi-Fi, or Bluetooth",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        Spacer(Modifier.width(12.dp))
        Button(
          onClick = onScan,
          enabled = !state.isScanning,
          modifier = Modifier.minimumInteractiveComponentSize().testTag("scan_receivers_button"),
        ) {
          if (state.isScanning) {
            CircularProgressIndicator(
              modifier = Modifier.size(16.dp),
              strokeWidth = 2.dp,
              color = MaterialTheme.colorScheme.onPrimary,
            )
          } else {
            Icon(
              imageVector = Icons.Filled.Radar,
              contentDescription = "Scan for receivers",
              modifier = Modifier.size(18.dp),
            )
          }
          Spacer(Modifier.width(6.dp))
          Text(if (state.isScanning) "Scanning" else "Scan")
        }
      }
    }

    item {
      StudioCard {
        SectionHeader(title = "Manual Wi-Fi / LAN Connection")
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
          value = manualHost,
          onValueChange = { manualHost = it },
          label = { Text("Desktop Local IP or Hostname") },
          placeholder = { Text("192.168.1.42") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth().testTag("manual_ip_input"),
        )
        Spacer(Modifier.height(10.dp))
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          OutlinedTextField(
            value = manualPort,
            onValueChange = { manualPort = it.filter { ch -> ch.isDigit() } },
            label = { Text("Port") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.weight(0.42f).testTag("manual_port_input"),
          )
          OutlinedTextField(
            value = manualName,
            onValueChange = { manualName = it },
            label = { Text("Label (optional)") },
            placeholder = { Text("Studio Workstation") },
            singleLine = true,
            modifier = Modifier.weight(0.58f).testTag("manual_label_input"),
          )
        }
        Spacer(Modifier.height(12.dp))
        Button(
          onClick = { onConnectManualWifi(manualHost, manualPort, manualName) },
          enabled = manualHost.isNotBlank(),
          modifier = Modifier.fillMaxWidth().minimumInteractiveComponentSize().testTag("manual_connect_button"),
        ) {
          Text("Connect & Pair")
        }
      }
    }

    item {
      SectionHeader(
        title = "Discovered Receivers",
        trailing = "${state.discoveredEndpoints.size} found",
      )
    }

    if (state.discoveredEndpoints.isEmpty()) {
      item {
        StudioCard(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
          Text(
            text = "No receivers discovered automatically yet.",
            style = MaterialTheme.typography.titleMedium,
          )
          Spacer(Modifier.height(4.dp))
          Text(
            text =
              "Start `phonemic` on your computer, ensure USB tethering or local Wi-Fi is active, then tap Scan or enter its local IP above.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
    } else {
      items(state.discoveredEndpoints, key = { "discovered_${it.id}" }) { endpoint ->
        StudioCard {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Icon(
              imageVector = transportIconFor(endpoint.transportType),
              contentDescription = endpoint.transportType.displayName,
              tint = semantic.linkActive,
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
              Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                  text = endpoint.name,
                  style = MaterialTheme.typography.titleMedium,
                )
                if (endpoint.isTrusted) {
                  Spacer(Modifier.width(6.dp))
                  Icon(
                    imageVector = Icons.Filled.Verified,
                    contentDescription = "Trusted receiver",
                    tint = semantic.liveSignal,
                    modifier = Modifier.size(16.dp),
                  )
                }
              }
              Text(
                text = "${endpoint.transportType.displayName} • ${endpoint.addressLabel}",
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = mono,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(
              onClick = { onConnectEndpoint(endpoint) },
              modifier = Modifier.minimumInteractiveComponentSize().testTag("connect_endpoint_${endpoint.id}"),
            ) {
              Text("Connect")
            }
          }
        }
      }
    }

    item {
      Spacer(Modifier.height(4.dp))
      SectionHeader(
        title = "Trusted Paired Computers",
        trailing = "${state.pairedReceivers.size} saved",
      )
    }

    if (state.pairedReceivers.isEmpty()) {
      item {
        StudioCard(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
          Text(
            text = "No paired computers saved.",
            style = MaterialTheme.typography.titleMedium,
          )
          Spacer(Modifier.height(4.dp))
          Text(
            text = "Pairing stores an encrypted per-device token in Android Keystore so future connections authenticate automatically.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
    } else {
      items(state.pairedReceivers, key = { "paired_${it.id}" }) { paired ->
        StudioCard {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                Text(
                  text = paired.name,
                  style = MaterialTheme.typography.titleMedium,
                )
                StatusPill(
                  label = paired.preferredTransport.shortLabel,
                  dotColor = semantic.liveSignal,
                  containerColor = semantic.liveSignalContainer,
                  contentColor = semantic.liveSignal,
                )
              }
              Spacer(Modifier.height(4.dp))
              Text(
                text = "Key ${paired.keyFingerprint}",
                style = MaterialTheme.typography.labelMedium,
                fontFamily = mono,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            OutlinedButton(
              onClick = { onConnectEndpoint(paired.toEndpoint()) },
              modifier = Modifier.minimumInteractiveComponentSize().testTag("connect_paired_${paired.id}"),
            ) {
              Text("Connect")
            }
            IconButton(
              onClick = { onRemovePaired(paired.id) },
              modifier = Modifier.minimumInteractiveComponentSize().testTag("remove_paired_${paired.id}"),
            ) {
              Icon(
                imageVector = Icons.Filled.DeleteOutline,
                contentDescription = "Remove ${paired.name}",
                tint = MaterialTheme.colorScheme.error,
              )
            }
          }
        }
      }
    }
  }
}

private fun transportIconFor(type: TransportType) =
  when (type) {
    TransportType.USB -> Icons.Filled.Usb
    TransportType.WIFI -> Icons.Filled.Wifi
    TransportType.BLUETOOTH -> Icons.Filled.Bluetooth
  }
