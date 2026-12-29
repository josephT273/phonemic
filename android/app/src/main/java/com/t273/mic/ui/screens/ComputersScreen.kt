package com.t273.mic.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SearchOff
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.t273.mic.core.model.ConnectionState
import com.t273.mic.core.model.ReceiverEndpoint
import com.t273.mic.core.model.TransportType
import com.t273.mic.designsystem.components.AppHeader
import com.t273.mic.designsystem.components.CenteredMessage
import com.t273.mic.designsystem.components.MonoText
import com.t273.mic.designsystem.components.PhonemicCard
import com.t273.mic.designsystem.components.PrimaryActionButton
import com.t273.mic.designsystem.components.SecondaryActionButton
import com.t273.mic.designsystem.components.SectionLabel
import com.t273.mic.designsystem.components.StatusBadge
import com.t273.mic.designsystem.components.formatRelativeTime
import com.t273.mic.designsystem.theme.LocalPhoneMicColors
import com.t273.mic.ui.PhoneMicUiState

@Composable
fun ComputersScreen(
  state: PhoneMicUiState,
  onScan: () -> Unit,
  onConnectEndpoint: (ReceiverEndpoint) -> Unit,
  onConnectManualWifi: (host: String, port: String, name: String) -> Unit,
  onRemovePaired: (String) -> Unit,
  onDisconnect: () -> Unit,
  onRetry: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val semantic = LocalPhoneMicColors.current
  val connection = state.connectionState

  val scanning =
    state.isScanning ||
      (connection is ConnectionState.Discovering &&
        state.discoveredEndpoints.isEmpty() &&
        state.pairedReceivers.isEmpty())

  Column(modifier = modifier.fillMaxWidth()) {
    AppHeader(
      title = "Computers",
      subtitle = "Choose a computer to connect",
      action = {
        Surface(
          shape = CircleShape,
          color = MaterialTheme.colorScheme.surfaceContainerLowest,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
          modifier = Modifier.clickable(enabled = !state.isScanning, onClick = onScan),
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp).testTag("scan_receivers_button"),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Icon(
              imageVector = Icons.Filled.Refresh,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.onSurface,
              modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text("Scan", style = MaterialTheme.typography.labelLarge)
          }
        }
      },
    )

    Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
      when {
        connection is ConnectionState.Connecting || connection is ConnectionState.Handshaking ->
          ConnectionProgressContent(
            state = state,
            onCancel = onDisconnect,
          )
        connection is ConnectionState.PairingRequired ->
          Column(modifier = Modifier.padding(horizontal = 20.dp)) {
            PhonemicCard(containerColor = semantic.warningContainer, borderColor = semantic.warningAmber) {
              Text("Pairing confirmation", style = MaterialTheme.typography.titleLarge)
              Spacer(Modifier.height(4.dp))
              Text(
                "Confirm pairing with ${connection.receiver.name} in the dialog above.",
                style = MaterialTheme.typography.bodyMedium,
              )
            }
          }
        connection is ConnectionState.Error ->
          ConnectionFailedContent(
            state = state,
            onRetry = onRetry,
            onChooseAnother = onDisconnect,
          )
        scanning && state.discoveredEndpoints.isEmpty() && state.pairedReceivers.isEmpty() ->
          ScanningContent(state = state, onScan = onScan)
        else ->
          ComputerListContent(
            state = state,
            onScan = onScan,
            onConnectEndpoint = onConnectEndpoint,
            onConnectManualWifi = onConnectManualWifi,
            onRemovePaired = onRemovePaired,
            onDisconnect = onDisconnect,
          )
      }
    }
  }
}

