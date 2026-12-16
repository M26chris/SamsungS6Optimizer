package com.northmendo.Appzuku

object ProfileEngine {

    // Keep for broadcast compatibility
    const val PROFILE_NORMAL = 0

    fun shouldTriggerProfile(packageName: String, ownPackageName: String): Boolean {
        val ignoredPackages = setOf(
            ownPackageName,
            "com.android.systemui",
            "com.android.launcher",
            "com.android.launcher3",
            "com.sec.android.app.launcher",
            "com.google.android.gms"
        )
        return packageName !in ignoredPackages
    }
}