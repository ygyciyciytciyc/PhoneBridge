package dev.localworkbench.phonebridge

/** Use elapsed realtime so a phone waking from sleep also notices a silent scan. */
internal class BluetoothScanTimeout(startedAt: Long) {
    companion object { const val QUIET_MS = 60_000L }
    private var lastResult = startedAt

    fun received(now: Long) { lastResult = now }
    fun expired(now: Long) = now - lastResult >= QUIET_MS
}
