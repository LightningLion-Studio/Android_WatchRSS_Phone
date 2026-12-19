package com.lightningstudio.watchrss.phone.ui

import android.content.Intent

internal fun shouldShowFirstUseGuide(
    alreadySeen: Boolean,
    action: String?,
    hasSupportDestination: Boolean
): Boolean = !alreadySeen &&
    (action == null || action == Intent.ACTION_MAIN) &&
    !hasSupportDestination

internal fun shouldSuppressFirstUseGuideForNewIntent(
    action: String?,
    hasSupportDestination: Boolean
): Boolean = hasSupportDestination || (action != null && action != Intent.ACTION_MAIN)
