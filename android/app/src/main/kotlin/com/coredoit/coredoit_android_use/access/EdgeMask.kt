package com.coredoit.coredoit_android_use.access

// Only for an inactive, unfocused system window clipped to the application bounds.
// A docked handle (e.g. Samsung Edge panel) covers a small part of one side.
internal fun isSideHandle(
    appWidth: Int, appHeight: Int, width: Int, height: Int, touchesSide: Boolean
): Boolean = touchesSide && width in 1..(appWidth / 20) && height in 1..(appHeight / 4)

// A full-width keyboard can end immediately above a separate navigation bar.
// Only a contiguous, thin, already validated bottom system bar counts.
internal fun isDockedIme(appWidth: Int, appBottom: Int, width: Int, bottom: Int,
                         navigationTop: Int?): Boolean =
    width == appWidth && (bottom == appBottom || bottom == navigationTop)
