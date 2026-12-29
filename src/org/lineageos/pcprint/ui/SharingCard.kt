package org.lineageos.pcprint.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.lineageos.pcprint.MainViewModel
import org.lineageos.pcprint.R
import org.lineageos.pcprint.core.PrinterEntry
import org.lineageos.pcprint.core.share.ShareDevice
import org.lineageos.pcprint.share.SharingStatus

/**
 * "Share this printer": phones, tablets and other computers on the network print on it through this
 * computer. Off until the person turns it on; with it on, whether new devices must ask first and the
 * devices already answered.
 */
@Composable
fun SharingCard(vm: MainViewModel, entry: PrinterEntry) {
    val settings = vm.services.settings
    val shared by settings.sharedPrinters.collectAsState()
    val isAsking by settings.isAskingNewDevices.collectAsState()
    val devices by settings.shareDevices.collectAsState()
    val status by vm.services.sharing.status.collectAsState()
    val isShared = entry.id in shared
    SectionCard(stringResource(R.string.section_sharing), icon = Icons.Filled.Share, accent = Accent.SECONDARY) {
        val caption = if (isShared) stringResource(R.string.share_printer_on, vm.services.sharing.nameOf(entry)) else stringResource(R.string.share_printer_off)
        SwitchRow(stringResource(R.string.share_printer), caption, isShared) { vm.setShared(entry, it) }
        if (isShared && status == SharingStatus.FAILED) Banner(Icons.Filled.Error, stringResource(R.string.share_error))
        if (isShared) {
            SwitchRow(stringResource(R.string.share_ask), stringResource(R.string.share_ask_hint), isAsking) { vm.setAskingNewDevices(it) }
            devices.forEach { device -> DeviceRow(device) { vm.forgetShareDevice(device.address) } }
        }
    }
}

@Composable
private fun SwitchRow(title: String, caption: String, isChecked: Boolean, onChange: (Boolean) -> Unit) {
    HoverRow(onClick = { onChange(!isChecked) }) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(caption, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = isChecked, onCheckedChange = onChange)
    }
}

@Composable
private fun DeviceRow(device: ShareDevice, onForget: () -> Unit) {
    HoverRow {
        IconTile(Icons.Filled.Devices, if (device.isAllowed) Accent.SECONDARY else Accent.ERROR, size = 40.dp, shape = RoundedCornerShape(12.dp))
        Column(Modifier.weight(1f)) {
            Text(device.label.ifBlank { device.address }, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                stringResource(if (device.isAllowed) R.string.share_device_allowed else R.string.share_device_blocked),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = onForget) {
            Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.action_forget_device))
        }
    }
}