@Composable
private fun ConnectionProgressContent(
  state: PhoneMicUiState,
  onCancel: () -> Unit,
) {
  val connection = state.connectionState
  val receiverName =
    when (connection) {
      is ConnectionState.Connecting -> connection.receiver.name
      is ConnectionState.Handshaking -> connection.receiver.name
      else -> state.activeReceiverName
    }
  val transport =
    when (connection) {
      is ConnectionState.Connecting -> connection.transport.shortLabel
      is ConnectionState.Handshaking -> connection.transport.shortLabel
      else -> state.activeTransport?.shortLabel ?: "local network"
    }

  Column(
    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 24.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Spacer(Modifier.height(36.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(18.dp), verticalAlignment = Alignment.CenterVertically) {
      StepCircle(icon = Icons.Filled.Computer, label = "Phone")
      CircularProgressIndicator(
        modifier = Modifier.size(54.dp),
        strokeWidth = 3.dp,
        color = MaterialTheme.colorScheme.primary,
      )
      StepCircle(icon = Icons.Filled.Computer, label = "Computer")
    }
    Spacer(Modifier.height(36.dp))
    Text(
      text = "Connecting to $receiverName",
      style = MaterialTheme.typography.headlineMedium,
      textAlign = TextAlign.Center,
    )
    Spacer(Modifier.height(8.dp))
    Text(
      text = "Setting up a secure audio channel over $transport…",
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      textAlign = TextAlign.Center,
    )
    Spacer(Modifier.height(28.dp))
    PhonemicCard(modifier = Modifier.fillMaxWidth()) {
      ProgressStep(text = "Computer found", done = true)
      ProgressStep(text = "Checking pairing status…", done = false)
      ProgressStep(text = "Ready for microphone", done = false, pending = true)
    }
    Spacer(Modifier.height(40.dp))
    SecondaryActionButton(
      text = "Cancel",
      onClick = onCancel,
      modifier = Modifier.fillMaxWidth().testTag("cancel_connection_button"),
    )
  }
}

@Composable
private fun StepCircle(
  icon: androidx.compose.ui.graphics.vector.ImageVector,
  label: String,
) {
  Surface(
    shape = CircleShape,
    color = MaterialTheme.colorScheme.surfaceContainerLowest,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Icon(
      imageVector = icon,
      contentDescription = label,
      tint = MaterialTheme.colorScheme.primary,
      modifier = Modifier.padding(16.dp).size(26.dp),
    )
  }
}

@Composable
private fun ProgressStep(text: String, done: Boolean, pending: Boolean = false) {
  Row(
    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    if (done) {
      Icon(
        imageVector = Icons.Filled.Radar,
        contentDescription = "Done",
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(18.dp),
      )
    } else if (!pending) {
      CircularProgressIndicator(
        modifier = Modifier.size(16.dp),
        strokeWidth = 2.dp,
        color = MaterialTheme.colorScheme.primary,
      )
    } else {
      Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.size(16.dp),
      ) {}
    }
    Spacer(Modifier.width(12.dp))
    Text(text, style = MaterialTheme.typography.bodyMedium)
  }
}

@Composable
private fun ConnectionFailedContent(
  state: PhoneMicUiState,
  onRetry: () -> Unit,
  onChooseAnother: () -> Unit,
) {
  val error = state.connectionState as? ConnectionState.Error
  val name = error?.receiver?.name ?: state.activeReceiverName
  Column(
    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 24.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Spacer(Modifier.height(28.dp))
    StatusBadge(
      label = "Connection failed",
      color = MaterialTheme.colorScheme.onErrorContainer,
      containerColor = MaterialTheme.colorScheme.errorContainer,
    )
    Spacer(Modifier.height(24.dp))
    CenteredMessage(
      title = "Couldn't reach $name",
      message = error?.message ?: "The connection attempt failed.",
      icon = Icons.Filled.WifiOff,
      iconTint = MaterialTheme.colorScheme.error,
      iconBackground = MaterialTheme.colorScheme.errorContainer,
    )
    Spacer(Modifier.height(24.dp))
    PhonemicCard(modifier = Modifier.fillMaxWidth()) {
      Text("Things to check", style = MaterialTheme.typography.titleMedium)
      Spacer(Modifier.height(10.dp))
      CheckTip("Confirm the Phonemic desktop app is open on $name.")
      CheckTip("Check that both devices are on the same Wi-Fi network.")
      CheckTip("Plug in a USB cable to connect right away.")
    }
    Spacer(Modifier.height(32.dp))
    PrimaryActionButton(
      text = "Try again",
      icon = Icons.Filled.Refresh,
      onClick = onRetry,
      modifier = Modifier.fillMaxWidth().testTag("retry_connection_button"),
    )
    Spacer(Modifier.height(12.dp))
    SecondaryActionButton(
      text = "Choose another computer",
      onClick = onChooseAnother,
      modifier = Modifier.fillMaxWidth(),
    )
  }
}

@Composable
private fun CheckTip(text: String) {
  Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
    Icon(
      imageVector = Icons.Filled.Computer,
      contentDescription = null,
      tint = MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.size(18.dp),
    )
    Spacer(Modifier.width(10.dp))
    Text(
      text = text,
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
  }
}

