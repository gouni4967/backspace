package com.backspace.mobile.push

import com.backspace.mobile.AppStrings
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

class BackspaceMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        super.onNewToken(token)
        AppStrings.init(applicationContext)
        PushManager.onNewToken(applicationContext, token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        AppStrings.init(applicationContext)
        PushManager.handleRemoteMessage(applicationContext, message.data)
    }
}
