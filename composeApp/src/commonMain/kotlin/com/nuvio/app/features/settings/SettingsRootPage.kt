package com.nuvio.app.features.settings

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.runtime.*
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.profiles.AvatarRepository
import com.nuvio.app.features.profiles.ActiveProfileMiniAvatar
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

internal fun LazyListScope.settingsRootContent(
    isTablet: Boolean,
    onPageClick: (SettingsPage) -> Unit,
    onSwitchProfileClick: (() -> Unit)? = null,
    onWatchPartyClick: (() -> Unit)? = null,
    category: SettingsCategory? = null,
) {
    SettingsCategory.entries.filter { category == null || it == category }.forEach { group ->
        item(key = group.name) {
            SettingsGroup(isTablet = isTablet) {
                when (group) {
                    SettingsCategory.You -> {
                        val state by ProfileRepository.state.collectAsState()
                        val avatars by AvatarRepository.avatars.collectAsState()
                        val active = state.activeProfile
                        var editing by remember(active?.profileIndex) { mutableStateOf(false) }
                        if (active != null) {
                            SettingsNavigationRow(title = active.name, description = "Edit your current profile", isTablet = isTablet, trailingContent = { ActiveProfileMiniAvatar(active, avatars, false, 36) }, onClick = { editing = true })
                            if (editing) {
                                androidx.compose.ui.window.Dialog(onDismissRequest = { editing = false }, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
                                    androidx.compose.material3.Surface {
                                        com.nuvio.app.features.profiles.ProfileEditScreen(profile = active, onBack = { editing = false }, onSaved = { editing = false })
                                    }
                                }
                            }
                        }
                        if (onSwitchProfileClick != null) {
                            if (active != null) SettingsGroupDivider(isTablet = isTablet)
                            SettingsNavigationRow(title = "Switch profile", description = "Choose who is watching", icon = Icons.Default.People, isTablet = isTablet, onClick = onSwitchProfileClick)
                        }
                        if (active != null || onSwitchProfileClick != null) SettingsGroupDivider(isTablet = isTablet)
                        SettingsPageRow(
                            page = SettingsPage.Account,
                            description = Res.string.compose_settings_root_account_description,
                            isTablet = isTablet,
                            onPageClick = onPageClick,
                        )
                        if(com.nuvio.app.features.sharing.SharingPlatform.available) {
                            SettingsGroupDivider(isTablet=isTablet)
                            SettingsPageRow(page=SettingsPage.Sharing,description=Res.string.settings_sharing_description,isTablet=isTablet,onPageClick=onPageClick)
                        }
                        if (onWatchPartyClick != null) {
                            SettingsGroupDivider(isTablet = isTablet)
                            SettingsNavigationRow(
                                title = stringResource(Res.string.party_title),
                                description = stringResource(Res.string.party_settings_description),
                                icon = Icons.Rounded.Groups,
                                isTablet = isTablet,
                                onClick = onWatchPartyClick,
                            )
                        }
                        SettingsGroupDivider(isTablet = isTablet)
                        SettingsPageRow(
                            page = SettingsPage.ContentDiscovery,
                            description = Res.string.compose_settings_root_content_discovery_description,
                            isTablet = isTablet,
                            onPageClick = onPageClick,
                        )

                    }
                    SettingsCategory.Connect -> {
                        SettingsNavigationRow(title = "Rooster TV Connect", description = "Choose a TV and control playback", isTablet = isTablet, onClick = { com.nuvio.app.connect.ConnectRuntime.openConnectSheet() })
                    }
                    SettingsCategory.Look -> {
                        SettingsPageRow(
                            page = SettingsPage.Appearance,
                            description = Res.string.settings_appearance_description,
                            isTablet = isTablet,
                            onPageClick = onPageClick,
                        )
                        SettingsGroupDivider(isTablet = isTablet)
                        SettingsPageRow(
                            page = SettingsPage.Layout,
                            description = Res.string.compose_settings_root_layout_description,
                            isTablet = isTablet,
                            onPageClick = onPageClick,
                        )
                    }
                    SettingsCategory.Watch -> {
                        SettingsPageRow(
                            page = SettingsPage.Playback,
                            description = Res.string.settings_playback_subtitle,
                            isTablet = isTablet,
                            onPageClick = onPageClick,
                        )
                    }
                    SettingsCategory.Services -> {
                        SettingsPageRow(
                            page = SettingsPage.Integrations,
                            description = Res.string.compose_settings_root_integrations_description,
                            isTablet = isTablet,
                            onPageClick = onPageClick,
                        )
                        SettingsGroupDivider(isTablet = isTablet)
                        SettingsPageRow(
                            page = SettingsPage.TraktAuthentication,
                            description = Res.string.compose_settings_root_tracking_description,
                            isTablet = isTablet,
                            onPageClick = onPageClick,
                        )
                    }
                    SettingsCategory.System -> {
                        SettingsPageRow(
                            page = SettingsPage.Notifications,
                            description = Res.string.compose_settings_root_notifications_description,
                            isTablet = isTablet,
                            onPageClick = onPageClick,
                        )
                        SettingsGroupDivider(isTablet = isTablet)
                        val feedback = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
                        SettingsNavigationRow(
                            title = "Suggestions & Bugs",
                            description = "Send private feedback to RoosterTV",
                            isTablet = isTablet,
                            onClick = { feedback.value = true },
                        )
                        if (feedback.value) com.roostertv.local.FeedbackDialog { feedback.value = false }
                        SettingsGroupDivider(isTablet = isTablet)
                        SettingsPageRow(
                            page = SettingsPage.About,
                            description = Res.string.compose_settings_root_about_description,
                            isTablet = isTablet,
                            onPageClick = onPageClick,
                        )

                        SettingsGroupDivider(isTablet = isTablet)
                        SettingsPageRow(
                            page = SettingsPage.Advanced,
                            description = Res.string.compose_settings_root_advanced_description,
                            isTablet = isTablet,
                            onPageClick = onPageClick,
                        )
                    }
                }
            }
        }
    }
    settingsFooterContent(isTablet = isTablet)
}

@Composable
private fun SettingsPageRow(
    page: SettingsPage,
    description: StringResource,
    isTablet: Boolean,
    onPageClick: (SettingsPage) -> Unit,
) {
    SettingsNavigationRow(
        title = stringResource(page.titleRes),
        description = stringResource(description),
        icon = page.icon,
        isTablet = isTablet,
        onClick = { onPageClick(page) },
    )
}
