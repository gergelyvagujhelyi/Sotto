package com.sotto.app.domain.usecase

import com.sotto.app.BuildConfig
import com.sotto.app.data.repository.OwedNames
import com.sotto.app.domain.repository.ConversationRepository
import com.sotto.app.domain.repository.IdentityRepository
import com.sotto.app.domain.repository.MessageRepository
import com.sotto.app.domain.repository.PrekeysMissingException
import com.sotto.app.worker.ResendScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sends the user's own name, if they set one, to a contact they just connected with:
 * someone they added, or whose message request they accepted. The send runs in this
 * object's own scope, so leaving the screen right afterwards doesn't cut it off.
 * One whose Sotto is too old for a new chat gets it once they have updated ([sendOwed]).
 */
@Singleton
class SendMyNameUseCase @Inject constructor(
    private val identityRepository: IdentityRepository,
    private val messageRepository: MessageRepository,
    private val conversationRepository: ConversationRepository,
    private val owed: OwedNames,
    private val resend: ResendScheduler,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    operator fun invoke(contactId: String) {
        scope.launch {
            val name = identityRepository.getMyName() ?: return@launch
            try {
                messageRepository.sendProfile(contactId, name)
                owed.remove(contactId)
            } catch (_: PrekeysMissingException) {
                owed.add(contactId)
                resend.schedule()
            } catch (e: Exception) {
                // Best effort: the contact keeps seeing the start of the user's id.
                if (BuildConfig.DEBUG) android.util.Log.w("SendMyName", "Couldn't send name to ${contactId.take(8)}", e)
            }
        }
    }

    /** Tries again for those who had an old Sotto. True if some still have. */
    suspend fun sendOwed(): Boolean {
        for (contactId in owed.all()) {
            try {
                val name = identityRepository.getMyName()
                // Removed or blocked since: sending would add them again, or tell them something.
                if (name != null && identityRepository.getContact(contactId) != null &&
                    !conversationRepository.observeBlocked(contactId).first()
                ) messageRepository.sendProfile(contactId, name)
                owed.remove(contactId)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                // Still too old, or no connection: next time.
            }
        }
        return owed.all().isNotEmpty()
    }
}
