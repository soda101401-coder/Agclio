package com.agclio.data.preferences

/** A single persisted SSH target snapshot. Never include credentials in diagnostic text. */
data class SshConnectionSettings(
    val host: String,
    val port: Int,
    val user: String,
    val password: String,
    val useSshTerminal: Boolean
) {
    override fun toString() = "$user@$host:$port"
}