@Composable
private fun ScanningContent(
  state: PhoneMicUiState,
  onScan: () -> Unit,
) {
  Column(
    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    PhonemicCard(modifier = Modifier.fillMaxWidth()) {
      Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
          Icon(
            imageVector = Icons.Filled.Radar,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(22.dp).size(40.dp),
          )
        }
        Spacer(Modifier.height(18.dp))
        Text(
          "Looking for nearby computers…",
          style = MaterialTheme.typography.titleLarge,
          textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(6.dp))
        Text(
          "Make sure the Phonemic desktop app is open and on the same Wi-Fi network, or plug in a USB cable.",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          textAlign = TextAlign.Center,
        )
      }
    }
    Spacer(Modifier.height(16.dp))
    QuickTipsCard()
    Spacer(Modifier.height(16.dp))
    PrimaryActionButton(
      text = "Scan again",
      icon = Icons.Filled.Radar,
      onClick = onScan,
      modifier = Modifier.fillMaxWidth(),
    )
  }
}

@Composable
private fun QuickTipsCard() {
  PhonemicCard(
    modifier = Modifier.fillMaxWidth(),
    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
  ) {
    Text("Quick connection tips", style = MaterialTheme.typography.titleMedium)
    Spacer(Modifier.height(8.dp))
    TipRow(Icons.Filled.Wifi, "Wi-Fi", "Phone and computer must be on the same Wi-Fi network.")
    TipRow(Icons.Filled.Usb, "USB", "Connect a USB cable for wired audio with low delay.")
    TipRow(Icons.Filled.Bluetooth, "Bluetooth", "Turn on Bluetooth on both devices for wireless pairing.")
  }
}

