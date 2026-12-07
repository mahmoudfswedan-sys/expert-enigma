package ly.extender.wifi

/** Shared status the UI reads once a second. */
object ExtenderState {
    @Volatile var running = false
    @Volatile var status: String = ""
    @Volatile var ssid: String? = null
    @Volatile var passphrase: String? = null
    @Volatile var ownerIp: String? = null
    @Volatile var clients = 0
    @Volatile var upstreamWifi = false
    @Volatile var proxy: ProxyServer? = null

    fun reset() {
        running = false
        ssid = null
        passphrase = null
        ownerIp = null
        clients = 0
        upstreamWifi = false
        proxy = null
    }
}
