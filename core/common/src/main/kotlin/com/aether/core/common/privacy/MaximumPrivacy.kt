package com.aether.core.common.privacy

/**
 * Whether "maximum privacy" is on: nothing leaves the phone except through Tor. Set once when the process starts.
 * Read by whatever would hand work to something that connects on its own: Google Play services (passkeys, the SMS
 * code helper, Nearby), another app opening a link.
 */
object MaximumPrivacy {
    @Volatile
    var on: Boolean = false
}
