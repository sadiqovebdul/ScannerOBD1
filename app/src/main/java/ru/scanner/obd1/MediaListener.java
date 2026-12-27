package ru.scanner.obd1;

import android.service.notification.NotificationListenerService;

/**
 * Пустая служба. Само существование разрешённого «доступа к уведомлениям» нужно, чтобы система позволила
 * читать название играющего трека (MediaSessionManager.getActiveSessions). Уведомления она не читает.
 */
public class MediaListener extends NotificationListenerService {
}
