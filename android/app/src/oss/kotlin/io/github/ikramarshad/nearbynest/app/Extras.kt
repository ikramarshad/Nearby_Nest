package io.github.ikramarshad.nearbynest.app

import android.app.Activity
import androidx.compose.runtime.Composable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Optional hooks. This build has none, so every hook does nothing (see app/build.gradle.kts).
 */
object Extras {
    /** Called once the user has finished onboarding. */
    fun start(activity: Activity) {}

    /** True when Settings should offer [showPrivacyChoices]. */
    val privacyChoices: StateFlow<Boolean> = MutableStateFlow(false)

    fun showPrivacyChoices(activity: Activity) {}

    /** An extra line for the Privacy section of Settings, if any. */
    val privacyNote: String? = null

    /** A different privacy policy page for this build, if any. */
    val privacyPolicyUrl: String? = null

    /** Called when a transfer has just finished while the app is on screen. */
    fun onTransferFinished(activity: Activity, busy: Boolean) {}

    /** Shown under the home screen. */
    @Composable
    fun BottomBar() {}
}
