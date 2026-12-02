package com.jarvis.mobile

data class MessageDraft(val recipient: String, val text: String) {
    fun matches(currentRecipient: String?, currentText: String?): Boolean =
        currentRecipient != null && normalize(recipient) == normalize(currentRecipient) && text == currentText
}
