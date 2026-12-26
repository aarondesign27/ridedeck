package app.ridedeck

import android.service.notification.NotificationListenerService

/**
 * Android only lets an app see and control other apps' music players if it holds
 * "notification access". This empty service is what the user grants that access to;
 * RideDeck never reads notification contents.
 */
class MediaListener : NotificationListenerService()
