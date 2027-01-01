package moe.shizuku.manager

object AppConstants {

    const val TAG = "ShizukuManager"

    const val NOTIFICATION_CHANNEL_STATUS = "starter"
    const val NOTIFICATION_CHANNEL_WORK = "work"
    const val NOTIFICATION_ID_STATUS = 1
    const val NOTIFICATION_ID_WORK = 2

    private const val PACKAGE = "moe.shizuku.manager"
    const val EXTRA = "$PACKAGE.extra"

    // Previously declared on HomeActivity; kept so existing intents keep working.
    const val EXTRA_SHOW_PAIRING_DIALOG = "show_pairing_dialog"
    const val EXTRA_START_METHOD = "start_method"
    const val EXTRA_OPEN_SHELL = "open_shell"
    const val EXTRA_OPEN_PRIVATE_DNS = "open_private_dns"
}
