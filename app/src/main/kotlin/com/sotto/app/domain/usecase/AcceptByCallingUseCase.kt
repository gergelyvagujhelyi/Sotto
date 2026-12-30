package com.sotto.app.domain.usecase

import com.sotto.app.domain.repository.ConversationRepository
import com.sotto.app.util.Diag
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The user calls someone, which accepts their message request, or someone known only from a
 * group: otherwise their call back wouldn't ring (#255). Runs in this object's own scope: the
 * call goes on when the user leaves its screen, and so does this.
 */
@Singleton
class AcceptByCallingUseCase internal constructor(
    private val conversations: ConversationRepository,
    private val sendMyName: SendMyNameUseCase,
    dispatcher: CoroutineDispatcher,
) {
    @Inject constructor(conversations: ConversationRepository, sendMyName: SendMyNameUseCase) :
        this(conversations, sendMyName, Dispatchers.IO)

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    operator fun invoke(contactId: String) {
        scope.launch {
            try {
                // Someone blocked isn't "chosen" either: they stay blocked, and get no name.
                if (conversations.isChosen(contactId) || conversations.observeBlocked(contactId).first()) return@launch
                conversations.getOrCreateConversation(contactId)
                sendMyName(contactId)
            } catch (e: Exception) {
                // The call goes on; they stay a request.
                Diag.i("AcceptByCalling", "Couldn't accept who is called: ${e::class.simpleName}")
            }
        }
    }
}
