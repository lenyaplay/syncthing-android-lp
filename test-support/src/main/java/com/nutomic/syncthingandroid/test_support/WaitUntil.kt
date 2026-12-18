package com.nutomic.syncthingandroid.test_support

fun waitUntil(
    timeoutMs: Long,
    pollMs: Long = 300,
    description: String,
    condition: () -> Boolean
) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (condition()) return
        Thread.sleep(pollMs)
    }
    error("Timed out after ${timeoutMs}ms waiting for: $description")
}