@Composable
private fun TipRow(
  icon: androidx.compose.ui.graphics.vector.ImageVector,
  title: String,
  text: String,
) {
  Row(
    modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
    verticalAlignment = Alignment.Top,
  ) {
    Icon(
      imageVector = icon,
      contentDescription = null,
      tint = MaterialTheme.colorScheme.primary,
      modifier = Modifier.size(20.dp),
    )
    Spacer(Modifier.width(10.dp))
    Text(
      text = "$title — $text",
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
  }
}

@Composable
private fun ComputerListContent(
  state: PhoneMicUiState,
  onScan: () -> Unit,
  onConnectEndpoint: (ReceiverEndpoint) -> Unit,
  onConnectManualWifi: (host: String, port: String, name: String) -> Unit,
  onRemovePaired: (String) -> Unit,
  onDisconnect: () -> Unit,
) {
  val semantic = LocalPhoneMicColors.current
  val connectedId =
    (state.connectionState as? ConnectionState.Connected)?.receiver?.id
  val discoveredIds = state.discoveredEndpoints.map { it.id }.toSet()
  var manualExpanded by rememberSaveable { mutableStateOf(false) }
  var manualHost by rememberSaveable { mutableStateOf("") }
  var manualPort by rememberSaveable { mutableStateOf(ReceiverEndpoint.DEFAULT_PORT.toString()) }
  var manualName by rememberSaveable { mutableStateOf("") }

  LazyColumn(
    contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 28.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    if (state.pairedReceivers.isNotEmpty()) {
      item {
        SectionLabel(
          text = "Previously connected",
          trailing = "${state.pairedReceivers.size} saved",
        )
      }
      items(state.pairedReceivers, key = { "paired_${it.id}" }) { paired ->
        val available = paired.id == connectedId || paired.id in discoveredIds
        PhonemicCard {
          Row(verticalAlignment = Alignment.CenterVertically) {
            ComputerAvatar()
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
              Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                  text = paired.name,
                  style = MaterialTheme.typography.titleLarge,
                  modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(8.dp))
                StatusBadge(
                  label = if (paired.id == connectedId) "Connected" else if (available) "Available" else "Offline",
                  color =
                    if (available || paired.id == connectedId) semantic.liveSignal
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                  containerColor =
                    if (available || paired.id == connectedId) semantic.liveSignalContainer
                    else MaterialTheme.colorScheme.surfaceContainerHigh,
                )
              }
              Spacer(Modifier.height(3.dp))
              Text(
                text = "Last connected ${formatRelativeTime(paired.lastConnectedEpochMs)}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
          Spacer(Modifier.height(12.dp))
          Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
              imageVector = transportIcon(paired.preferredTransport),
              contentDescription = null,
              tint = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
              text = paired.preferredTransport.displayName,
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.weight(1f),
            )
            if (paired.id == connectedId) {
              SecondaryActionButton(text = "Disconnect", onClick = onDisconnect)
            } else {
              PrimaryActionButton(
                text = "Connect",
                onClick = { onConnectEndpoint(paired.toEndpoint()) },
                modifier = Modifier.testTag("connect_paired_${paired.id}"),
              )
            }
            IconButton(
              onClick = { onRemovePaired(paired.id) },
              modifier = Modifier.testTag("remove_paired_${paired.id}"),
            ) {
              Icon(
                imageVector = Icons.Filled.DeleteOutline,
                contentDescription = "Remove ${paired.name}",
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(20.dp),
              )
            }
          }
        }
      }
    }

    val nearby = state.discoveredEndpoints.filterNot { ep -> state.pairedReceivers.any { it.id == ep.id } }
    item {
      SectionLabel(text = "Nearby computers", trailing = if (nearby.isEmpty()) null else "${nearby.size}")
    }
    if (nearby.isEmpty()) {
      item {
        PhonemicCard(
          containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
              imageVector = Icons.Filled.SearchOff,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(10.dp))
            Column {
              Text("No computers found yet", style = MaterialTheme.typography.titleMedium)
              Text(
                "Open Phonemic on your computer, then tap Scan.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        }
      }
    } else {
      items(nearby, key = { "discovered_${it.id}" }) { endpoint ->
        PhonemicCard {
          Row(verticalAlignment = Alignment.CenterVertically) {
            ComputerAvatar()
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
              Text(endpoint.name, style = MaterialTheme.typography.titleLarge)
              Spacer(Modifier.height(2.dp))
              Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                  imageVector = transportIcon(endpoint.transportType),
                  contentDescription = null,
                  tint = MaterialTheme.colorScheme.onSurfaceVariant,
                  modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                  text = endpoint.transportType.displayName,
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
            }
          }
          Spacer(Modifier.height(12.dp))
          Row(verticalAlignment = Alignment.CenterVertically) {
            MonoText(
              text = endpoint.addressLabel,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.weight(1f),
            )
            PrimaryActionButton(
              text = if (endpoint.isTrusted) "Connect" else "Pair",
              onClick = { onConnectEndpoint(endpoint) },
              modifier = Modifier.testTag("connect_endpoint_${endpoint.id}"),
            )
          }
        }
      }
    }

    item {
      PhonemicCard(modifier = Modifier.fillMaxWidth()) {
        Row(
          modifier = Modifier.fillMaxWidth().clickable { manualExpanded = !manualExpanded },
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
            Icon(
              imageVector = Icons.Filled.Computer,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.primary,
              modifier = Modifier.padding(10.dp).size(22.dp),
            )
          }
          Spacer(Modifier.width(12.dp))
          Column(modifier = Modifier.weight(1f)) {
            Text("Manual IP connection", style = MaterialTheme.typography.titleMedium)
            Text(
              "Enter your computer's IP address and port",
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          Icon(
            imageVector = if (manualExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
            contentDescription = if (manualExpanded) "Hide manual connection" else "Show manual connection",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        AnimatedVisibility(visible = manualExpanded) {
          Column(modifier = Modifier.padding(top = 12.dp)) {
            OutlinedTextField(
              value = manualHost,
              onValueChange = { manualHost = it },
              label = { Text("Computer IP or hostname") },
              placeholder = { Text("192.168.1.42") },
              singleLine = true,
              modifier = Modifier.fillMaxWidth().testTag("manual_ip_input"),
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              OutlinedTextField(
                value = manualPort,
                onValueChange = { input -> manualPort = input.filter { it.isDigit() }.take(5) },
                label = { Text("Port") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(0.42f).testTag("manual_port_input"),
              )
              OutlinedTextField(
                value = manualName,
                onValueChange = { manualName = it },
                label = { Text("Label (optional)") },
                placeholder = { Text("Studio PC") },
                singleLine = true,
                modifier = Modifier.weight(0.58f).testTag("manual_label_input"),
              )
            }
            Spacer(Modifier.height(10.dp))
            PrimaryActionButton(
              text = "Connect via IP",
              onClick = { onConnectManualWifi(manualHost, manualPort, manualName) },
              enabled = manualHost.isNotBlank(),
              modifier = Modifier.fillMaxWidth().testTag("manual_connect_button"),
            )
          }
        }
      }
    }

    item {
      QuickTipsCard()
      Spacer(Modifier.height(8.dp))
      Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.Center,
      ) {
        SecondaryActionButton(
          text = "Scan again",
          icon = Icons.Filled.Radar,
          onClick = onScan,
        )
      }
    }
  }
}

@Composable
private fun ComputerAvatar() {
  Surface(
    shape = MaterialTheme.shapes.medium,
    color = MaterialTheme.colorScheme.secondaryContainer,
  ) {
    Icon(
      imageVector = Icons.Filled.Computer,
      contentDescription = null,
      tint = MaterialTheme.colorScheme.onSecondaryContainer,
      modifier = Modifier.padding(12.dp).size(24.dp),
    )
  }
}

private fun transportIcon(type: TransportType) =
  when (type) {
    TransportType.USB -> Icons.Filled.Usb
    TransportType.WIFI -> Icons.Filled.Wifi
    TransportType.BLUETOOTH -> Icons.Filled.Bluetooth
  }
