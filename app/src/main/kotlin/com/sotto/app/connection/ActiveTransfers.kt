package com.sotto.app.connection

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * How many file transfers are running (TransferWorker). While one runs, the relay socket stays
 * open even with Sotto off screen (RelayConnectionPolicy): a direct transfer's handshake (the
 * contact's offer, answer, "done") comes as messages, and with the socket closed each one only
 * came by push. Android sends a push that shows no notification at low priority, so a "done"
 * could come a minute late, after the sender had given up waiting (2026-11-29). The worker runs
 * as a foreground service, so the app isn't frozen with the socket open meanwhile.
 */
@Singleton
class ActiveTransfers @Inject constructor() {
    private val _count = MutableStateFlow(0)
    val count: StateFlow<Int> = _count.asStateFlow()

    suspend fun <T> during(block: suspend () -> T): T {
        _count.update { it + 1 }
        try {
            return block()
        } finally {
            _count.update { it - 1 }
        }
    }
}
