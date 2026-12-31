package com.aether.app.network

/**
 * The public Snowflake bridges Tor Browser ships (tor-expert-bundle 16.0.4, `pt_config.json`). Tor's own relays are
 * blocked in Iran; Snowflake is a way in that goes through volunteers' browsers, found through a large web host. All
 * phones use it: whoever needs no bridge only connects a little slower.
 */
internal object TorBridges {
    private val LINES = listOf(
        "snowflake 192.0.2.3:80 2B280B23E1107BB62ABFC40DDCC8824814F80A72 fingerprint=2B280B23E1107BB62ABFC40D" +
            "DCC8824814F80A72 url=https://1098762253.rsc.cdn77.org/ fronts=app.datapacket.com,www.datapacket.com " +
            "ice=stun:stun.epygi.com:3478,stun:stun.uls.co.za:3478,stun:stun.voipgate.com:3478,stun:stun.mixvoip." +
            "com:3478,stun:stun.telnyx.com:3478,stun:stun.hot-chilli.net:3478,stun:stun.fitauto.ru:3478,stun:stun" +
            ".m-online.net:3478 utls-imitate=hellorandomizedalpn",
        "snowflake 192.0.2.4:80 8838024498816A039FCBBAB14E6F40A0843051FA fingerprint=8838024498816A039FCBBAB1" +
            "4E6F40A0843051FA url=https://1098762253.rsc.cdn77.org/ fronts=app.datapacket.com,www.datapacket.com " +
            "ice=stun:stun.epygi.com:3478,stun:stun.uls.co.za:3478,stun:stun.voipgate.com:3478,stun:stun.mixvoip." +
            "com:3478,stun:stun.telnyx.com:3478,stun:stun.hot-chilli.net:3478,stun:stun.fitauto.ru:3478,stun:stun" +
            ".m-online.net:3478 utls-imitate=hellorandomizedalpn",
    )

    /** The `torrc` that reaches the network through them, by way of the [SnowflakeClient] listening on [port]. */
    fun torrc(port: Int): String = buildString {
        appendLine("UseBridges 1")
        appendLine("ClientTransportPlugin snowflake socks5 127.0.0.1:$port")
        LINES.forEach { appendLine("Bridge $it") }
    }
}
